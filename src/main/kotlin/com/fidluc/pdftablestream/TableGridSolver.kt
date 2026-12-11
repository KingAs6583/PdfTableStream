package com.fidluc.pdftablestream

import kotlin.math.abs

internal data class StreamColumnLayout(
    val headers: List<String>,
    val columnBounds: List<Pair<Float, Float>>,
    val anchorColumnIndices: Set<Int>
)

internal data class SolvedPageTable(
    val table: PdfTable,
    val streamLayout: StreamColumnLayout?
)

/**
 * Hybrid Lattice (bordered vector lines) + Stream (header-anchored X/Y columns)
 * table solver. Operates on normalized top-down [TextChunk]s and [VectorLine]s.
 */
internal class TableGridSolver(
    private val config: ParserConfig
) {
    fun solvePage(
        pageNumber: Int,
        textChunks: List<TextChunk>,
        vectorLines: List<VectorLine>,
        previousLayout: StreamColumnLayout?
    ): SolvedPageTable? {
        if (textChunks.isEmpty()) return null

        return when (config.detectionMode) {
            TableDetectionMode.LATTICE -> solveLattice(pageNumber, textChunks, vectorLines)
            TableDetectionMode.STREAM -> solveStream(pageNumber, textChunks, previousLayout)
            TableDetectionMode.AUTO -> {
                solveLattice(pageNumber, textChunks, vectorLines)
                    ?: solveStream(pageNumber, textChunks, previousLayout)
            }
        }
    }

    /**
     * Mode A: Lattice Solver (bordered tables formed by horizontal & vertical vector lines).
     */
    private fun solveLattice(
        pageNumber: Int,
        textChunks: List<TextChunk>,
        vectorLines: List<VectorLine>
    ): SolvedPageTable? {
        if (vectorLines.size < 4) return null

        val tol = config.lineTolerancePt
        val hLines = vectorLines.filter { abs(it.topDownY1 - it.topDownY2) <= tol && abs(it.x2 - it.x1) > 5f }
        val vLines = vectorLines.filter { abs(it.x1 - it.x2) <= tol && abs(it.topDownY2 - it.topDownY1) > 5f }

        if (hLines.isEmpty() || vLines.isEmpty()) return null

        val yCoords = clusterCoords(hLines.map { (it.topDownY1 + it.topDownY2) * 0.5f }, tol)
        val xCoords = clusterCoords(vLines.map { (it.x1 + it.x2) * 0.5f }, tol)

        if (yCoords.size < 3 || xCoords.size < 3) return null

        val numRows = yCoords.size - 1
        val numCols = xCoords.size - 1
        val grid = Array(numRows) { Array(numCols) { ArrayList<TextChunk>() } }

        val margin = 2.0f
        for (chunk in textChunks) {
            val cx = chunk.x + chunk.width * 0.5f
            val cy = chunk.topDownY
            val r = findInterval(yCoords, cy, margin)
            val c = findInterval(xCoords, cx, margin)
            if (r in 0 until numRows && c in 0 until numCols) {
                grid[r][c].add(chunk)
            }
        }

        val populatedRows = ArrayList<List<String>>()
        for (r in 0 until numRows) {
            val rowCells = (0 until numCols).map { c ->
                grid[r][c]
                    .sortedWith(compareBy<TextChunk> { it.topDownY }.thenBy { it.x })
                    .joinToString(" ") { it.text }
                    .trim()
            }
            if (rowCells.any { it.isNotEmpty() }) {
                populatedRows.add(rowCells)
            }
        }

        if (populatedRows.size < 2) return null

        // If a bordered table has a title/banner row above the real headers (e.g. "Savings Account Transactions"),
        // pick the row among the first 3 populated rows that matches the most header keywords (>= 2).
        var headerIdx = 0
        var bestMatches = 0
        val scanLimit = minOf(3, populatedRows.size - 1)
        for (i in 0 until scanLimit) {
            val matches = populatedRows[i].count { cell ->
                val lower = cell.lowercase()
                lower.isNotBlank() && config.headerKeywords.any { kw -> lower.contains(kw) }
            }
            if (matches > bestMatches) {
                bestMatches = matches
                headerIdx = i
            }
        }
        if (bestMatches < 2) {
            headerIdx = 0
        }

        val headers = populatedRows[headerIdx]
        val headerIndexMap = buildHeaderIndexMap(headers)
        val dataRows = populatedRows.drop(headerIdx + 1).mapIndexed { idx, cells ->
            enforceRowLimit(idx + 1)
            TableRowRecord(idx + 1, headers, headerIndexMap, cells)
        }

        return SolvedPageTable(
            table = PdfTable(pageNumber, headers, dataRows),
            streamLayout = null
        )
    }

    /**
     * Mode B: Stream Solver (borderless / semi-bordered bank statements anchored by header keywords).
     */
    private fun solveStream(
        pageNumber: Int,
        textChunks: List<TextChunk>,
        previousLayout: StreamColumnLayout?
    ): SolvedPageTable? {
        val visualLines = clusterVisualLines(textChunks)
        if (visualLines.isEmpty()) return null

        val headerLineIdx = findHeaderLineIndex(visualLines)

        val layout: StreamColumnLayout
        val startDataIdx: Int

        if (headerLineIdx >= 0) {
            val headerChunks = visualLines[headerLineIdx]
            val headers = headerChunks.map { it.text.trim() }
            val bounds = computeColumnBounds(headerChunks)
            val anchorCols = identifyAnchorColumns(headers)
            layout = StreamColumnLayout(headers, bounds, anchorCols)
            startDataIdx = headerLineIdx + 1
        } else if (config.continueTablesAcrossPages && previousLayout != null) {
            layout = previousLayout
            startDataIdx = 0
        } else {
            return null
        }

        val headers = layout.headers
        val bounds = layout.columnBounds
        val headerIndexMap = buildHeaderIndexMap(headers)
        val rawRows = ArrayList<MutableList<String>>()

        for (i in startDataIdx until visualLines.size) {
            val lineChunks = visualLines[i]
            val lineTextLower = lineChunks.joinToString(" ") { it.text }.lowercase()

            if (config.footerStopMarkers.any { marker -> lineTextLower.contains(marker) }) {
                break
            }

            val rowCells = MutableList(headers.size) { "" }
            for (chunk in lineChunks) {
                val colIdx = assignColumn(chunk.x, bounds)
                if (colIdx in rowCells.indices) {
                    rowCells[colIdx] = if (rowCells[colIdx].isEmpty()) {
                        chunk.text
                    } else {
                        "${rowCells[colIdx]} ${chunk.text}"
                    }
                }
            }

            if (rowCells.all { it.isBlank() }) continue

            if (shouldMergeWithPreviousRow(rowCells, rawRows, layout.anchorColumnIndices)) {
                val prev = rawRows.last()
                for (c in rowCells.indices) {
                    val text = rowCells[c].trim()
                    if (text.isNotEmpty()) {
                        prev[c] = if (prev[c].isEmpty()) text else "${prev[c]} $text"
                    }
                }
            } else {
                enforceRowLimit(rawRows.size + 1)
                rawRows.add(rowCells)
            }
        }

        if (rawRows.isEmpty()) return null

        val records = rawRows.mapIndexed { idx, cells ->
            TableRowRecord(idx + 1, headers, headerIndexMap, cells.toList())
        }

        return SolvedPageTable(
            table = PdfTable(pageNumber, headers, records),
            streamLayout = layout
        )
    }

    private fun clusterVisualLines(chunks: List<TextChunk>): List<List<TextChunk>> {
        val sorted = chunks.sortedWith(compareBy<TextChunk> { it.topDownY }.thenBy { it.x })
        val lines = ArrayList<MutableList<TextChunk>>()
        var currentY = Float.NaN

        for (chunk in sorted) {
            if (lines.isEmpty() || abs(chunk.topDownY - currentY) > config.rowYSnapTolerancePt) {
                val newLine = ArrayList<TextChunk>()
                newLine.add(chunk)
                lines.add(newLine)
                currentY = chunk.topDownY
            } else {
                lines.last().add(chunk)
            }
        }

        for (line in lines) {
            line.sortBy { it.x }
        }
        return lines
    }

    private fun findHeaderLineIndex(visualLines: List<List<TextChunk>>): Int {
        for (i in visualLines.indices) {
            val line = visualLines[i]
            if (line.size < config.minHeaderMatches) continue
            var matches = 0
            for (chunk in line) {
                val lower = chunk.text.lowercase()
                if (config.headerKeywords.any { kw -> lower.contains(kw) }) {
                    matches++
                }
            }
            if (matches >= config.minHeaderMatches) {
                return i
            }
        }
        return -1
    }

    private fun computeColumnBounds(headerChunks: List<TextChunk>): List<Pair<Float, Float>> {
        val bounds = ArrayList<Pair<Float, Float>>(headerChunks.size)
        for (i in headerChunks.indices) {
            val minX = if (i == 0) {
                Float.NEGATIVE_INFINITY
            } else {
                (headerChunks[i - 1].x + headerChunks[i].x) * 0.5f
            }
            val maxX = if (i == headerChunks.lastIndex) {
                Float.POSITIVE_INFINITY
            } else {
                (headerChunks[i].x + headerChunks[i + 1].x) * 0.5f
            }
            bounds.add(minX to maxX)
        }
        return bounds
    }

    private fun assignColumn(x: Float, bounds: List<Pair<Float, Float>>): Int {
        for (i in bounds.indices) {
            val (minX, maxX) = bounds[i]
            if (x >= minX && x < maxX) return i
        }
        return bounds.lastIndex
    }

    private fun identifyAnchorColumns(headers: List<String>): Set<Int> {
        val anchors = HashSet<Int>()
        for (i in headers.indices) {
            val h = headers[i].lowercase()
            if (h.contains("date") || h.contains("debit") || h.contains("credit") ||
                h.contains("withdrawal") || h.contains("deposit") || h.contains("balance") ||
                h.contains("amount")
            ) {
                anchors.add(i)
            }
        }
        if (anchors.isEmpty() && headers.isNotEmpty()) {
            anchors.add(0)
        }
        return anchors
    }

    private fun shouldMergeWithPreviousRow(
        currentCells: List<String>,
        previousRows: List<MutableList<String>>,
        anchorCols: Set<Int>
    ): Boolean {
        if (previousRows.isEmpty()) return false
        val hasAnchorValue = anchorCols.any { idx ->
            idx < currentCells.size && currentCells[idx].isNotBlank()
        }
        if (hasAnchorValue) return false

        // At least one non-anchor column (e.g., narration/particulars) has wrapped text
        return currentCells.indices.any { idx ->
            idx !in anchorCols && currentCells[idx].isNotBlank()
        }
    }

    private fun clusterCoords(values: List<Float>, tolerance: Float): List<Float> {
        if (values.isEmpty()) return emptyList()
        val sorted = values.sorted()
        val clusters = ArrayList<Float>()
        var sum = sorted[0]
        var count = 1
        var anchor = sorted[0]

        for (i in 1 until sorted.size) {
            if (abs(sorted[i] - anchor) <= tolerance) {
                sum += sorted[i]
                count++
            } else {
                clusters.add(sum / count)
                anchor = sorted[i]
                sum = sorted[i]
                count = 1
            }
        }
        clusters.add(sum / count)
        return clusters
    }

    private fun findInterval(sortedCoords: List<Float>, value: Float, margin: Float): Int {
        for (i in 0 until sortedCoords.size - 1) {
            if (value >= sortedCoords[i] - margin && value <= sortedCoords[i + 1] + margin) {
                return i
            }
        }
        return -1
    }

    private fun buildHeaderIndexMap(headers: List<String>): Map<String, Int> {
        val map = HashMap<String, Int>(headers.size)
        for (i in headers.indices) {
            val key = headers[i].trim().lowercase()
            if (key.isNotEmpty() && !map.containsKey(key)) {
                map[key] = i
            }
        }
        return map
    }

    private fun enforceRowLimit(rowCount: Int) {
        if (rowCount > config.maxRowsPerPage) {
            throw PdfLimitExceededException(
                limitType = PdfLimitType.ROW_COUNT,
                actualValue = rowCount.toLong(),
                maxValue = config.maxRowsPerPage.toLong(),
                message = "Extracted row count ($rowCount) exceeds maxRowsPerPage (${config.maxRowsPerPage})."
            )
        }
    }
}
