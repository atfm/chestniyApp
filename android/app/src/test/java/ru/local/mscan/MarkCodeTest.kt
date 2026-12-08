package ru.local.mscan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkCodeTest {
    private val gs = MarkCode.GS

    // Пример структуры кода (значения вымышленные, GTIN с правильной контрольной цифрой)
    private val code = "0104601234567893" + "21" + "AbC123xYz-+_1" + gs + "91" + "EE11" + gs + "92" +
        "dGVzdGNyeXB0b3RhaWxkYXRhMTIzNDU2Nzg5MGFiY2Q="

    @Test
    fun parsesGtinAndSerial() {
        val p = MarkCode.parse(code)
        assertTrue(p.isItemCode)
        assertEquals("04601234567893", p.gtin)
        assertEquals("AbC123xYz-+_1", p.serial)
        assertTrue(p.hasGs)
        assertTrue(p.gtinValid)
    }

    @Test
    fun detectsBadCheckDigit() {
        assertTrue(MarkCode.gtinCheckDigitOk("04601234567893"))
        assertFalse(MarkCode.gtinCheckDigitOk("04601234567894"))
        assertTrue(MarkCode.gtinCheckDigitOk("00000000000000"))
    }

    @Test
    fun normalizeStripsPrefixesKeepsGs() {
        assertEquals(code, MarkCode.normalize("]d2$code\r\n"))
        assertEquals(code, MarkCode.normalize("$gs$code"))
        assertEquals(2, MarkCode.normalize(code).count { it == gs })
    }

    @Test
    fun boxCodeIsNotItemCode() {
        val p = MarkCode.parse("00146012345678901234")
        assertFalse(p.isItemCode)
    }

    @Test
    fun sessionQr() {
        val t = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val s = SessionQr.parse("MSCAN1|$t|Реализация товаров ЦБ-000123")!!
        assertEquals(t, s.token)
        assertEquals("Реализация товаров ЦБ-000123", s.description)
        assertNull(SessionQr.parse("MSCAN1|../../etc|x"))
        assertNull(SessionQr.parse("https://evil/|$t"))
    }
}
