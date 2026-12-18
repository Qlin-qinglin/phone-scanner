package io.phonescanner.transport.hid

import io.phonescanner.core.model.AutoEnterMode
import io.phonescanner.core.model.AutoEnterPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HidKeyMapTest {
    @Test
    fun encodesAllUsAnsiCharsEnterAndTab() {
        val sample = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789 -=[]\\;',./`~!@#\$%^&*()_+{}|:\"<>?\t\n"
        val res = HidKeyMap.encode(sample)
        assertFalse(res.hasUnsupported)
        assertEquals(sample.length, res.strokes.size)
    }

    @Test
    fun reportsUnsupportedUnicodeWithoutSilentDrop() {
        val res = HidKeyMap.encode("SKU-中文-🚀")
        assertTrue(res.hasUnsupported)
        assertTrue(res.unsupported.any { it.char == '中' })
    }

    @Test
    fun stage12AutoEnterTestVectorsExactMatch() {
        val enter = HidKeyMap.KeyStroke(HidKeyMap.MOD_NONE, HidKeyMap.USAGE_ENTER)
        val space = HidKeyMap.KeyStroke(HidKeyMap.MOD_NONE, 0x2C.toByte())

        // 1. ABC123 + OFF -> ABC123 (6 keys, no Enter)
        val v1 = HidKeyMap.encodeWithAutoEnter("ABC123", AutoEnterMode.OFF)
        assertFalse(v1.hasUnsupported)
        assertEquals(6, v1.strokes.size)
        assertFalse(v1.strokes.last() == enter)

        // 2. ABC123 + SMART -> ABC123 + Enter (7 keys)
        val v2 = HidKeyMap.encodeWithAutoEnter("ABC123", AutoEnterMode.SMART)
        assertEquals(7, v2.strokes.size)
        assertEquals(enter, v2.strokes.last())

        // 3. ABC123 + ALWAYS -> ABC123 + Enter (7 keys)
        val v3 = HidKeyMap.encodeWithAutoEnter("ABC123", AutoEnterMode.ALWAYS)
        assertEquals(7, v3.strokes.size)
        assertEquals(enter, v3.strokes.last())

        // 4. ABC123\n + SMART -> ABC123 + single Enter (7 keys)
        val v4 = HidKeyMap.encodeWithAutoEnter("ABC123\n", AutoEnterMode.SMART)
        assertEquals(7, v4.strokes.size)
        assertEquals(1, v4.strokes.count { it == enter })
        assertEquals(enter, v4.strokes.last())

        // 5. ABC123\r + SMART -> ABC123 + single Enter (7 keys)
        val v5 = HidKeyMap.encodeWithAutoEnter("ABC123\r", AutoEnterMode.SMART)
        assertEquals(7, v5.strokes.size)
        assertEquals(1, v5.strokes.count { it == enter })

        // 6. ABC123\r\n + SMART -> ABC123 + single Enter (CRLF collapsed to 1 Enter, 7 keys)
        val v6 = HidKeyMap.encodeWithAutoEnter("ABC123\r\n", AutoEnterMode.SMART)
        assertEquals(7, v6.strokes.size)
        assertEquals(1, v6.strokes.count { it == enter })

        // 7. ABC123\r\n + ALWAYS -> ABC123 + Enter + Enter (8 keys)
        val v7 = HidKeyMap.encodeWithAutoEnter("ABC123\r\n", AutoEnterMode.ALWAYS)
        assertEquals(8, v7.strokes.size)
        assertEquals(2, v7.strokes.count { it == enter })
        assertEquals(enter, v7.strokes[6])
        assertEquals(enter, v7.strokes[7])

        // 8. 0012345 + SMART -> preserves leading zeros + Enter (8 keys)
        val v8 = HidKeyMap.encodeWithAutoEnter("0012345", AutoEnterMode.SMART)
        assertEquals(8, v8.strokes.size)
        assertEquals(0x27.toByte(), v8.strokes[0].usageId) // '0'
        assertEquals(0x27.toByte(), v8.strokes[1].usageId) // '0'
        assertEquals(enter, v8.strokes.last())

        // 9. ABC\nDEF + SMART -> ABC + Enter + DEF + Enter (8 keys, 2 Enters)
        val v9 = HidKeyMap.encodeWithAutoEnter("ABC\nDEF", AutoEnterMode.SMART)
        assertEquals(8, v9.strokes.size)
        assertEquals(enter, v9.strokes[3])
        assertEquals(enter, v9.strokes[7])

        // 10. "ABC " + SMART -> preserves trailing space + Enter (5 keys)
        val v10 = HidKeyMap.encodeWithAutoEnter("ABC ", AutoEnterMode.SMART)
        assertEquals(5, v10.strokes.size)
        assertEquals(space, v10.strokes[3])
        assertEquals(enter, v10.strokes[4])

        // 11. Empty string under any mode -> 0 keys (never sends Enter)
        for (mode in AutoEnterMode.values()) {
            assertFalse(AutoEnterPolicy.shouldAppendEnter("", mode))
            val emptyRes = HidKeyMap.encodeWithAutoEnter("", mode)
            assertFalse(emptyRes.hasUnsupported)
            assertTrue(emptyRes.strokes.isEmpty())
        }
    }

    @Test
    fun unsupportedTextDoesNotAppendTrailingEnter() {
        val res = HidKeyMap.encodeWithAutoEnter("中文测试", AutoEnterMode.ALWAYS)
        assertTrue(res.hasUnsupported)
        assertFalse(res.strokes.any { it.usageId == HidKeyMap.USAGE_ENTER })
    }
}
