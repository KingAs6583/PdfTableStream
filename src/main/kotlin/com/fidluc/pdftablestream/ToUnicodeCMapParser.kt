package com.fidluc.pdftablestream

/**
 * Parses PDF /ToUnicode CMap streams (`beginbfchar` and `beginbfrange`) to decode
 * hex glyph IDs (e.g. `<0024003A>`) into UTF-8 strings.
 */
internal class ToUnicodeCMap(
    private val charMap: Map<Int, String> = emptyMap(),
    private val codeLengths: Set<Int> = emptySet()
) {
    val isEmpty: Boolean get() = charMap.isEmpty()

    /**
     * Decodes a raw hex glyph payload (without surrounding `<` `>`) into a UTF-8 string.
     */
    fun decodeHex(hexDigits: String): String {
        val clean = buildString(hexDigits.length) {
            for (ch in hexDigits) {
                if (!ch.isWhitespace()) append(ch)
            }
        }
        if (clean.isEmpty()) return ""
        val padded = if (clean.length % 2 != 0) "${clean}0" else clean

        if (charMap.isEmpty()) {
            return decodeRawHexBytes(padded)
        }

        // Prefer 2-byte (4 hex chars) when 2-byte codes are present, then 1-byte (2 hex chars).
        val preferTwoByte = 2 in codeLengths
        val preferOneByte = 1 in codeLengths
        val sb = StringBuilder()
        var i = 0
        while (i < padded.length) {
            var matched = false
            if (preferTwoByte && i + 4 <= padded.length) {
                val code = padded.substring(i, i + 4).toInt(16)
                val mapped = charMap[code]
                if (mapped != null) {
                    sb.append(mapped)
                    i += 4
                    matched = true
                }
            }
            if (!matched && preferOneByte && i + 2 <= padded.length) {
                val code = padded.substring(i, i + 2).toInt(16)
                val mapped = charMap[code]
                if (mapped != null) {
                    sb.append(mapped)
                    i += 2
                    matched = true
                }
            }
            if (!matched) {
                val step = if (preferTwoByte && i + 4 <= padded.length) 4 else 2
                val code = padded.substring(i, i + step).toInt(16)
                if (code in 0x20..0xFFFF) {
                    sb.append(code.toChar())
                }
                i += step
            }
        }
        return sb.toString()
    }

    /**
     * Decodes a literal PDF string's raw bytes when a font uses a /ToUnicode CMap
     * with single-byte character codes.
     */
    fun decodeLiteralBytes(bytes: ByteArray): String {
        if (charMap.isEmpty()) {
            return String(bytes, Charsets.ISO_8859_1)
        }
        val sb = StringBuilder(bytes.size)
        if (2 in codeLengths && bytes.size % 2 == 0) {
            var i = 0
            while (i + 1 < bytes.size) {
                val code = ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
                val mapped = charMap[code]
                if (mapped != null) {
                    sb.append(mapped)
                    i += 2
                    continue
                }
                val b1 = bytes[i].toInt() and 0xFF
                sb.append(charMap[b1] ?: b1.toChar().toString())
                i += 1
            }
            return sb.toString()
        }
        for (b in bytes) {
            val code = b.toInt() and 0xFF
            sb.append(charMap[code] ?: code.toChar().toString())
        }
        return sb.toString()
    }

    private fun decodeRawHexBytes(paddedHex: String): String {
        val bytes = ByteArray(paddedHex.length / 2)
        for (i in bytes.indices) {
            bytes[i] = paddedHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return String(bytes, Charsets.ISO_8859_1)
    }

    companion object {
        val EMPTY = ToUnicodeCMap()

        private val BFCHAR_BLOCK = Regex("""beginbfchar\s*(.*?)\s*endbfchar""", RegexOption.DOT_MATCHES_ALL)
        private val BFRANGE_BLOCK = Regex("""beginbfrange\s*(.*?)\s*endbfrange""", RegexOption.DOT_MATCHES_ALL)
        private val BFCHAR_ENTRY = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""")
        private val BFRANGE_DIRECT = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""")
        private val BFRANGE_ARRAY = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL)
        private val HEX_TOKEN = Regex("""<([0-9A-Fa-f]+)>""")

        fun parse(cmapBytes: ByteArray): ToUnicodeCMap {
            val text = String(cmapBytes, Charsets.ISO_8859_1)
            val map = HashMap<Int, String>()
            val lengths = HashSet<Int>()

            for (blockMatch in BFCHAR_BLOCK.findAll(text)) {
                val body = blockMatch.groupValues[1]
                for (entry in BFCHAR_ENTRY.findAll(body)) {
                    val srcHex = entry.groupValues[1]
                    val dstHex = entry.groupValues[2]
                    val srcCode = srcHex.toIntOrNull(16) ?: continue
                    lengths.add((srcHex.length + 1) / 2)
                    map[srcCode] = hexToUtf8String(dstHex)
                }
            }

            for (blockMatch in BFRANGE_BLOCK.findAll(text)) {
                val body = blockMatch.groupValues[1]
                for (entry in BFRANGE_ARRAY.findAll(body)) {
                    val start = entry.groupValues[1].toIntOrNull(16) ?: continue
                    val end = entry.groupValues[2].toIntOrNull(16) ?: continue
                    lengths.add((entry.groupValues[1].length + 1) / 2)
                    val arrayBody = entry.groupValues[3]
                    var offset = 0
                    for (hexMatch in HEX_TOKEN.findAll(arrayBody)) {
                        val code = start + offset
                        if (code > end) break
                        map[code] = hexToUtf8String(hexMatch.groupValues[1])
                        offset++
                    }
                }
                for (entry in BFRANGE_DIRECT.findAll(body)) {
                    val start = entry.groupValues[1].toIntOrNull(16) ?: continue
                    val end = entry.groupValues[2].toIntOrNull(16) ?: continue
                    val dstStart = entry.groupValues[3].toIntOrNull(16) ?: continue
                    lengths.add((entry.groupValues[1].length + 1) / 2)
                    val count = (end - start).coerceAtMost(0xFFFF)
                    for (offset in 0..count) {
                        val code = start + offset
                        val unicodeVal = dstStart + offset
                        map[code] = String(Character.toChars(unicodeVal))
                    }
                }
            }

            return ToUnicodeCMap(map, lengths)
        }

        private fun hexToUtf8String(hex: String): String {
            val clean = if (hex.length % 2 != 0) "0$hex" else hex
            if (clean.length <= 4) {
                val codePoint = clean.toIntOrNull(16) ?: return ""
                return String(Character.toChars(codePoint))
            }
            val bytes = ByteArray(clean.length / 2)
            for (i in bytes.indices) {
                bytes[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return String(bytes, Charsets.UTF_16BE)
        }
    }
}
