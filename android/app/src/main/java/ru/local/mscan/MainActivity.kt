package ru.local.mscan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import zxingcpp.BarcodeReader
import java.io.IOException
import java.util.concurrent.Executors
import android.util.Size

class MainActivity : ComponentActivity() {

    // ---- Журнал на экране ----
    private enum class St(val color: Int, val title: String) {
        SENDING(Color.LTGRAY, "отправка…"),
        RETRY(Color.parseColor("#FFB300"), "нет связи, повтор…"),
        OK(Color.parseColor("#66BB6A"), "принят 1С"),
        DUP(Color.parseColor("#FFA726"), "уже был в сеансе"),
        ERR(Color.parseColor("#EF5350"), "ошибка"),
    }

    private class Item(val code: String, var st: St, var msg: String = "")

    // ---- Состояние ----
    private lateinit var prefs: Prefs
    @Volatile private var token: String? = null
    private var description = ""
    private val sessionCodes = HashSet<String>()           // всё, что отправлено в этом сеансе
    private val pending = LinkedHashMap<String, Item>()     // очередь на отправку
    private val log = ArrayList<Item>()
    private var sending = false
    private var lastCode = ""
    private var lastCodeAt = 0L

    // ---- Инфраструктура ----
    private val main = Handler(Looper.getMainLooper())
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val netExecutor = Executors.newSingleThreadExecutor()
    private var camera: Camera? = null
    private var torchOn = false
    private var tone: ToneGenerator? = null

    private val reader = BarcodeReader(
        BarcodeReader.Options(
            formats = setOf(BarcodeReader.Format.DATA_MATRIX, BarcodeReader.Format.QR_CODE),
            tryHarder = true,
            tryRotate = true,
            tryInvert = true,
            maxNumberOfSymbols = 1,
            // PLAIN — «сырые» данные с GS-разделителями, а не (01)…(21)… для чтения человеком
            textMode = BarcodeReader.TextMode.PLAIN,
        )
    )

    // ---- UI ----
    private lateinit var preview: PreviewView
    private lateinit var sessionText: TextView
    private lateinit var counterText: TextView
    private lateinit var lastText: TextView
    private lateinit var adapter: ArrayAdapter<Item>

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else showLast(getString(R.string.camera_denied), St.ERR)
    }

    private val statusPoll = object : Runnable {
        override fun run() {
            pollStatus()
            main.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.AppTheme_Scanner)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        preview = findViewById(R.id.preview)
        sessionText = findViewById(R.id.sessionText)
        counterText = findViewById(R.id.counterText)
        lastText = findViewById(R.id.lastText)

        adapter = object : ArrayAdapter<Item>(this, android.R.layout.simple_list_item_1, log) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                val it = getItem(position)!!
                v.text = "${MarkCode.display(it.code)}\n${it.st.title}${if (it.msg.isNotBlank()) ": " + it.msg else ""}"
                v.setTextColor(it.st.color)
                v.textSize = 13f
                return v
            }
        }
        findViewById<ListView>(R.id.log).adapter = adapter

        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnEnd).setOnClickListener { endSession("Отключено") }
        findViewById<Button>(R.id.btnTorch).setOnClickListener {
            torchOn = !torchOn
            camera?.cameraControl?.enableTorch(torchOn)
        }
        // Нажатие на экран — фокусировка в эту точку
        preview.setOnTouchListener { v, e ->
            val point = preview.meteringPointFactory.createPoint(e.x, e.y)
            camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
            v.performClick()
            true
        }

        tone = runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90) }.getOrNull()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
        updateHeader()
    }

    override fun onResume() {
        super.onResume()
        updateHeader()
        main.removeCallbacks(statusPoll)
        main.post(statusPoll)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(statusPoll)
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown()
        netExecutor.shutdown()
        tone?.release()
    }

    // ================= Камера =================

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val prev = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                        ).build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisExecutor) { image ->
                // Читаем только центральную область — под рамкой-прицелом, чтобы не ловить соседние коды
                val side = (minOf(image.width, image.height) * 0.7).toInt()
                val left = (image.width - side) / 2
                val top = (image.height - side) / 2
                image.setCropRect(Rect(left, top, left + side, top + side))
                val results = try {
                    image.use { reader.read(it) }
                } catch (e: Exception) {
                    emptyList()
                }
                val r = results.firstOrNull { it.text?.isNotEmpty() == true } ?: return@setAnalyzer
                val text = r.text ?: return@setAnalyzer
                val isGs1 = r.contentType == BarcodeReader.ContentType.GS1
                val isQr = r.format == BarcodeReader.Format.QR_CODE
                main.post { onScanned(text, isQr, isGs1) }
            }
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, prev, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    // ================= Обработка считанного =================

    private fun onScanned(text: String, isQr: Boolean, isGs1: Boolean) {
        val now = System.currentTimeMillis()
        // Один и тот же код в соседних кадрах — игнорируем
        if (text == lastCode && now - lastCodeAt < 2500) return
        lastCode = text
        lastCodeAt = now

        // QR сеанса из окна 1С
        if (isQr && SessionQr.isSessionQr(text)) {
            val s = SessionQr.parse(text)
            if (s == null) {
                feedback(St.ERR); showLast("QR не похож на QR сеанса 1С", St.ERR)
            } else if (s.token != token) {
                openSession(s)
            }
            return
        }
        if (isQr) {
            feedback(St.ERR); showLast("Это QR-код, а не код маркировки (DataMatrix)", St.ERR)
            return
        }

        val t = token
        if (t == null) {
            feedback(St.ERR); showLast(getString(R.string.hint_no_session), St.ERR)
            return
        }

        val code = MarkCode.normalize(text)
        val p = MarkCode.parse(code)
        if (p.isItemCode && !p.gtinValid) {
            feedback(St.ERR); showLast("Неверная контрольная цифра GTIN — пересканируйте", St.ERR)
            return
        }
        // Без GS 1С не выделит криптохвост. Отправляем (1С сама скажет, подходит ли код), но предупреждаем
        val gsWarning = if (p.isItemCode && !p.hasGs) "\nВнимание: в коде нет разделителя GS" else ""
        if (sessionCodes.contains(code)) {
            feedback(St.DUP)
            showLast("Уже отсканирован: ${MarkCode.display(code)}", St.DUP)
            return
        }
        sessionCodes.add(code)
        val item = Item(code, St.SENDING)
        log.add(0, item)
        if (log.size > 300) log.removeAt(log.size - 1)
        pending[code] = item
        adapter.notifyDataSetChanged()
        feedback(St.OK)
        showLast(MarkCode.display(code) + gsWarning, if (gsWarning.isEmpty()) St.SENDING else St.RETRY)
        flush()
    }

    // ================= Сеанс =================

    private fun openSession(s: SessionQr.Session) {
        if (!prefs.isConfigured) {
            feedback(St.ERR); showLast(getString(R.string.hint_no_settings), St.ERR)
            return
        }
        showLast("Подключение к 1С…", St.SENDING)
        val api = prefs.api()
        netExecutor.execute {
            try {
                val info = api.session(s.token)
                main.post {
                    if (!info.active) {
                        feedback(St.ERR); showLast("Сеанс закрыт в 1С. Откройте окно подключения заново", St.ERR)
                        return@post
                    }
                    token = s.token
                    description = info.description.ifBlank { s.description }
                    sessionCodes.clear(); pending.clear(); log.clear()
                    adapter.notifyDataSetChanged()
                    feedback(St.OK)
                    showLast("Подключено. Сканируйте коды маркировки", St.OK)
                    applyCounters(info)
                    updateHeader()
                }
            } catch (e: IOException) {
                main.post { feedback(St.ERR); showLast(e.message ?: "Нет связи с 1С", St.ERR) }
            }
        }
    }

    private fun endSession(reason: String) {
        token = null
        description = ""
        pending.clear()
        updateHeader()
        showLast(reason, St.DUP)
    }

    private fun pollStatus() {
        val t = token ?: return
        if (!prefs.isConfigured) return
        val api = prefs.api()
        netExecutor.execute {
            try {
                val info = api.session(t)
                main.post {
                    if (token != t) return@post
                    applyCounters(info)
                    if (!info.active) endSession("1С закрыла сеанс: ${info.message.ifBlank { "окно подключения закрыто" }}")
                }
            } catch (e: Api1C.ApiException) {
                if (e.httpCode == 404) main.post { if (token == t) endSession("Сеанс не найден в 1С") }
            } catch (_: IOException) {
                // нет связи — попробуем в следующий раз
            }
        }
    }

    // ================= Отправка =================

    private fun flush() {
        val t = token ?: return
        if (sending || pending.isEmpty()) return
        sending = true
        val batch = pending.keys.take(50)
        val api = prefs.api()
        netExecutor.execute {
            try {
                val (results, info) = api.send(t, batch)
                main.post {
                    sending = false
                    val byCode = results.associateBy { it.code }
                    for (code in batch) {
                        val item = pending.remove(code) ?: continue
                        val r = byCode[code]
                        item.st = when (r?.status) {
                            "accepted" -> St.OK
                            "duplicate" -> St.DUP
                            null -> St.ERR
                            else -> St.ERR
                        }
                        item.msg = r?.message ?: "нет ответа по коду"
                        if (item.st == St.ERR) {
                            sessionCodes.remove(code) // позволим отсканировать ещё раз
                            feedback(St.ERR)
                        }
                    }
                    info?.let { applyCounters(it) }
                    adapter.notifyDataSetChanged()
                    flush()
                }
            } catch (e: Api1C.ApiException) {
                main.post {
                    sending = false
                    for (code in batch) {
                        pending.remove(code)?.let { it.st = St.ERR; it.msg = e.message ?: "" }
                        sessionCodes.remove(code)
                    }
                    adapter.notifyDataSetChanged()
                    feedback(St.ERR)
                    showLast(e.message ?: "Ошибка 1С", St.ERR)
                    if (e.httpCode == 404 || e.httpCode == 410) endSession(e.message ?: "Сеанс закрыт")
                }
            } catch (e: IOException) {
                main.post {
                    sending = false
                    for (code in batch) pending[code]?.st = St.RETRY
                    adapter.notifyDataSetChanged()
                    main.postDelayed({ flush() }, 3000)
                }
            }
        }
    }

    // ================= Вывод =================

    private fun applyCounters(info: Api1C.SessionInfo) {
        counterText.text = "Принято 1С: ${info.received}   ·   передано в форму: ${info.taken}" +
            if (pending.isNotEmpty()) "   ·   в очереди: ${pending.size}" else ""
    }

    private fun updateHeader() {
        sessionText.text = when {
            !prefs.isConfigured -> getString(R.string.hint_no_settings)
            token == null -> getString(R.string.hint_no_session)
            else -> "Сеанс: ${description.ifBlank { "документ 1С" }}"
        }
        if (token == null) counterText.text = ""
    }

    private fun showLast(text: String, st: St) {
        lastText.text = text
        lastText.setTextColor(st.color)
    }

    private fun feedback(st: St) {
        if (prefs.sound) {
            when (st) {
                St.OK -> tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                St.DUP -> tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 200)
                else -> tone?.startTone(ToneGenerator.TONE_SUP_ERROR, 400)
            }
        }
        val vib: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as? Vibrator
        }
        val ms = if (st == St.OK) 60L else 300L
        vib?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}
