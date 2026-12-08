package ru.local.mscan

/**
 * Разбор и нормализация кода маркировки «Честного знака» (GS1 DataMatrix).
 *
 * Структура кода: (01) GTIN, 14 цифр → (21) серийный номер → GS → (91) ключ проверки → GS → (92)/(93) код проверки.
 * Символ GS (0x1D) обязателен: без него 1С не отделит серийный номер от крипто-хвоста.
 * zxing-cpp в режиме TextMode.PLAIN отдаёт FNC1-разделители внутри кода именно как GS.
 */
object MarkCode {
    const val GS = '\u001D'

    data class Parsed(
        val raw: String,
        val gtin: String?,
        val serial: String?,
        val hasGs: Boolean,
        val gtinValid: Boolean,
    ) {
        /** Похоже на код маркировки товара (начинается с 01 + GTIN + 21) */
        val isItemCode: Boolean get() = gtin != null
    }

    /** Убрать служебные префиксы и переводы строк, оставить GS-разделители как есть. */
    fun normalize(text: String): String {
        var s = text.trimEnd('\r', '\n')
        // Символьный идентификатор GS1 DataMatrix / GS1-128 / GS1 QR, если декодер его добавил
        for (prefix in listOf("]d2", "]C1", "]Q3")) {
            if (s.startsWith(prefix)) {
                s = s.substring(prefix.length)
                break
            }
        }
        // Ведущий FNC1, переданный как GS, — 1С он не нужен
        if (s.isNotEmpty() && s[0] == GS) s = s.substring(1)
        return s
    }

    fun parse(code: String): Parsed {
        val hasGs = code.indexOf(GS) >= 0
        if (code.length >= 19 &&
            code.startsWith("01") &&
            code.substring(2, 16).all { it.isDigit() } &&
            code.substring(16, 18) == "21"
        ) {
            val gtin = code.substring(2, 16)
            val gsPos = code.indexOf(GS, 18)
            val serial = code.substring(18, if (gsPos < 0) code.length else gsPos)
            return Parsed(code, gtin, serial, hasGs, gtinCheckDigitOk(gtin))
        }
        return Parsed(code, null, null, hasGs, false)
    }

    /** Контрольная цифра GTIN-14 (защита от ошибочного распознавания). */
    fun gtinCheckDigitOk(gtin: String): Boolean {
        if (gtin.length != 14 || !gtin.all { it.isDigit() }) return false
        var sum = 0
        for (i in 0 until 13) {
            val d = gtin[i] - '0'
            sum += if (i % 2 == 0) d * 3 else d
        }
        val check = (10 - sum % 10) % 10
        return check == gtin[13] - '0'
    }

    /** Короткое представление для экрана телефона. */
    fun display(code: String): String {
        val p = parse(code)
        return if (p.isItemCode) "${p.gtin} · ${p.serial}"
        else code.replace(GS.toString(), "␝").let { if (it.length > 40) it.take(40) + "…" else it }
    }
}

/**
 * QR-код, который показывает 1С в окне «Подключение телефона».
 * Формат: MSCAN1|<токен сеанса, 64 hex>|<описание документа>
 * Адреса сервера в QR нет: телефон отправляет данные только на сервер из своих настроек.
 */
object SessionQr {
    private const val PREFIX = "MSCAN1|"
    private val TOKEN_RE = Regex("^[0-9a-f]{32,64}$")

    data class Session(val token: String, val description: String)

    fun isSessionQr(text: String): Boolean = text.startsWith(PREFIX)

    fun parse(text: String): Session? {
        if (!isSessionQr(text)) return null
        val parts = text.removePrefix(PREFIX).split('|', limit = 2)
        val token = parts[0].trim().lowercase()
        if (!TOKEN_RE.matches(token)) return null
        val descr = if (parts.size > 1) parts[1].trim() else ""
        return Session(token, descr)
    }
}
