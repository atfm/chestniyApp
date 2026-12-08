package ru.local.mscan

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Клиент HTTP-сервиса расширения 1С (корневой URL «mscan»).
 *
 *   GET  {base}/ping                     — проверка связи и прав
 *   GET  {base}/session/{token}          — состояние сеанса
 *   POST {base}/session/{token}/codes    — передать коды: {"codes":["..."]}
 *
 * Только HttpURLConnection из Android: никаких сторонних сетевых библиотек.
 */
class Api1C(
    private val baseUrl: String,
    private val login: String,
    private val password: String,
) {
    class ApiException(val httpCode: Int, message: String) : IOException(message)

    data class SessionInfo(
        val active: Boolean,
        val description: String,
        val received: Int,
        val taken: Int,
        val message: String,
    )

    data class CodeResult(val code: String, val status: String, val message: String)

    fun ping(): String {
        val json = request("GET", "$baseUrl/ping", null)
        return json.optString("message", "OK")
    }

    fun session(token: String): SessionInfo =
        parseSession(request("GET", "$baseUrl/session/$token", null))

    fun send(token: String, codes: List<String>): Pair<List<CodeResult>, SessionInfo?> {
        val body = JSONObject().put("codes", JSONArray(codes))
        val json = request("POST", "$baseUrl/session/$token/codes", body.toString())
        val arr = json.optJSONArray("results") ?: JSONArray()
        val results = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            CodeResult(o.optString("code"), o.optString("status"), o.optString("message"))
        }
        val session = json.optJSONObject("session")?.let { parseSession(it) }
        return results to session
    }

    private fun parseSession(o: JSONObject) = SessionInfo(
        active = o.optBoolean("active", false),
        description = o.optString("description", ""),
        received = o.optInt("received", 0),
        taken = o.optInt("taken", 0),
        message = o.optString("message", ""),
    )

    private fun request(method: String, url: String, body: String?): JSONObject {
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            throw ApiException(0, "Неверный адрес сервера в настройках")
        }
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 5000
            conn.readTimeout = 15000
            conn.useCaches = false
            conn.instanceFollowRedirects = false // не уходим по перенаправлениям на чужие адреса
            val auth = Base64.encodeToString("$login:$password".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            conn.setRequestProperty("Authorization", "Basic $auth")
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).optString("message") }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: when (code) {
                        401 -> "1С: неверный логин или пароль"
                        403 -> "1С: у пользователя нет прав на сервис сканера"
                        404 -> "Сеанс не найден или закрыт. Отсканируйте QR заново"
                        else -> "Ошибка сервера 1С: HTTP $code"
                    }
                throw ApiException(code, msg)
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}
