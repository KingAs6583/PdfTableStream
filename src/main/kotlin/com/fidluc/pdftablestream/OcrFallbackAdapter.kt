package com.fidluc.pdftablestream

/**
 * Positioned text fragment extracted from either a PDF content stream or an OCR engine.
 * Coordinates use normalized top-down page space (origin at top-left, Y increases downward).
 */
data class TextChunk(
    val text: String,
    val x: Float,
    val topDownY: Float,
    val width: Float = 0f,
    val height: Float = 0f
)

/**
 * Optional zero-dependency fallback hook for scanned PDFs or unsupported custom font encodings.
 *
 * When pure-Kotlin PDF stream extraction yields 0 rows on a page, PdfTableStream invokes
 * [extractTextChunks] with the 0-based [pageIndex]. Implementations on Android can render the
 * page via `android.graphics.pdf.PdfRenderer`, run ML Kit Text Recognition, and return
 * [TextChunk] bounding boxes which are routed through the exact same [TableGridSolver].
 */
fun interface PdfOcrFallback {
    fun extractTextChunks(pageIndex: Int): List<TextChunk>
}
