package com.fidluc.pdftablestream

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.DataFormatException
import java.util.zip.Inflater

internal data class PdfPageRef(
    val pageIndex: Int,
    val mediaBoxHeight: Float,
    val contentObjIds: List<Int>,
    val fontObjIdsByName: Map<String, Int>
)

/**
 * Low-level, O(1)-heap PDF object & stream reader backed by [RandomAccessFile].
 *
 * Keeps only an integer->offset map in memory and decompresses at most one page
 * content stream at a time. Streams marked `/Subtype /Image` are skipped at the
 * byte-offset level without allocating or decoding image bytes.
 */
internal class PdfObjectReader private constructor(
    private val raf: RandomAccessFile,
    private val tempFile: File?,
    private val config: ParserConfig
) : Closeable {

    private val objectOffsets = HashMap<Int, Long>()
    private val objectGenerations = HashMap<Int, Int>()
    private val objStmIds = ArrayList<Int>()
    private val embeddedObjects = HashMap<Int, String>()
    private var objStmsLoaded = false
    private var rootObjId: Int? = null
    private var hasEncrypt: Boolean = false
    private var encryptObjId: Int? = null
    private var trailerId0: ByteArray? = null
    private var decryptor: PdfDecryptor? = null

    init {
        validateHeader()
        indexObjectsAndTrailer()
        if (hasEncrypt) {
            val encId = encryptObjId
                ?: throw EncryptedPdfException("PDF is encrypted (/Encrypt detected without object reference).")
            val encDict = readObjectHeaderText(encId)
            decryptor = PdfDecryptor.create(encDict, trailerId0, config.password)
        }
    }

    private fun validateHeader() {
        val len = raf.length()
        if (len < 8) {
            throw InvalidPdfException("Input is too small ($len bytes) to be a valid PDF.")
        }
        val probeLen = minOf(len, 1024L).toInt()
        val buf = ByteArray(probeLen)
        raf.seek(0L)
        raf.readFully(buf)
        val header = String(buf, Charsets.ISO_8859_1)
        if (!header.contains("%PDF-")) {
            throw InvalidPdfException("Missing %PDF- header; input does not appear to be a PDF file.")
        }
    }

    private fun indexObjectsAndTrailer() {
        val fileLen = raf.length()
        raf.seek(0L)

        // Read line-by-line using buffered byte scanning so we can jump over stream payloads.
        val lineBuf = ByteArrayOutputStream(256)
        val chunk = ByteArray(8192)
        var pos = 0L
        var lastDictSnippet = StringBuilder()

        while (pos < fileLen) {
            raf.seek(pos)
            val read = raf.read(chunk)
            if (read <= 0) break

            var i = 0
            var jumped = false
            while (i < read) {
                val b = chunk[i].toInt() and 0xFF
                val absBytePos = pos + i

                if (b == '\n'.code || b == '\r'.code) {
                    if (lineBuf.size() > 0) {
                        val line = lineBuf.toString("ISO-8859-1")
                        val lineStartOffset = absBytePos - lineBuf.size()
                        lineBuf.reset()

                        val trimmed = line.trim()
                        if (trimmed.contains("/Encrypt")) {
                            hasEncrypt = true
                            ENCRYPT_REF_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()?.let {
                                encryptObjId = it
                            }
                        }
                        if (trailerId0 == null && trimmed.contains("/ID")) {
                            PdfDecryptor.extractFirstIdBytes(trimmed)?.let { trailerId0 = it }
                        }
                        if (trimmed.contains("/Root")) {
                            val m = ROOT_REF_REGEX.find(trimmed)
                            if (m != null) {
                                rootObjId = m.groupValues[1].toIntOrNull()
                            }
                        }

                        // Match "N G obj"
                        val objMatch = OBJ_HEADER_REGEX.find(trimmed)
                        if (objMatch != null) {
                            val objNum = objMatch.groupValues[1].toIntOrNull()
                            val genNum = objMatch.groupValues[2].toIntOrNull() ?: 0
                            if (objNum != null) {
                                objectOffsets[objNum] = lineStartOffset
                                objectGenerations[objNum] = genNum
                                lastDictSnippet.clear()
                            }
                        }

                        if (lastDictSnippet.length < 2048) {
                            lastDictSnippet.append(line).append('\n')
                            if (trailerId0 == null && lastDictSnippet.contains("/ID")) {
                                PdfDecryptor.extractFirstIdBytes(lastDictSnippet.toString())?.let { trailerId0 = it }
                            }
                        }

                        if (trimmed == "stream" || trimmed.endsWith(" stream") || trimmed.endsWith(">>stream")) {
                            val dictStr = lastDictSnippet.toString()
                            if (OBJSTM_TYPE_REGEX.containsMatchIn(dictStr)) {
                                OBJ_HEADER_REGEX.find(dictStr.trimStart())?.groupValues?.get(1)?.toIntOrNull()?.let {
                                    objStmIds.add(it)
                                }
                            }
                            // Advance past \r\n if current byte is \r and next is \n
                            var streamDataStart = absBytePos + 1
                            if (b == '\r'.code && i + 1 < read && chunk[i + 1].toInt() == '\n'.code) {
                                streamDataStart++
                            } else if (b == '\r'.code && i + 1 >= read && streamDataStart < fileLen) {
                                raf.seek(streamDataStart)
                                if (raf.read() == '\n'.code) streamDataStart++
                            }

                            val jumpedTo = skipStreamPayload(streamDataStart, dictStr, fileLen)
                            lastDictSnippet.clear()
                            pos = jumpedTo
                            jumped = true
                            break
                        }
                    }
                } else {
                    if (lineBuf.size() < 4096) {
                        lineBuf.write(b)
                    }
                }
                i++
            }
            if (!jumped) {
                pos += read
            }
        }

        if (lineBuf.size() > 0) {
            val tail = lineBuf.toString("ISO-8859-1").trim()
            if (tail.contains("/Encrypt")) {
                hasEncrypt = true
                ENCRYPT_REF_REGEX.find(tail)?.groupValues?.get(1)?.toIntOrNull()?.let { encryptObjId = it }
            }
            if (trailerId0 == null && tail.contains("/ID")) {
                PdfDecryptor.extractFirstIdBytes(tail)?.let { trailerId0 = it }
            }
            if (rootObjId == null) {
                ROOT_REF_REGEX.find(tail)?.groupValues?.get(1)?.toIntOrNull()?.let { rootObjId = it }
            }
        }
    }

    private fun skipStreamPayload(streamDataStart: Long, dictSnippet: String, fileLen: Long): Long {
        val lenMatch = DIRECT_LENGTH_REGEX.find(dictSnippet)
        if (lenMatch != null) {
            val streamLen = lenMatch.groupValues[1].toLongOrNull()
            if (streamLen != null && streamLen >= 0 && streamDataStart + streamLen <= fileLen) {
                return streamDataStart + streamLen
            }
        }
        // Fallback: scan forward in 8 KB chunks for "endstream"
        val marker = "endstream".toByteArray(Charsets.ISO_8859_1)
        val buf = ByteArray(8192)
        var searchPos = streamDataStart
        val overlap = marker.size - 1
        while (searchPos < fileLen) {
            raf.seek(searchPos)
            val n = raf.read(buf)
            if (n <= 0) break
            val idx = indexOfBytes(buf, n, marker)
            if (idx >= 0) {
                return searchPos + idx + marker.size
            }
            if (n <= overlap) break
            searchPos += (n - overlap)
        }
        return fileLen
    }

    /**
     * Resolves all pages in true document order (`Page 1..N`).
     */
    fun resolvePages(): List<PdfPageRef> {
        val catalogId = rootObjId ?: findCatalogObjectId()
            ?: throw InvalidPdfException("Could not locate PDF /Root catalog object.")

        val catalogDict = readObjectHeaderText(catalogId)
        if (catalogDict.contains("/Encrypt") && decryptor == null) {
            throw EncryptedPdfException()
        }

        val pagesRef = PAGES_REF_REGEX.find(catalogDict)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw InvalidPdfException("PDF catalog (obj $catalogId) is missing /Pages reference.")

        val pages = ArrayList<PdfPageRef>()
        collectPagesRecursive(
            objId = pagesRef,
            inheritedMediaBoxHeight = 792f,
            inheritedFonts = emptyMap(),
            out = pages,
            visited = HashSet()
        )
        return pages
    }

    private fun findCatalogObjectId(): Int? {
        for (objId in objectOffsets.keys.sorted()) {
            val text = readObjectHeaderText(objId)
            if (text.contains("/Type /Catalog") || text.contains("/Type/Catalog")) {
                return objId
            }
        }
        return null
    }

    private fun collectPagesRecursive(
        objId: Int,
        inheritedMediaBoxHeight: Float,
        inheritedFonts: Map<String, Int>,
        out: MutableList<PdfPageRef>,
        visited: MutableSet<Int>
    ) {
        if (!visited.add(objId)) return

        val dictText = readObjectHeaderText(objId)
        val mediaBoxHeight = parseMediaBoxHeight(dictText) ?: inheritedMediaBoxHeight
        val localFonts = parseFontMap(dictText)
        val mergedFonts = if (localFonts.isEmpty()) inheritedFonts else inheritedFonts + localFonts

        val kidsMatch = KIDS_ARRAY_REGEX.find(dictText)
        if (kidsMatch != null && (dictText.contains("/Type /Pages") || dictText.contains("/Type/Pages") || !dictText.contains("/Contents"))) {
            val kidsBody = kidsMatch.groupValues[1]
            for (ref in REF_REGEX.findAll(kidsBody)) {
                val kidId = ref.groupValues[1].toIntOrNull() ?: continue
                collectPagesRecursive(kidId, mediaBoxHeight, mergedFonts, out, visited)
            }
            return
        }

        if (out.size >= config.maxPages) {
            throw PdfLimitExceededException(
                limitType = PdfLimitType.PAGE_COUNT,
                actualValue = (out.size + 1).toLong(),
                maxValue = config.maxPages.toLong(),
                message = "PDF exceeds maxPages limit (${config.maxPages})."
            )
        }

        val contentIds = parseContentIds(dictText)
        out.add(
            PdfPageRef(
                pageIndex = out.size,
                mediaBoxHeight = mediaBoxHeight,
                contentObjIds = contentIds,
                fontObjIdsByName = mergedFonts
            )
        )
    }

    private fun parseMediaBoxHeight(dictText: String): Float? {
        val m = MEDIABOX_REGEX.find(dictText) ?: return null
        val y1 = m.groupValues[2].toFloatOrNull() ?: return null
        val y2 = m.groupValues[4].toFloatOrNull() ?: return null
        val height = kotlin.math.abs(y2 - y1)
        return if (height > 0f) height else null
    }

    private fun parseFontMap(dictText: String): Map<String, Int> {
        var resourceText = dictText
        val resRef = RESOURCES_REF_REGEX.find(dictText)?.groupValues?.get(1)?.toIntOrNull()
        if (resRef != null) {
            resourceText = readObjectHeaderText(resRef)
        }

        var fontText = resourceText
        val fontDictRef = FONT_REF_REGEX.find(resourceText)?.groupValues?.get(1)?.toIntOrNull()
        if (fontDictRef != null) {
            fontText = readObjectHeaderText(fontDictRef)
        } else {
            val fontInline = FONT_INLINE_REGEX.find(resourceText)?.groupValues?.get(1)
            if (fontInline != null) {
                fontText = fontInline
            } else if (!resourceText.contains("/Font")) {
                return emptyMap()
            }
        }

        val result = HashMap<String, Int>()
        for (m in FONT_ENTRY_REGEX.findAll(fontText)) {
            val name = "/${m.groupValues[1]}"
            val objId = m.groupValues[2].toIntOrNull() ?: continue
            result[name] = objId
        }
        return result
    }

    private fun parseContentIds(dictText: String): List<Int> {
        val arrayMatch = CONTENTS_ARRAY_REGEX.find(dictText)
        if (arrayMatch != null) {
            return REF_REGEX.findAll(arrayMatch.groupValues[1])
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .toList()
        }
        val singleMatch = CONTENTS_SINGLE_REGEX.find(dictText)
        if (singleMatch != null) {
            val id = singleMatch.groupValues[1].toIntOrNull()
            if (id != null) return listOf(id)
        }
        return emptyList()
    }

    /**
     * Reads the /ToUnicode CMap for a font object, if present.
     */
    fun readFontToUnicode(fontObjId: Int): ToUnicodeCMap {
        val fontDict = readObjectHeaderText(fontObjId)
        val toUnicodeId = TOUNICODE_REF_REGEX.find(fontDict)?.groupValues?.get(1)?.toIntOrNull()
            ?: return ToUnicodeCMap.EMPTY
        val bytes = readDecompressedStream(toUnicodeId) ?: return ToUnicodeCMap.EMPTY
        return ToUnicodeCMap.parse(bytes)
    }

    /**
     * Reads only the dictionary/header portion of an object (up to `stream` or `endobj`),
     * falling back to PDF 1.5+ `/Type /ObjStm` object streams if not at top level.
     */
    private fun readObjectHeaderText(objId: Int): String {
        val offset = objectOffsets[objId]
        if (offset == null) {
            if (!objStmsLoaded && objStmIds.isNotEmpty()) {
                loadObjectStreams()
            }
            return embeddedObjects[objId] ?: ""
        }
        val maxRead = minOf(32768L, raf.length() - offset).toInt()
        if (maxRead <= 0) return ""
        val buf = ByteArray(maxRead)
        raf.seek(offset)
        raf.readFully(buf)
        val text = String(buf, Charsets.ISO_8859_1)
        val streamIdx = text.indexOf("stream")
        val endObjIdx = text.indexOf("endobj")
        val cut = when {
            streamIdx >= 0 && endObjIdx >= 0 -> minOf(streamIdx, endObjIdx)
            streamIdx >= 0 -> streamIdx
            endObjIdx >= 0 -> endObjIdx
            else -> text.length
        }
        return text.substring(0, cut)
    }

    private fun loadObjectStreams() {
        objStmsLoaded = true
        for (stmId in objStmIds) {
            val headerText = readTopLevelHeaderOnly(stmId)
            val n = OBJSTM_N_REGEX.find(headerText)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val first = OBJSTM_FIRST_REGEX.find(headerText)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val decompressed = readDecompressedStream(stmId) ?: continue
            if (first > decompressed.size) continue

            val indexPart = String(decompressed, 0, first, Charsets.ISO_8859_1).trim()
            val tokens = indexPart.split(Regex("""\s+"""))
            val entries = ArrayList<Pair<Int, Int>>(n)
            var idx = 0
            while (idx + 1 < tokens.size && entries.size < n) {
                val id = tokens[idx].toIntOrNull()
                val off = tokens[idx + 1].toIntOrNull()
                if (id != null && off != null) {
                    entries.add(id to off)
                }
                idx += 2
            }

            for (i in entries.indices) {
                val (id, relStart) = entries[i]
                val absStart = first + relStart
                val absEnd = if (i + 1 < entries.size) {
                    minOf(first + entries[i + 1].second, decompressed.size)
                } else {
                    decompressed.size
                }
                if (absStart in 0..absEnd && absEnd <= decompressed.size) {
                    embeddedObjects[id] = String(decompressed, absStart, absEnd - absStart, Charsets.ISO_8859_1)
                }
            }
        }
    }

    private fun readTopLevelHeaderOnly(objId: Int): String {
        val offset = objectOffsets[objId] ?: return ""
        val maxRead = minOf(4096L, raf.length() - offset).toInt()
        if (maxRead <= 0) return ""
        val buf = ByteArray(maxRead)
        raf.seek(offset)
        raf.readFully(buf)
        val text = String(buf, Charsets.ISO_8859_1)
        val streamIdx = text.indexOf("stream")
        return if (streamIdx >= 0) text.substring(0, streamIdx) else text
    }

    /**
     * Reads and decompresses a single PDF stream object.
     * Immediately returns `null` for `/Subtype /Image` streams without allocating image bytes.
     */
    fun readDecompressedStream(objId: Int): ByteArray? {
        val offset = objectOffsets[objId] ?: return null
        val fileLen = raf.length()
        val headerProbeLen = minOf(16384L, fileLen - offset).toInt()
        if (headerProbeLen <= 0) return null

        val headerBuf = ByteArray(headerProbeLen)
        raf.seek(offset)
        raf.readFully(headerBuf)
        val headerStr = String(headerBuf, Charsets.ISO_8859_1)

        val streamMarker = findStreamDataOffset(headerStr) ?: return null
        val dictPart = headerStr.substring(0, streamMarker.keywordIndex)

        // Strict Image Exclusion: skip /Subtype /Image or /Subtype/Image without allocating stream bytes.
        if (IMAGE_SUBTYPE_REGEX.containsMatchIn(dictPart)) {
            return null
        }

        val streamStart = offset + streamMarker.dataOffset
        val declaredLen = resolveStreamLength(dictPart)
        val rawBytes = readRawStreamBytes(streamStart, declaredLen, fileLen)
        val activeDecryptor = decryptor
        val streamBytes = if (activeDecryptor != null && objId != encryptObjId) {
            activeDecryptor.decryptStream(objId, objectGenerations[objId] ?: 0, rawBytes)
        } else {
            rawBytes
        }

        return if (FLATE_FILTER_REGEX.containsMatchIn(dictPart)) {
            inflateBounded(streamBytes, config.maxDecompressedStreamBytes)
        } else {
            if (streamBytes.size > config.maxDecompressedStreamBytes) {
                throw PdfLimitExceededException(
                    limitType = PdfLimitType.STREAM_SIZE,
                    actualValue = streamBytes.size.toLong(),
                    maxValue = config.maxDecompressedStreamBytes.toLong(),
                    message = "Uncompressed stream obj $objId exceeds maxDecompressedStreamBytes (${config.maxDecompressedStreamBytes})."
                )
            }
            streamBytes
        }
    }

    private fun resolveStreamLength(dictPart: String): Int? {
        val direct = DIRECT_LENGTH_REGEX.find(dictPart)?.groupValues?.get(1)?.toIntOrNull()
        if (direct != null) return direct

        val refId = INDIRECT_LENGTH_REGEX.find(dictPart)?.groupValues?.get(1)?.toIntOrNull()
        if (refId != null) {
            val lenObjText = readObjectHeaderText(refId)
            val m = Regex("""obj\s+(\d+)""").find(lenObjText)
            return m?.groupValues?.get(1)?.toIntOrNull()
        }
        return null
    }

    private fun readRawStreamBytes(streamStart: Long, declaredLen: Int?, fileLen: Long): ByteArray {
        if (declaredLen != null && declaredLen >= 0 && streamStart + declaredLen <= fileLen) {
            val maxRaw = config.maxDecompressedStreamBytes.toLong() * 2L
            if (declaredLen > maxRaw) {
                throw PdfLimitExceededException(
                    limitType = PdfLimitType.STREAM_SIZE,
                    actualValue = declaredLen.toLong(),
                    maxValue = maxRaw,
                    message = "Raw stream size ($declaredLen bytes) exceeds safety limit."
                )
            }
            val buf = ByteArray(declaredLen)
            raf.seek(streamStart)
            raf.readFully(buf)
            return buf
        }

        // Fallback scan for "endstream"
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        val marker = "endstream".toByteArray(Charsets.ISO_8859_1)
        var pos = streamStart
        while (pos < fileLen) {
            raf.seek(pos)
            val n = raf.read(chunk)
            if (n <= 0) break
            val idx = indexOfBytes(chunk, n, marker)
            if (idx >= 0) {
                out.write(chunk, 0, idx)
                break
            }
            out.write(chunk, 0, n)
            if (out.size() > config.maxDecompressedStreamBytes * 2) {
                throw PdfLimitExceededException(
                    limitType = PdfLimitType.STREAM_SIZE,
                    actualValue = out.size().toLong(),
                    maxValue = (config.maxDecompressedStreamBytes * 2).toLong(),
                    message = "Stream exceeded safety limit while scanning for endstream."
                )
            }
            pos += n
        }
        return out.toByteArray()
    }

    private fun inflateBounded(compressed: ByteArray, maxOut: Int): ByteArray {
        return try {
            runInflater(compressed, nowrap = false, maxOut = maxOut)
        } catch (_: DataFormatException) {
            runInflater(compressed, nowrap = true, maxOut = maxOut)
        }
    }

    private fun runInflater(compressed: ByteArray, nowrap: Boolean, maxOut: Int): ByteArray {
        val inflater = Inflater(nowrap)
        try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(minOf(compressed.size * 2, 65536))
            val buf = ByteArray(8192)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    if (out.size() + count > maxOut) {
                        throw PdfLimitExceededException(
                            limitType = PdfLimitType.STREAM_SIZE,
                            actualValue = (out.size() + count).toLong(),
                            maxValue = maxOut.toLong(),
                            message = "Decompressed FlateDecode stream exceeds maxDecompressedStreamBytes ($maxOut)."
                        )
                    }
                    out.write(buf, 0, count)
                }
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private data class StreamMarker(val keywordIndex: Int, val dataOffset: Int)

    private fun findStreamDataOffset(headerStr: String): StreamMarker? {
        val m = STREAM_KEYWORD_REGEX.find(headerStr) ?: return null
        val kwIdx = m.range.first
        var dataIdx = m.range.last + 1
        if (dataIdx < headerStr.length && headerStr[dataIdx] == '\r') {
            dataIdx++
            if (dataIdx < headerStr.length && headerStr[dataIdx] == '\n') dataIdx++
        } else if (dataIdx < headerStr.length && headerStr[dataIdx] == '\n') {
            dataIdx++
        }
        return StreamMarker(kwIdx, dataIdx)
    }

    fun debugSummary(): String {
        val catalogId = rootObjId ?: findCatalogObjectId()
        val catalog = catalogId?.let { readObjectHeaderText(it) } ?: "<none>"
        val pagesId = PAGES_REF_REGEX.find(catalog)?.groupValues?.get(1)?.toIntOrNull()
        val pagesDict = pagesId?.let { readObjectHeaderText(it) } ?: "<none>"
        val firstKidId = pagesDict.let { KIDS_ARRAY_REGEX.find(it)?.groupValues?.get(1) }
            ?.let { REF_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val firstKidDict = firstKidId?.let { readObjectHeaderText(it) } ?: "<none>"
        return "indexedObjects=${objectOffsets.size}, objStms=${objStmIds.size}, rootObjId=$rootObjId, catalogId=$catalogId\n" +
            "pagesId=$pagesId, pagesDict=${pagesDict.take(300).replace('\n', ' ')}\n" +
            "firstKidId=$firstKidId, firstKidDict=${firstKidDict.take(400).replace('\n', ' ')}"
    }

    override fun close() {
        try {
            raf.close()
        } finally {
            tempFile?.delete()
        }
    }

    companion object {
        private val OBJ_HEADER_REGEX = Regex("""^(\d+)\s+(\d+)\s+obj\b""")
        private val ROOT_REF_REGEX = Regex("""/Root\s+(\d+)\s+\d+\s+R""")
        private val ENCRYPT_REF_REGEX = Regex("""/Encrypt\s+(\d+)\s+\d+\s+R""")
        private val PAGES_REF_REGEX = Regex("""/Pages\s+(\d+)\s+\d+\s+R""")
        private val KIDS_ARRAY_REGEX = Regex("""/Kids\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL)
        private val REF_REGEX = Regex("""(\d+)\s+\d+\s+R""")
        private val MEDIABOX_REGEX = Regex("""/MediaBox\s*\[\s*([-0-9.]+)\s+([-0-9.]+)\s+([-0-9.]+)\s+([-0-9.]+)\s*]""")
        private val RESOURCES_REF_REGEX = Regex("""/Resources\s+(\d+)\s+\d+\s+R""")
        private val FONT_REF_REGEX = Regex("""/Font\s+(\d+)\s+\d+\s+R""")
        private val FONT_INLINE_REGEX = Regex("""/Font\s*<<(.*?)>>""", RegexOption.DOT_MATCHES_ALL)
        private val FONT_ENTRY_REGEX = Regex("""/([A-Za-z0-9_+.\-]+)\s+(\d+)\s+\d+\s+R""")
        private val TOUNICODE_REF_REGEX = Regex("""/ToUnicode\s+(\d+)\s+\d+\s+R""")
        private val CONTENTS_ARRAY_REGEX = Regex("""/Contents\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL)
        private val CONTENTS_SINGLE_REGEX = Regex("""/Contents\s+(\d+)\s+\d+\s+R""")
        private val DIRECT_LENGTH_REGEX = Regex("""/Length\s+(\d+)(?!\s+\d+\s+R)""")
        private val INDIRECT_LENGTH_REGEX = Regex("""/Length\s+(\d+)\s+\d+\s+R""")
        private val IMAGE_SUBTYPE_REGEX = Regex("""/Subtype\s*/Image\b""")
        private val OBJSTM_TYPE_REGEX = Regex("""/Type\s*/ObjStm\b""")
        private val OBJSTM_N_REGEX = Regex("""/N\s+(\d+)""")
        private val OBJSTM_FIRST_REGEX = Regex("""/First\s+(\d+)""")
        private val FLATE_FILTER_REGEX = Regex("""/FlateDecode\b""")
        private val STREAM_KEYWORD_REGEX = Regex("""(?<![A-Za-z])stream(?=\r\n|\n|\r)""")

        fun open(file: File, config: ParserConfig): PdfObjectReader {
            if (!file.exists()) {
                throw InvalidPdfException("PDF file does not exist: ${file.absolutePath}")
            }
            val size = file.length()
            if (size > config.maxFileSizeBytes) {
                throw PdfLimitExceededException(
                    limitType = PdfLimitType.FILE_SIZE,
                    actualValue = size,
                    maxValue = config.maxFileSizeBytes,
                    message = "PDF file size ($size bytes) exceeds maxFileSizeBytes (${config.maxFileSizeBytes})."
                )
            }
            return PdfObjectReader(RandomAccessFile(file, "r"), tempFile = null, config = config)
        }

        fun open(inputStream: InputStream, config: ParserConfig): PdfObjectReader {
            val tempFile = File.createTempFile("pdftablestream_", ".pdf")
            tempFile.deleteOnExit()
            try {
                var totalBytes = 0L
                val buf = ByteArray(8192)
                FileOutputStream(tempFile).use { fos ->
                    while (true) {
                        val n = inputStream.read(buf)
                        if (n <= 0) break
                        totalBytes += n
                        if (totalBytes > config.maxFileSizeBytes) {
                            throw PdfLimitExceededException(
                                limitType = PdfLimitType.FILE_SIZE,
                                actualValue = totalBytes,
                                maxValue = config.maxFileSizeBytes,
                                message = "PDF stream exceeds maxFileSizeBytes (${config.maxFileSizeBytes})."
                            )
                        }
                        fos.write(buf, 0, n)
                    }
                }
                return PdfObjectReader(RandomAccessFile(tempFile, "r"), tempFile = tempFile, config = config)
            } catch (t: Throwable) {
                tempFile.delete()
                throw t
            }
        }

        private fun indexOfBytes(haystack: ByteArray, len: Int, needle: ByteArray): Int {
            val limit = len - needle.size
            for (i in 0..limit) {
                var match = true
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) {
                        match = false
                        break
                    }
                }
                if (match) return i
            }
            return -1
        }
    }
}
