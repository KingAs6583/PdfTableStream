package com.fidluc.pdftablestream

/**
 * Flyweight, typed row accessor for a single extracted PDF table row.
 * Mirrors SheetStream's `RowRecord` ergonomics with 1-based column index and
 * case-insensitive header lookup.
 */
class TableRowRecord internal constructor(
    val rowNumber: Int,
    private val headers: List<String>,
    private val headerIndexMap: Map<String, Int>,
    val rawCells: List<String>
) {
    /**
     * Total number of columns in this row.
     */
    val columnCount: Int get() = rawCells.size

    /**
     * Gets cell text by case-insensitive column header name, or null if not found or blank.
     */
    fun getString(columnHeader: String): String? {
        val idx = resolveHeaderIndex(columnHeader) ?: return null
        return rawCells.getOrNull(idx)?.takeIf { it.isNotBlank() }
    }

    /**
     * Gets cell text by 1-based column index (1 = first column), or null if out of bounds or blank.
     */
    fun getString(columnIndex: Int): String? {
        if (columnIndex < 1 || columnIndex > rawCells.size) return null
        return rawCells[columnIndex - 1].takeIf { it.isNotBlank() }
    }

    /**
     * Parses a monetary or numeric amount by case-insensitive column header name.
     * Strips currency symbols (`₹`, `$`, `€`, `£`, `INR`, `USD`), commas, whitespace,
     * and `Cr`/`Dr` suffixes. Parenthesized values like `(250.00)` parse as negative.
     */
    fun getAmount(columnHeader: String): Double? = parseAmount(getString(columnHeader))

    /**
     * Parses a monetary or numeric amount by 1-based column index.
     */
    fun getAmount(columnIndex: Int): Double? = parseAmount(getString(columnIndex))

    /**
     * Alias for [getAmount] by column header.
     */
    fun getDouble(columnHeader: String): Double? = getAmount(columnHeader)

    /**
     * Alias for [getAmount] by 1-based column index.
     */
    fun getDouble(columnIndex: Int): Double? = getAmount(columnIndex)

    /**
     * Gets cell value parsed as Int by column header, or null if empty/non-numeric.
     */
    fun getInt(columnHeader: String): Int? = getAmount(columnHeader)?.toInt()

    /**
     * Gets cell value parsed as Int by 1-based column index, or null if empty/non-numeric.
     */
    fun getInt(columnIndex: Int): Int? = getAmount(columnIndex)?.toInt()

    /**
     * Gets cell value parsed as Long by column header, or null if empty/non-numeric.
     */
    fun getLong(columnHeader: String): Long? = getAmount(columnHeader)?.toLong()

    /**
     * Gets cell value parsed as Long by 1-based column index, or null if empty/non-numeric.
     */
    fun getLong(columnIndex: Int): Long? = getAmount(columnIndex)?.toLong()

    /**
     * Converts this row into a header-to-value map preserving column order.
     */
    fun toMap(): Map<String, String> {
        val map = LinkedHashMap<String, String>(headers.size)
        for (i in headers.indices) {
            val key = headers[i].ifBlank { "Column_${i + 1}" }
            map[key] = rawCells.getOrElse(i) { "" }
        }
        return map
    }

    private fun resolveHeaderIndex(columnHeader: String): Int? {
        val key = columnHeader.trim().lowercase()
        headerIndexMap[key]?.let { return it }
        // Fallback: partial/contains match if exact header differs slightly
        for ((h, idx) in headerIndexMap) {
            if (h.contains(key)) return idx
        }
        return null
    }

    companion object {
        private val SUFFIX_REGEX = Regex("""(?i)\b(Cr|Dr)\b\.?""")
        private val CURRENCY_CODE_REGEX = Regex("""(?i)\b(INR|USD|EUR|GBP|RS)\b\.?""")
        private val CURRENCY_SYMBOL_REGEX = Regex("""[₹$€£,\s]""")

        /**
         * Parses a formatted currency/accounting string into a [Double], or null if not numeric.
         */
        fun parseAmount(raw: String?): Double? {
            if (raw == null) return null
            var s = raw.trim()
            if (s.isEmpty()) return null

            var isNegative = false
            if (s.startsWith("(") && s.endsWith(")")) {
                isNegative = true
                s = s.substring(1, s.length - 1).trim()
            }

            s = s.replace(SUFFIX_REGEX, "")
                .replace(CURRENCY_CODE_REGEX, "")
                .replace(CURRENCY_SYMBOL_REGEX, "")
                .trim()

            if (s.isEmpty()) return null
            val value = s.toDoubleOrNull() ?: return null
            return if (isNegative && value > 0) -value else value
        }
    }
}
