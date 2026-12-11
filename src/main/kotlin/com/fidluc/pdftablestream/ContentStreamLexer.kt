package com.fidluc.pdftablestream

import java.io.ByteArrayOutputStream

internal data class VectorLine(
    val x1: Float,
    val topDownY1: Float,
    val x2: Float,
    val topDownY2: Float
)

internal data class LexedPageContent(
    val textChunks: List<TextChunk>,
    val vectorLines: List<VectorLine>
)

/**
 * Extracts positioned [TextChunk]s (via `Tm`, `Td`, `TD`, `TL`, `T*`, `Tf`, `Tj`, `TJ`)
 * and vector ruling [VectorLine]s (via `m`, `l`, `re`, `S`/`f`/`B`) from a page's PDF
 * content stream, converting bottom-left PDF coordinates to normalized top-down coordinates.
 */
internal class ContentStreamLexer(
    private val pageHeight: Float,
    private val fontCMaps: Map<String, ToUnicodeCMap>
) {
    private sealed class Token {
        data class Num(val value: Float) : Token()
        data class Name(val value: String) : Token()
        data class LiteralStr(val bytes: ByteArray) : Token()
        data class HexStr(val hex: String) : Token()
        data class Arr(val items: List<Token>) : Token()
        data class Op(val name: String) : Token()
    }

    private data class Matrix(
        val a: Float = 1f,
        val b: Float = 0f,
        val c: Float = 0f,
        val d: Float = 1f,
        val e: Float = 0f,
        val f: Float = 0f
    ) {
        fun multiply(other: Matrix): Matrix = Matrix(
            a = a * other.a + b * other.c,
            b = a * other.b + b * other.d,
            c = c * other.a + d * other.c,
            d = c * other.b + d * other.d,
            e = e * other.a + f * other.c + other.e,
            f = e * other.b + f * other.d + other.f
        )

        fun transformPoint(x: Float, y: Float): Pair<Float, Float> {
            return (a * x + c * y + e) to (b * x + d * y + f)
        }

        companion object {
            val IDENTITY = Matrix()
        }
    }

    private data class GraphicsState(
        var ctm: Matrix = Matrix.IDENTITY,
        var fontName: String = "",
        var fontSize: Float = 12f,
        var leading: Float = 0f
    )

    fun lex(contentBytes: ByteArray): LexedPageContent {
        val tokens = tokenize(contentBytes)
        val textChunks = ArrayList<TextChunk>()
        val vectorLines = ArrayList<VectorLine>()

        val stateStack = ArrayDeque<GraphicsState>()
        var state = GraphicsState()

        var inText = false
        var textMatrix = Matrix.IDENTITY
        var textLineMatrix = Matrix.IDENTITY

        // Path construction state
        val pendingLines = ArrayList<Pair<Pair<Float, Float>, Pair<Float, Float>>>()
        var currentPoint: Pair<Float, Float>? = null
        var subpathStart: Pair<Float, Float>? = null

        val operands = ArrayList<Token>()

        for (tok in tokens) {
            if (tok !is Token.Op) {
                operands.add(tok)
                continue
            }

            when (tok.name) {
                // Graphics state stack
                "q" -> stateStack.addLast(state.copy())
                "Q" -> if (stateStack.isNotEmpty()) state = stateStack.removeLast()
                "cm" -> {
                    if (operands.size >= 6) {
                        val m = readMatrix(operands, operands.size - 6)
                        state.ctm = m.multiply(state.ctm)
                    }
                }

                // Path construction
                "m" -> {
                    if (operands.size >= 2) {
                        val x = (operands[operands.size - 2] as? Token.Num)?.value ?: 0f
                        val y = (operands[operands.size - 1] as? Token.Num)?.value ?: 0f
                        val pt = x to y
                        currentPoint = pt
                        subpathStart = pt
                    }
                }
                "l" -> {
                    if (operands.size >= 2 && currentPoint != null) {
                        val x = (operands[operands.size - 2] as? Token.Num)?.value ?: 0f
                        val y = (operands[operands.size - 1] as? Token.Num)?.value ?: 0f
                        val next = x to y
                        pendingLines.add(currentPoint to next)
                        currentPoint = next
                    }
                }
                "h" -> {
                    if (currentPoint != null && subpathStart != null) {
                        pendingLines.add(currentPoint to subpathStart)
                        currentPoint = subpathStart
                    }
                }
                "re" -> {
                    if (operands.size >= 4) {
                        val x = (operands[operands.size - 4] as? Token.Num)?.value ?: 0f
                        val y = (operands[operands.size - 3] as? Token.Num)?.value ?: 0f
                        val w = (operands[operands.size - 2] as? Token.Num)?.value ?: 0f
                        val h = (operands[operands.size - 1] as? Token.Num)?.value ?: 0f
                        val p0 = x to y
                        val p1 = (x + w) to y
                        val p2 = (x + w) to (y + h)
                        val p3 = x to (y + h)
                        pendingLines.add(p0 to p1)
                        pendingLines.add(p1 to p2)
                        pendingLines.add(p2 to p3)
                        pendingLines.add(p3 to p0)
                        currentPoint = p0
                        subpathStart = p0
                    }
                }
                "S", "s", "f", "F", "f*", "B", "B*", "b", "b*" -> {
                    if (tok.name == "s" || tok.name == "b" || tok.name == "b*") {
                        if (currentPoint != null && subpathStart != null) {
                            pendingLines.add(currentPoint to subpathStart)
                        }
                    }
                    for ((pA, pB) in pendingLines) {
                        val (ax, ay) = state.ctm.transformPoint(pA.first, pA.second)
                        val (bx, by) = state.ctm.transformPoint(pB.first, pB.second)
                        vectorLines.add(
                            VectorLine(
                                x1 = ax,
                                topDownY1 = pageHeight - ay,
                                x2 = bx,
                                topDownY2 = pageHeight - by
                            )
                        )
                    }
                    pendingLines.clear()
                    currentPoint = null
                    subpathStart = null
                }
                "n" -> {
                    pendingLines.clear()
                    currentPoint = null
                    subpathStart = null
                }

                // Text object
                "BT" -> {
                    inText = true
                    textMatrix = Matrix.IDENTITY
                    textLineMatrix = Matrix.IDENTITY
                }
                "ET" -> {
                    inText = false
                }
                "Tf" -> {
                    if (operands.size >= 2) {
                        val name = (operands[operands.size - 2] as? Token.Name)?.value ?: ""
                        val size = (operands[operands.size - 1] as? Token.Num)?.value ?: 12f
                        state.fontName = name
                        state.fontSize = size
                    }
                }
                "TL" -> {
                    if (operands.isNotEmpty()) {
                        state.leading = (operands.last() as? Token.Num)?.value ?: 0f
                    }
                }
                "Tm" -> {
                    if (operands.size >= 6) {
                        val m = readMatrix(operands, operands.size - 6)
                        textMatrix = m
                        textLineMatrix = m
                    }
                }
                "Td" -> {
                    if (operands.size >= 2) {
                        val tx = (operands[operands.size - 2] as? Token.Num)?.value ?: 0f
                        val ty = (operands[operands.size - 1] as? Token.Num)?.value ?: 0f
                        textLineMatrix = Matrix(e = tx, f = ty).multiply(textLineMatrix)
                        textMatrix = textLineMatrix
                    }
                }
                "TD" -> {
                    if (operands.size >= 2) {
                        val tx = (operands[operands.size - 2] as? Token.Num)?.value ?: 0f
                        val ty = (operands[operands.size - 1] as? Token.Num)?.value ?: 0f
                        state.leading = -ty
                        textLineMatrix = Matrix(e = tx, f = ty).multiply(textLineMatrix)
                        textMatrix = textLineMatrix
                    }
                }
                "T*" -> {
                    textLineMatrix = Matrix(e = 0f, f = -state.leading).multiply(textLineMatrix)
                    textMatrix = textLineMatrix
                }
                "Tj" -> {
                    if (inText && operands.isNotEmpty()) {
                        val str = decodeTextToken(operands.last(), state.fontName)
                        if (str.isNotBlank()) {
                            emitTextChunk(str, textMatrix, state, textChunks)
                        }
                    }
                }
                "TJ" -> {
                    if (inText && operands.isNotEmpty()) {
                        val arr = operands.last() as? Token.Arr
                        if (arr != null) {
                            val combined = StringBuilder()
                            for (item in arr.items) {
                                when (item) {
                                    is Token.Num -> {
                                        // Negative kerning adjustment > ~120/1000 em typically represents a space.
                                        if (item.value <= -120f && combined.isNotEmpty() && !combined.endsWith(' ')) {
                                            combined.append(' ')
                                        }
                                    }
                                    is Token.LiteralStr, is Token.HexStr -> {
                                        combined.append(decodeTextToken(item, state.fontName))
                                    }
                                    else -> Unit
                                }
                            }
                            val str = combined.toString()
                            if (str.isNotBlank()) {
                                emitTextChunk(str, textMatrix, state, textChunks)
                            }
                        }
                    }
                }
                "'" -> {
                    if (inText && operands.isNotEmpty()) {
                        textLineMatrix = Matrix(e = 0f, f = -state.leading).multiply(textLineMatrix)
                        textMatrix = textLineMatrix
                        val str = decodeTextToken(operands.last(), state.fontName)
                        if (str.isNotBlank()) {
                            emitTextChunk(str, textMatrix, state, textChunks)
                        }
                    }
                }
                "\"" -> {
                    if (inText && operands.size >= 3) {
                        textLineMatrix = Matrix(e = 0f, f = -state.leading).multiply(textLineMatrix)
                        textMatrix = textLineMatrix
                        val str = decodeTextToken(operands.last(), state.fontName)
                        if (str.isNotBlank()) {
                            emitTextChunk(str, textMatrix, state, textChunks)
                        }
                    }
                }
            }

            operands.clear()
        }

        return LexedPageContent(textChunks, vectorLines)
    }

    private fun emitTextChunk(
        text: String,
        textMatrix: Matrix,
        state: GraphicsState,
        out: MutableList<TextChunk>
    ) {
        val combined = textMatrix.multiply(state.ctm)
        val x = combined.e
        val topDownY = pageHeight - combined.f
        val effectiveHeight = kotlin.math.abs(state.fontSize * combined.d).coerceAtLeast(1f)
        val estimatedWidth = text.length * effectiveHeight * 0.5f
        out.add(
            TextChunk(
                text = text.trim(),
                x = x,
                topDownY = topDownY,
                width = estimatedWidth,
                height = effectiveHeight
            )
        )
    }

    private fun decodeTextToken(token: Token, fontName: String): String {
        val cmap = fontCMaps[fontName]
        return when (token) {
            is Token.HexStr -> cmap?.decodeHex(token.hex) ?: ToUnicodeCMap.EMPTY.decodeHex(token.hex)
            is Token.LiteralStr -> cmap?.decodeLiteralBytes(token.bytes) ?: String(token.bytes, Charsets.ISO_8859_1)
            else -> ""
        }
    }

    private fun readMatrix(operands: List<Token>, startIdx: Int): Matrix {
        val a = (operands[startIdx] as? Token.Num)?.value ?: 1f
        val b = (operands[startIdx + 1] as? Token.Num)?.value ?: 0f
        val c = (operands[startIdx + 2] as? Token.Num)?.value ?: 0f
        val d = (operands[startIdx + 3] as? Token.Num)?.value ?: 1f
        val e = (operands[startIdx + 4] as? Token.Num)?.value ?: 0f
        val f = (operands[startIdx + 5] as? Token.Num)?.value ?: 0f
        return Matrix(a, b, c, d, e, f)
    }

    private fun tokenize(bytes: ByteArray): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        val n = bytes.size

        while (i < n) {
            val b = bytes[i].toInt() and 0xFF
            when {
                isWhitespace(b) -> i++
                b == '%'.code -> {
                    while (i < n && bytes[i].toInt() != '\n'.code && bytes[i].toInt() != '\r'.code) i++
                }
                b == '('.code -> {
                    val (lit, nextIdx) = readLiteralString(bytes, i)
                    out.add(lit)
                    i = nextIdx
                }
                b == '<'.code -> {
                    if (i + 1 < n && bytes[i + 1].toInt() == '<'.code) {
                        // Dictionary << ... >>
                        i = skipDictionary(bytes, i)
                    } else {
                        val end = findByte(bytes, i + 1, '>'.code)
                        val hex = if (end >= 0) {
                            String(bytes, i + 1, end - (i + 1), Charsets.ISO_8859_1)
                        } else ""
                        out.add(Token.HexStr(hex))
                        i = if (end >= 0) end + 1 else n
                    }
                }
                b == '['.code -> {
                    val (arr, nextIdx) = readArray(bytes, i)
                    out.add(arr)
                    i = nextIdx
                }
                b == '/'.code -> {
                    val start = i
                    i++
                    while (i < n && !isDelimiterOrWhitespace(bytes[i].toInt() and 0xFF)) i++
                    out.add(Token.Name(String(bytes, start, i - start, Charsets.ISO_8859_1)))
                }
                else -> {
                    val start = i
                    while (i < n && !isDelimiterOrWhitespace(bytes[i].toInt() and 0xFF)) i++
                    val word = String(bytes, start, i - start, Charsets.ISO_8859_1)
                    if (word == "BI") {
                        i = skipInlineImage(bytes, i)
                    } else {
                        val num = word.toFloatOrNull()
                        if (num != null) {
                            out.add(Token.Num(num))
                        } else if (word.isNotEmpty()) {
                            out.add(Token.Op(word))
                        }
                    }
                }
            }
        }
        return out
    }

    private fun readLiteralString(bytes: ByteArray, startIdx: Int): Pair<Token.LiteralStr, Int> {
        val buf = ByteArrayOutputStream()
        var i = startIdx + 1
        var depth = 1
        val n = bytes.size
        while (i < n && depth > 0) {
            val c = bytes[i].toInt() and 0xFF
            when (c) {
                '\\'.code -> {
                    i++
                    if (i >= n) break
                    val esc = bytes[i].toInt() and 0xFF
                    when (esc) {
                        'n'.code -> buf.write('\n'.code)
                        'r'.code -> buf.write('\r'.code)
                        't'.code -> buf.write('\t'.code)
                        'b'.code -> buf.write('\b'.code)
                        'f'.code -> buf.write(0x0C)
                        '('.code, ')'.code, '\\'.code -> buf.write(esc)
                        '\r'.code -> if (i + 1 < n && bytes[i + 1].toInt() == '\n'.code) i++
                        '\n'.code -> Unit
                        in '0'.code..'7'.code -> {
                            var oct = esc - '0'.code
                            var digits = 1
                            while (digits < 3 && i + 1 < n) {
                                val next = bytes[i + 1].toInt() and 0xFF
                                if (next in '0'.code..'7'.code) {
                                    oct = (oct shl 3) + (next - '0'.code)
                                    i++
                                    digits++
                                } else break
                            }
                            buf.write(oct and 0xFF)
                        }
                        else -> buf.write(esc)
                    }
                    i++
                }
                '('.code -> {
                    depth++
                    buf.write(c)
                    i++
                }
                ')'.code -> {
                    depth--
                    if (depth > 0) buf.write(c)
                    i++
                }
                else -> {
                    buf.write(c)
                    i++
                }
            }
        }
        return Token.LiteralStr(buf.toByteArray()) to i
    }

    private fun readArray(bytes: ByteArray, startIdx: Int): Pair<Token.Arr, Int> {
        val items = ArrayList<Token>()
        var i = startIdx + 1
        val n = bytes.size
        while (i < n) {
            val b = bytes[i].toInt() and 0xFF
            when {
                isWhitespace(b) -> i++
                b == ']'.code -> return Token.Arr(items) to (i + 1)
                b == '('.code -> {
                    val (lit, next) = readLiteralString(bytes, i)
                    items.add(lit)
                    i = next
                }
                b == '<'.code -> {
                    val end = findByte(bytes, i + 1, '>'.code)
                    val hex = if (end >= 0) String(bytes, i + 1, end - (i + 1), Charsets.ISO_8859_1) else ""
                    items.add(Token.HexStr(hex))
                    i = if (end >= 0) end + 1 else n
                }
                else -> {
                    val start = i
                    while (i < n && !isDelimiterOrWhitespace(bytes[i].toInt() and 0xFF)) i++
                    val word = String(bytes, start, i - start, Charsets.ISO_8859_1)
                    val num = word.toFloatOrNull()
                    if (num != null) items.add(Token.Num(num))
                }
            }
        }
        return Token.Arr(items) to n
    }

    private fun skipDictionary(bytes: ByteArray, startIdx: Int): Int {
        var i = startIdx + 2
        var depth = 1
        val n = bytes.size
        while (i < n - 1 && depth > 0) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            if (b0 == '<'.code && b1 == '<'.code) {
                depth++
                i += 2
            } else if (b0 == '>'.code && b1 == '>'.code) {
                depth--
                i += 2
            } else {
                i++
            }
        }
        return i
    }

    private fun skipInlineImage(bytes: ByteArray, startIdx: Int): Int {
        var i = startIdx
        val n = bytes.size
        while (i < n - 1) {
            if (bytes[i].toInt() == 'E'.code && bytes[i + 1].toInt() == 'I'.code) {
                val prevWs = i == 0 || isWhitespace(bytes[i - 1].toInt() and 0xFF)
                val nextWs = i + 2 >= n || isWhitespace(bytes[i + 2].toInt() and 0xFF)
                if (prevWs && nextWs) return i + 2
            }
            i++
        }
        return n
    }

    private fun findByte(bytes: ByteArray, start: Int, target: Int): Int {
        for (i in start until bytes.size) {
            if ((bytes[i].toInt() and 0xFF) == target) return i
        }
        return -1
    }

    private fun isWhitespace(b: Int): Boolean =
        b == 0x20 || b == 0x0A || b == 0x0D || b == 0x09 || b == 0x0C || b == 0x00

    private fun isDelimiterOrWhitespace(b: Int): Boolean =
        isWhitespace(b) || b == '('.code || b == ')'.code || b == '<'.code || b == '>'.code ||
            b == '['.code || b == ']'.code || b == '{'.code || b == '}'.code || b == '/'.code || b == '%'.code
}
