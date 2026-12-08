package ru.local.mscan

import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import java.io.IOException
import java.util.concurrent.Executors

class SettingsActivity : ComponentActivity() {

    private lateinit var prefs: Prefs
    private val net = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)

        val url = findViewById<EditText>(R.id.url)
        val login = findViewById<EditText>(R.id.login)
        val password = findViewById<EditText>(R.id.password)
        val sound = findViewById<CheckBox>(R.id.sound)
        val result = findViewById<TextView>(R.id.checkResult)

        url.setText(prefs.url)
        login.setText(prefs.login)
        sound.isChecked = prefs.sound
        if (prefs.hasPassword) password.hint = getString(R.string.password_keep)

        fun currentPassword() = password.text.toString().ifEmpty { prefs.password }

        findViewById<Button>(R.id.btnCheck).setOnClickListener {
            val u = Prefs.normalizeUrl(url.text.toString())
            if (!u.startsWith("https://") && !u.startsWith("http://")) {
                result.setTextColor(Color.RED)
                result.text = "Адрес должен начинаться с https://"
                return@setOnClickListener
            }
            result.setTextColor(Color.GRAY)
            result.text = "Проверка…"
            val api = Api1C(u, login.text.toString().trim(), currentPassword())
            net.execute {
                val (ok, msg) = try {
                    true to api.ping()
                } catch (e: IOException) {
                    false to (e.message ?: e.javaClass.simpleName)
                }
                main.post {
                    result.setTextColor(if (ok) Color.parseColor("#2E7D32") else Color.RED)
                    result.text = if (ok) "Связь есть: $msg" else "Ошибка: $msg"
                }
            }
        }

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            prefs.url = url.text.toString()
            prefs.login = login.text.toString()
            if (password.text.isNotEmpty()) prefs.password = password.text.toString()
            prefs.sound = sound.isChecked
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        net.shutdown()
    }
}
