package com.fidluc.pdftablestream

/**
 * Base exception for all PdfTableStream errors.
 */
open class PdfTableStreamException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Thrown when an input PDF is encrypted (/Encrypt entry in trailer or catalog) and
 * cannot be unlocked (missing password, wrong password, or unsupported revision).
 *
 * Supply `ParserConfig(password = "...")` for Standard Security Handler V1-V4 PDFs,
 * or on Android 15+ unlock via PdfRenderer / supply a PdfOcrFallback adapter.
 */
class EncryptedPdfException(
    message: String = "PDF is encrypted (/Encrypt detected). Provide ParserConfig(password = ...), unlock the PDF first, or supply a PdfOcrFallback adapter.",
    cause: Throwable? = null
) : PdfTableStreamException(message, cause)

/**
 * Thrown when an input stream is not a valid PDF or is missing critical structural elements.
 */
class InvalidPdfException(
    message: String,
    cause: Throwable? = null
) : PdfTableStreamException(message, cause)

/**
 * Thrown when a PDF exceeds configured safety limits (file size, page count, stream size, or row count).
 */
class PdfLimitExceededException(
    val limitType: PdfLimitType,
    val actualValue: Long,
    val maxValue: Long,
    message: String
) : PdfTableStreamException(message)

/**
 * Categories of safety limits enforced during PDF streaming.
 */
enum class PdfLimitType {
    FILE_SIZE,
    PAGE_COUNT,
    OBJECT_COUNT,
    STREAM_SIZE,
    ROW_COUNT
}

/**
 * Strategy for detecting tables on each PDF page.
 */
enum class TableDetectionMode {
    /** Try Lattice (vector ruling lines) first; fall back to Stream (header-anchored X/Y) if no bordered table is found. */
    AUTO,
    /** Only extract bordered tables formed by horizontal and vertical vector lines. */
    LATTICE,
    /** Only extract borderless or semi-bordered tables anchored by header keywords and X/Y alignment. */
    STREAM
}

/**
 * Configurable safety limits, tolerances, and anchor keywords for PDF table extraction.
 */
data class ParserConfig(
    /** Maximum allowed PDF file size in bytes (default 50 MB). */
    val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE,

    /** Maximum allowed pages per PDF (default 5,000). */
    val maxPages: Int = DEFAULT_MAX_PAGES,

    /** Maximum allowed decompressed size for a single PDF content stream (default 10 MB). */
    val maxDecompressedStreamBytes: Int = DEFAULT_MAX_STREAM_BYTES,

    /** Maximum allowed extracted rows per page (default 50,000). */
    val maxRowsPerPage: Int = DEFAULT_MAX_ROWS_PER_PAGE,

    /** Table detection strategy (default AUTO: Lattice first, then Stream). */
    val detectionMode: TableDetectionMode = TableDetectionMode.AUTO,

    /** Tolerance in PDF points for clustering horizontal/vertical vector lines (default 1.5pt). */
    val lineTolerancePt: Float = 1.5f,

    /** Tolerance in PDF points for clustering text chunks onto the same visual horizontal line (default 3.5pt). */
    val rowYSnapTolerancePt: Float = 3.5f,

    /** Minimum number of header keyword matches required to lock onto a table header row in Stream mode (default 3). */
    val minHeaderMatches: Int = 3,

    /** When true, continuation pages without a repeated header inherit the previous page's column layout. */
    val continueTablesAcrossPages: Boolean = true,

    /** Case-insensitive keywords used to identify table header rows in Stream mode. */
    val headerKeywords: Set<String> = DEFAULT_HEADER_KEYWORDS,

    /** Case-insensitive markers that terminate table row capture on a page. */
    val footerStopMarkers: Set<String> = DEFAULT_FOOTER_STOP_MARKERS,

    /** Optional password (user or owner) for decrypting V1-V4 encrypted PDFs (RC4-40, RC4-128, AES-128). */
    val password: String? = null
) {
    companion object {
        const val DEFAULT_MAX_FILE_SIZE: Long = 50L * 1024L * 1024L // 50 MB
        const val DEFAULT_MAX_PAGES: Int = 5_000
        const val DEFAULT_MAX_STREAM_BYTES: Int = 10 * 1024 * 1024 // 10 MB
        const val DEFAULT_MAX_ROWS_PER_PAGE: Int = 50_000

        val DEFAULT_HEADER_KEYWORDS: Set<String> = setOf(
            "date",
            "narration",
            "particulars",
            "description",
            "remarks",
            "debit",
            "withdrawal",
            "credit",
            "deposit",
            "balance",
            "amount"
        )

        val DEFAULT_FOOTER_STOP_MARKERS: Set<String> = setOf(
            "closing balance",
            "statement summary",
            "end of statement",
            "generated on",
            "disclaimer"
        )

        /** Unconstrained configuration for high-memory server environments. */
        val UNLIMITED = ParserConfig(
            maxFileSizeBytes = Long.MAX_VALUE,
            maxPages = Int.MAX_VALUE,
            maxDecompressedStreamBytes = Int.MAX_VALUE,
            maxRowsPerPage = Int.MAX_VALUE
        )
    }
}
