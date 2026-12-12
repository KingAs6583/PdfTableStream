package com.fidluc.pdftablestream

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Deflater

/**
 * Local runnable demonstration (`./gradlew run`).
 * Switch between [runSampleDemo] and [runLocalPdfStatement] to test either
 * the built-in synthetic PDF or a real local PDF file.
 */
fun main(args: Array<String>) {
    if (args.isNotEmpty()) {
        val pdfPath = args[0]
        val password = args.getOrNull(1)
        runLocalPdfStatement(pdfPath, password)
        return
    }

    // Option A: Built-in synthetic multi-page bank statement demo
    runSampleDemo()

    // Option B: Real local PDF file (or pass <pdfPath> [password] as CLI arguments)
    // runLocalPdfStatement("path/to/statement.pdf", password = "optional-password")
}

fun runSampleDemo() {
    val pdfBytes = buildSampleBankStatementPdf()
    println("Generated sample compressed PDF (${pdfBytes.size} bytes). Streaming tables...")

    ByteArrayInputStream(pdfBytes).readPdfTables { table ->
        println("--- Page ${table.pageNumber} | Headers: ${table.headers} ---")
        table.forEachRow { row ->
            val date = row.getString("Date") ?: ""
            val desc = row.getString("Narration") ?: ""
            val debit = row.getAmount("Debit")
            val credit = row.getAmount("Credit")
            val balance = row.getAmount("Balance")
            println("Row ${row.rowNumber}: date=$date | desc=\"$desc\" | debit=$debit | credit=$credit | balance=$balance")
        }
    }
}

fun runLocalPdfStatement(pdfPath: String, password: String? = null) {
    val pdfFile = File(pdfPath.trim().trim('"'))
    if (!pdfFile.exists()) {
        println("File not found: ${pdfFile.absolutePath}")
        return
    }

    val config = ParserConfig(password = password)
    try {
        var totalRows = 0
        pdfFile.readPdfTables(config = config) { table ->
            println("=== Page ${table.pageNumber} | Headers: ${table.headers} ===")
            table.forEachRow { row ->
                totalRows++
                println("Row ${row.rowNumber}: ${row.toMap()}")
            }
        }
        println("Done. Total extracted rows: $totalRows")
        if (totalRows == 0) {
            println("\n--- Diagnostic Inspection (0 rows extracted) ---")
            debugInspectPdf(pdfFile, config)
        }
    } catch (e: EncryptedPdfException) {
        println("PDF is password-protected / encrypted: ${e.message}")
    } catch (e: Exception) {
        println("Failed to parse PDF: ${e.message}")
        e.printStackTrace()
    }
}

private fun debugInspectPdf(pdfFile: File, config: ParserConfig = ParserConfig()) {
    PdfObjectReader.open(pdfFile, config).use { reader ->
        println(reader.debugSummary())
        val pages = reader.resolvePages()
        println("Resolved pages: ${pages.size}")
        val first = pages.firstOrNull() ?: return
        println("Page 1 mediaBoxHeight=${first.mediaBoxHeight}, contentObjIds=${first.contentObjIds}, fonts=${first.fontObjIdsByName}")

        val fontCMaps = first.fontObjIdsByName.mapValues { (_, id) -> reader.readFontToUnicode(id) }
        val combined = ByteArrayOutputStream()
        for (cid in first.contentObjIds) {
            val bytes = reader.readDecompressedStream(cid) ?: continue
            if (combined.size() > 0) combined.write('\n'.code)
            combined.write(bytes)
        }
        println("Page 1 decompressed content bytes: ${combined.size()}")
        if (combined.size() > 0) {
            val lexed = ContentStreamLexer(first.mediaBoxHeight, fontCMaps).lex(combined.toByteArray())
            println("Page 1 textChunks=${lexed.textChunks.size}, vectorLines=${lexed.vectorLines.size}")
            val lines = lexed.textChunks
                .sortedWith(compareBy<TextChunk> { it.topDownY }.thenBy { it.x })
                .groupBy { (it.topDownY / 3.5f).toInt() }
                .values
                .take(20)
            lines.forEachIndexed { idx, chunks ->
                val text = chunks.sortedBy { it.x }.joinToString(" | ") { "[x=${it.x.toInt()}] ${it.text}" }
                println("Line $idx (y=${chunks.first().topDownY.toInt()}): $text")
            }
        }
    }
}

private fun buildSampleBankStatementPdf(): ByteArray {
    val page1Content = compressFlate(
        """
        BT
        /F1 14 Tf
        1 0 0 1 50 760 Tm (FIDLUC NATIONAL BANK - ACCOUNT STATEMENT) Tj
        /F1 10 Tf
        1 0 0 1 50 740 Tm (Account Holder: A. Sharma | Branch: Bengaluru Main) Tj
        1 0 0 1 50 690 Tm (Date) Tj
        1 0 0 1 130 690 Tm (Narration) Tj
        1 0 0 1 350 690 Tm (Debit) Tj
        1 0 0 1 430 690 Tm (Credit) Tj
        1 0 0 1 510 690 Tm (Balance) Tj
        1 0 0 1 50 665 Tm (01/12/2026) Tj
        1 0 0 1 130 665 Tm (UPI/412398/Groceries) Tj
        1 0 0 1 350 665 Tm (1,250.50 Dr) Tj
        1 0 0 1 510 665 Tm (48,749.50) Tj
        1 0 0 1 130 652 Tm (FreshMart Supermarket) Tj
        1 0 0 1 50 630 Tm (02/12/2026) Tj
        1 0 0 1 130 630 Tm (NEFT/Salary Credit) Tj
        1 0 0 1 430 630 Tm (75,000.00 Cr) Tj
        1 0 0 1 510 630 Tm (1,23,749.50) Tj
        1 0 0 1 50 100 Tm (Disclaimer: System generated statement.) Tj
        ET
        """.trimIndent().toByteArray(Charsets.ISO_8859_1)
    )

    val fakeImageBytes = ByteArray(128) { 0x7F }
    val out = ByteArrayOutputStream()
    fun writeStr(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))

    writeStr("%PDF-1.4\n")
    writeStr("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
    writeStr("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")
    writeStr("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /XObject << /Im1 5 0 R >> >> >>\nendobj\n")
    writeStr("4 0 obj\n<< /Filter /FlateDecode /Length ${page1Content.size} >>\nstream\n")
    out.write(page1Content)
    writeStr("\nendstream\nendobj\n")
    writeStr("5 0 obj\n<< /Type /XObject /Subtype /Image /Width 64 /Height 64 /Length ${fakeImageBytes.size} >>\nstream\n")
    out.write(fakeImageBytes)
    writeStr("\nendstream\nendobj\n")
    writeStr("trailer\n<< /Root 1 0 R >>\n%%EOF\n")
    return out.toByteArray()
}

private fun compressFlate(input: ByteArray): ByteArray {
    val deflater = Deflater()
    deflater.setInput(input)
    deflater.finish()
    val out = ByteArrayOutputStream()
    val buf = ByteArray(1024)
    while (!deflater.finished()) {
        val n = deflater.deflate(buf)
        out.write(buf, 0, n)
    }
    deflater.end()
    return out.toByteArray()
}
