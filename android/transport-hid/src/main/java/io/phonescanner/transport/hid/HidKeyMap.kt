package io.phonescanner.transport.hid

import io.phonescanner.core.model.AutoEnterMode
import io.phonescanner.core.model.AutoEnterPolicy

object HidKeyMap {
    const val MOD_NONE: Byte = 0x00
    const val MOD_LSHIFT: Byte = 0x02
    const val USAGE_ENTER: Byte = 0x28

    data class KeyStroke(val modifier: Byte, val usageId: Byte) {
        fun toPressReport(): ByteArray = byteArrayOf(modifier, 0, usageId, 0, 0, 0, 0, 0)
    }

    data class UnsupportedChar(val index: Int, val char: Char, val codePointHex: String)

    data class EncodeResult(
        val strokes: List<KeyStroke>,
        val unsupported: List<UnsupportedChar>
    ) {
        val hasUnsupported: Boolean get() = unsupported.isNotEmpty()
    }

    private val table: Map<Char, KeyStroke> = buildMap {
        for (i in 0 until 26) {
            val code = (0x04 + i).toByte()
            put(('a' + i), KeyStroke(MOD_NONE, code))
            put(('A' + i), KeyStroke(MOD_LSHIFT, code))
        }
        val shiftedDigits = "!@#$%^&*()"
        for (i in 1..9) {
            val code = (0x1E + i - 1).toByte()
            put(('0' + i), KeyStroke(MOD_NONE, code))
            put(shiftedDigits[i - 1], KeyStroke(MOD_LSHIFT, code))
        }
        put('0', KeyStroke(MOD_NONE, 0x27.toByte()))
        put(')', KeyStroke(MOD_LSHIFT, 0x27.toByte()))
        put('\n', KeyStroke(MOD_NONE, 0x28.toByte()))
        put('\t', KeyStroke(MOD_NONE, 0x2B.toByte()))
        put(' ', KeyStroke(MOD_NONE, 0x2C.toByte()))
        put('-', KeyStroke(MOD_NONE, 0x2D.toByte()))
        put('_', KeyStroke(MOD_LSHIFT, 0x2D.toByte()))
        put('=', KeyStroke(MOD_NONE, 0x2E.toByte()))
        put('+', KeyStroke(MOD_LSHIFT, 0x2E.toByte()))
        put('[', KeyStroke(MOD_NONE, 0x2F.toByte()))
        put('{', KeyStroke(MOD_LSHIFT, 0x2F.toByte()))
        put(']', KeyStroke(MOD_NONE, 0x30.toByte()))
        put('}', KeyStroke(MOD_LSHIFT, 0x30.toByte()))
        put('\\', KeyStroke(MOD_NONE, 0x31.toByte()))
        put('|', KeyStroke(MOD_LSHIFT, 0x31.toByte()))
        put(';', KeyStroke(MOD_NONE, 0x33.toByte()))
        put(':', KeyStroke(MOD_LSHIFT, 0x33.toByte()))
        put('\'', KeyStroke(MOD_NONE, 0x34.toByte()))
        put('"', KeyStroke(MOD_LSHIFT, 0x34.toByte()))
        put('`', KeyStroke(MOD_NONE, 0x35.toByte()))
        put('~', KeyStroke(MOD_LSHIFT, 0x35.toByte()))
        put(',', KeyStroke(MOD_NONE, 0x36.toByte()))
        put('<', KeyStroke(MOD_LSHIFT, 0x36.toByte()))
        put('.', KeyStroke(MOD_NONE, 0x37.toByte()))
        put('>', KeyStroke(MOD_LSHIFT, 0x37.toByte()))
        put('/', KeyStroke(MOD_NONE, 0x38.toByte()))
        put('?', KeyStroke(MOD_LSHIFT, 0x38.toByte()))
    }

    fun encode(text: String): EncodeResult {
        val strokes = ArrayList<KeyStroke>(text.length)
        val unsupported = ArrayList<UnsupportedChar>()
        var idx = 0
        while (idx < text.length) {
            val ch = text[idx]
            if (ch == '\r') {
                if (idx + 1 < text.length && text[idx + 1] == '\n') idx++
                strokes.add(KeyStroke(MOD_NONE, 0x28.toByte()))
                idx++
                continue
            }
            val mapped = table[ch]
            if (mapped != null) {
                strokes.add(mapped)
            } else {
                unsupported.add(UnsupportedChar(idx, ch, String.format("U+%04X", ch.code)))
            }
            idx++
        }
        return EncodeResult(strokes, unsupported)
    }

    /**
     * Stage 1.2 Task A: Encodes raw scan text verbatim (preserving leading zeros, spaces, tabs,
     * case, internal line breaks, and collapsing CRLF to a single logical Enter) and appends
     * a trailing Enter stroke ONLY according to AutoEnterPolicy.
     * - Empty text returns 0 strokes under every mode.
     * - If any unsupported character exists, returns failure result with ZERO trailing Enter appended.
     */
    fun encodeWithAutoEnter(text: String, mode: AutoEnterMode): EncodeResult {
        if (text.isEmpty()) {
            return EncodeResult(emptyList(), emptyList())
        }
        val base = encode(text)
        if (base.hasUnsupported) {
            return base
        }
        if (!AutoEnterPolicy.shouldAppendEnter(text, mode)) {
            return base
        }
        val withEnter = ArrayList<KeyStroke>(base.strokes.size + 1)
        withEnter.addAll(base.strokes)
        withEnter.add(KeyStroke(MOD_NONE, USAGE_ENTER))
        return EncodeResult(withEnter, emptyList())
    }
}
