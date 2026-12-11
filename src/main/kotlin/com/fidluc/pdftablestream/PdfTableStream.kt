package com.fidluc.pdftablestream

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * Represents a single table extracted from a PDF page.
 */
class PdfTable internal constructor(
    /** 1-based PDF page number where this table was extracted. */
    val pageNumber: Int,
    /** Detected column header names. */
    val headers: List<String>,
    /** Extracted data rows for this page. */
    val rows: List<TableRowRecord>
) {
    /** Number of data rows in this table. */
    val rowCount: Int get() = rows.size

    /**
     * Streams each [TableRowRecord] in this page's table to [action].
     */
    inline fun forEachRow(action: (TableRowRecord) -> Unit) {
        for (row in rows) {
            action(row)
        }
    }
}

/**
 * Zero-dependency, O(1) memory, page-by-page streaming PDF table extractor.
 */
object PdfTableStream {

    /**
     * Streams tables page-by-page from an [InputStream] (e.g. Android `ContentResolver` stream).
     *
     * @param inputStream Source PDF stream (not closed by this method).
     * @param config Safety limits, tolerances, and anchor keywords.
     * @param ocrFallback Optional OCR adapter invoked when a page yields 0 rows via stream parsing.
     * @param onTable Callback invoked once per page that yields a non-empty table.
     */
    fun read(
        inputStream: InputStream,
        config: ParserConfig = ParserConfig(),
        ocrFallback: PdfOcrFallback? = null,
        onTable: (PdfTable) -> Unit
    ) {
        PdfObjectReader.open(inputStream, config).use { reader ->
            processPages(reader, config, ocrFallback, onTable)
        }
    }

    /**
     * Streams tables page-by-page directly from a [File] via `RandomAccessFile`
     * with zero temporary file overhead.
     */
    fun read(
        file: File,
        config: ParserConfig = ParserConfig(),
        ocrFallback: PdfOcrFallback? = null,
        onTable: (PdfTable) -> Unit
    ) {
        PdfObjectReader.open(file, config).use { reader ->
            processPages(reader, config, ocrFallback, onTable)
        }
    }

    private fun processPages(
        reader: PdfObjectReader,
        config: ParserConfig,
        ocrFallback: PdfOcrFallback?,
        onTable: (PdfTable) -> Unit
    ) {
        val pages = reader.resolvePages()
        val solver = TableGridSolver(config)
        val fontCache = HashMap<Int, ToUnicodeCMap>()
        var previousStreamLayout: StreamColumnLayout? = null

        for (page in pages) {
            val fontCMaps = HashMap<String, ToUnicodeCMap>()
            for ((fontName, fontObjId) in page.fontObjIdsByName) {
                val cmap = fontCache.getOrPut(fontObjId) { reader.readFontToUnicode(fontObjId) }
                fontCMaps[fontName] = cmap
            }

            val combinedContent = ByteArrayOutputStream()
            for (contentObjId in page.contentObjIds) {
                val bytes = reader.readDecompressedStream(contentObjId) ?: continue
                if (combinedContent.size() > 0) combinedContent.write('\n'.code)
                combinedContent.write(bytes)
            }

            val lexed = if (combinedContent.size() > 0) {
                ContentStreamLexer(page.mediaBoxHeight, fontCMaps).lex(combinedContent.toByteArray())
            } else {
                LexedPageContent(emptyList(), emptyList())
            }

            var solved = solver.solvePage(
                pageNumber = page.pageIndex + 1,
                textChunks = lexed.textChunks,
                vectorLines = lexed.vectorLines,
                previousLayout = previousStreamLayout
            )

            if ((solved == null || solved.table.rows.isEmpty()) && ocrFallback != null) {
                val ocrChunks = ocrFallback.extractTextChunks(page.pageIndex)
                if (ocrChunks.isNotEmpty()) {
                    solved = solver.solvePage(
                        pageNumber = page.pageIndex + 1,
                        textChunks = ocrChunks,
                        vectorLines = emptyList(),
                        previousLayout = previousStreamLayout
                    )
                }
            }

            if (solved != null && solved.table.rows.isNotEmpty()) {
                if (solved.streamLayout != null) {
                    previousStreamLayout = solved.streamLayout
                }
                onTable(solved.table)
            }
        }
    }
}

/**
 * Idiomatic streaming extension on [InputStream] to extract PDF tables page-by-page.
 */
fun InputStream.readPdfTables(
    config: ParserConfig = ParserConfig(),
    ocrFallback: PdfOcrFallback? = null,
    onTable: (PdfTable) -> Unit
) {
    PdfTableStream.read(this, config, ocrFallback, onTable)
}

/**
 * Idiomatic streaming extension on [File] to extract PDF tables page-by-page.
 */
fun File.readPdfTables(
    config: ParserConfig = ParserConfig(),
    ocrFallback: PdfOcrFallback? = null,
    onTable: (PdfTable) -> Unit
) {
    PdfTableStream.read(this, config, ocrFallback, onTable)
}
