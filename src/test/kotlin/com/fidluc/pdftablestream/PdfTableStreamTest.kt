package com.fidluc.pdftablestream

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.Deflater
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PdfTableStreamTest {

    @Test
    fun `extracts multi-page compressed bank statement with wrapped narrations and image exclusion`() {
        val page1 = compressFlate(
            """
            BT
            /F1 14 Tf
            1 0 0 1 50 760 Tm (ACME BANK LTD - MUMBAI) Tj
            /F1 10 Tf
            1 0 0 1 50 740 Tm (Customer ID: 99887766) Tj
            1 0 0 1 50 690 Tm (Date) Tj
            1 0 0 1 130 690 Tm (Narration) Tj
            1 0 0 1 350 690 Tm (Debit) Tj
            1 0 0 1 430 690 Tm (Credit) Tj
            1 0 0 1 510 690 Tm (Balance) Tj
            1 0 0 1 50 665 Tm (01/12/2026) Tj
            1 0 0 1 130 665 Tm (UPI/9981234/Merchant) Tj
            1 0 0 1 350 665 Tm (1,25,000.50 Dr) Tj
            1 0 0 1 510 665 Tm (2,50,000.00) Tj
            1 0 0 1 130 652 Tm (Payment for Cloud Hosting) Tj
            1 0 0 1 130 639 Tm (Ref: INV-2026-881) Tj
            1 0 0 1 50 615 Tm (02/12/2026) Tj
            1 0 0 1 130 615 Tm (NEFT Salary Deposit) Tj
            1 0 0 1 430 615 Tm (Rs. 85,500.00 Cr) Tj
            1 0 0 1 510 615 Tm (3,35,500.00) Tj
            1 0 0 1 50 120 Tm (Disclaimer: Computer generated statement.) Tj
            1 0 0 1 50 105 Tm (Should not be captured) Tj
            ET
            """.trimIndent().toByteArray(Charsets.ISO_8859_1)
        )

        // Page 2 continues table rows directly without repeating the header
        val page2 = compressFlate(
            """
            BT
            /F1 10 Tf
            1 0 0 1 50 720 Tm (03/12/2026) Tj
            1 0 0 1 130 720 Tm (ATM Cash Withdrawal) Tj
            1 0 0 1 350 720 Tm (10,000.00) Tj
            1 0 0 1 510 720 Tm (3,25,500.00) Tj
            1 0 0 1 50 80 Tm (End of Statement) Tj
            ET
            """.trimIndent().toByteArray(Charsets.ISO_8859_1)
        )

        // Decoy image stream with invalid zlib bytes — must be skipped without error
        val corruptImageBytes = ByteArray(256) { (it * 31).toByte() }

        val pdf = buildMultiPagePdf(
            pages = listOf(page1, page2),
            decoyImageStream = corruptImageBytes
        )

        val tables = mutableListOf<PdfTable>()
        ByteArrayInputStream(pdf).readPdfTables { tables.add(it) }

        assertEquals(2, tables.size)

        // Page 1 assertions
        val t1 = tables[0]
        assertEquals(1, t1.pageNumber)
        assertEquals(listOf("Date", "Narration", "Debit", "Credit", "Balance"), t1.headers)
        assertEquals(2, t1.rowCount)

        val r1 = t1.rows[0]
        assertEquals("01/12/2026", r1.getString("date"))
        assertEquals("01/12/2026", r1.getString(1))
        assertEquals(
            "UPI/9981234/Merchant Payment for Cloud Hosting Ref: INV-2026-881",
            r1.getString("Narration")
        )
        assertEquals(125000.50, r1.getAmount("Debit"))
        assertNull(r1.getAmount("Credit"))
        assertEquals(250000.00, r1.getAmount("Balance"))

        val r2 = t1.rows[1]
        assertEquals("02/12/2026", r2.getString("Date"))
        assertEquals(85500.00, r2.getAmount("Credit"))
        assertEquals(335500.00, r2.getAmount(5))
        assertEquals(85500.00, TableRowRecord.parseAmount("₹85,500.00 Cr"))

        // Page 2 continuation assertions
        val t2 = tables[1]
        assertEquals(2, t2.pageNumber)
        assertEquals(1, t2.rowCount)
        assertEquals("03/12/2026", t2.rows[0].getString("Date"))
        assertEquals("ATM Cash Withdrawal", t2.rows[0].getString("Narration"))
        assertEquals(10000.00, t2.rows[0].getAmount("Debit"))
    }

    @Test
    fun `decodes ToUnicode CMap hex glyph strings in Tj and TJ operators`() {
        // Map glyph IDs:
        // 0001..0004 -> 'D', 'a', 't', 'e' (via beginbfrange)
        // 0010 -> 'A', 0011 -> 'm', 0012 -> 'o', 0013 -> 'u', 0014 -> 'n', 0015 -> 't'
        // 0020 -> 'B', 0021 -> 'a', 0022 -> 'l'
        // 0030..0039 -> '0'..'9'
        // 003A -> '.', 003B -> '/'
        val cmapStream = compressFlate(
            """
            /CIDInit /ProcSet findresource begin
            12 dict begin
            begincmap
            1 begincodespacerange
            <0000> <FFFF>
            endcodespacerange
            4 beginbfchar
            <0010> <0041>
            <0011> <006D>
            <0012> <006F>
            <0013> <0075>
            endbfchar
            4 beginbfchar
            <0014> <006E>
            <0015> <0074>
            <0020> <0042>
            <0021> <0061>
            endbfchar
            4 beginbfchar
            <0022> <006C>
            <0023> <0063>
            <003A> <002E>
            <003B> <002F>
            endbfchar
            2 beginbfrange
            <0001> <0004> [<0044> <0061> <0074> <0065>]
            <0030> <0039> <0030>
            endbfrange
            endcmap
            """.trimIndent().toByteArray(Charsets.ISO_8859_1)
        )

        val contentStream = compressFlate(
            """
            BT
            /F1 10 Tf
            1 0 0 1 50 700 Tm <0001000200030004> Tj
            1 0 0 1 200 700 Tm [<00100011> -10 <0012001300140015>] TJ
            1 0 0 1 350 700 Tm <0020002100220021001400230004> Tj
            1 0 0 1 50 680 Tm <00300035003B00310032> Tj
            1 0 0 1 200 680 Tm <003500300030003A00320035> Tj
            1 0 0 1 350 680 Tm <0031003500300030003A00300030> Tj
            ET
            """.trimIndent().toByteArray(Charsets.ISO_8859_1)
        )

        val out = ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        w("%PDF-1.4\n")
        w("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
        w("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")
        w("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>\nendobj\n")
        w("4 0 obj\n<< /Filter /FlateDecode /Length ${contentStream.size} >>\nstream\n")
        out.write(contentStream)
        w("\nendstream\nendobj\n")
        w("5 0 obj\n<< /Type /Font /Subtype /Type0 /ToUnicode 6 0 R >>\nendobj\n")
        w("6 0 obj\n<< /Filter /FlateDecode /Length ${cmapStream.size} >>\nstream\n")
        out.write(cmapStream)
        w("\nendstream\nendobj\n")
        w("trailer\n<< /Root 1 0 R >>\n%%EOF\n")

        val tables = mutableListOf<PdfTable>()
        ByteArrayInputStream(out.toByteArray()).readPdfTables { tables.add(it) }

        assertEquals(1, tables.size)
        assertEquals(listOf("Date", "Amount", "Balance"), tables[0].headers)
        assertEquals("05/12", tables[0].rows[0].getString("Date"))
        assertEquals(500.25, tables[0].rows[0].getAmount("Amount"))
        assertEquals(1500.00, tables[0].rows[0].getAmount(3))
    }

    @Test
    fun `extracts bordered table in Lattice mode using vector ruling lines`() {
        // Draw a 3-column, 3-row grid using PDF `re` and `m`/`l` operators
        val content = compressFlate(
            """
            50 650 450 60 re S
            50 690 m 500 690 l S
            50 670 m 500 670 l S
            200 650 m 200 710 l S
            350 650 m 350 710 l S
            BT
            /F1 10 Tf
            1 0 0 1 60 696 Tm (Date) Tj
            1 0 0 1 210 696 Tm (Category) Tj
            1 0 0 1 360 696 Tm (Amount) Tj
            1 0 0 1 60 676 Tm (2026-12-01) Tj
            1 0 0 1 210 676 Tm (Travel) Tj
            1 0 0 1 360 676 Tm (INR 1,450.00) Tj
            1 0 0 1 60 656 Tm (2026-12-02) Tj
            1 0 0 1 210 656 Tm (Refund) Tj
            1 0 0 1 360 656 Tm ((250.00)) Tj
            ET
            """.trimIndent().toByteArray(Charsets.ISO_8859_1)
        )

        val pdf = buildMultiPagePdf(pages = listOf(content))
        val tables = mutableListOf<PdfTable>()
        ByteArrayInputStream(pdf).readPdfTables(
            config = ParserConfig(detectionMode = TableDetectionMode.LATTICE)
        ) { tables.add(it) }

        assertEquals(1, tables.size)
        val table = tables[0]
        assertEquals(listOf("Date", "Category", "Amount"), table.headers)
        assertEquals(2, table.rowCount)
        assertEquals("Travel", table.rows[0].getString("Category"))
        assertEquals(1450.0, table.rows[0].getAmount("Amount"))
        assertEquals(-250.0, table.rows[1].getAmount("Amount"))
        assertEquals(
            mapOf("Date" to "2026-12-01", "Category" to "Travel", "Amount" to "INR 1,450.00"),
            table.rows[0].toMap()
        )
    }

    @Test
    fun `detects encrypted PDF and throws EncryptedPdfException`() {
        val encryptedPdf = """
            %PDF-1.4
            1 0 obj
            << /Type /Catalog /Pages 2 0 R >>
            endobj
            trailer
            << /Root 1 0 R /Encrypt 3 0 R >>
            %%EOF
        """.trimIndent().toByteArray(Charsets.ISO_8859_1)

        assertFailsWith<EncryptedPdfException> {
            ByteArrayInputStream(encryptedPdf).readPdfTables { }
        }
    }

    @Test
    fun `invokes PdfOcrFallback when page yields zero stream rows and reads directly from File`() {
        // Scanned PDF: page has only an image stream and no text operators
        val scannedPageContent = compressFlate("q 612 0 0 792 0 0 cm /Im1 Do Q".toByteArray(Charsets.ISO_8859_1))
        val pdf = buildMultiPagePdf(pages = listOf(scannedPageContent), decoyImageStream = ByteArray(64) { 1 })

        val tempFile = File.createTempFile("pdftablestream_test_", ".pdf")
        try {
            tempFile.writeBytes(pdf)
            val tables = mutableListOf<PdfTable>()
            tempFile.readPdfTables(
                ocrFallback = PdfOcrFallback { pageIndex ->
                    assertEquals(0, pageIndex)
                    listOf(
                        TextChunk("Date", 50f, 100f),
                        TextChunk("Particulars", 150f, 100f),
                        TextChunk("Amount", 350f, 100f),
                        TextChunk("10/12/2026", 50f, 125f),
                        TextChunk("Scanned Invoice", 150f, 125f),
                        TextChunk("$420.75", 350f, 125f)
                    )
                }
            ) { tables.add(it) }

            assertEquals(1, tables.size)
            val row = tables[0].rows.single()
            assertEquals("10/12/2026", row.getString("Date"))
            assertEquals("Scanned Invoice", row.getString("Particulars"))
            assertEquals(420.75, row.getAmount("Amount"))
            assertNotNull(row.rawCells)
            assertTrue(row.rawCells.size == 3)
        } finally {
            tempFile.delete()
        }
    }

    private fun buildMultiPagePdf(
        pages: List<ByteArray>,
        decoyImageStream: ByteArray? = null
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))

        w("%PDF-1.4\n")
        w("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        // Page object IDs start at 3, content IDs follow
        val pageObjIds = pages.indices.map { 3 + it * 2 }
        val kidsStr = pageObjIds.joinToString(" ") { "$it 0 R" }
        w("2 0 obj\n<< /Type /Pages /Kids [$kidsStr] /Count ${pages.size} >>\nendobj\n")

        val imageObjId = 3 + pages.size * 2
        val xObjEntry = if (decoyImageStream != null) "/XObject << /Im1 $imageObjId 0 R >>" else ""

        pages.forEachIndexed { idx, contentBytes ->
            val pageId = 3 + idx * 2
            val contentId = pageId + 1
            w("$pageId 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents $contentId 0 R /Resources << $xObjEntry >> >>\nendobj\n")
            w("$contentId 0 obj\n<< /Filter /FlateDecode /Length ${contentBytes.size} >>\nstream\n")
            out.write(contentBytes)
            w("\nendstream\nendobj\n")
        }

        if (decoyImageStream != null) {
            w("$imageObjId 0 obj\n<< /Type /XObject /Subtype/Image /Width 100 /Height 100 /Length ${decoyImageStream.size} >>\nstream\n")
            out.write(decoyImageStream)
            w("\nendstream\nendobj\n")
        }

        w("trailer\n<< /Root 1 0 R >>\n%%EOF\n")
        return out.toByteArray()
    }

    @Test
    fun `decrypts V2 R3 RC4-128 password-protected PDF and rejects missing or wrong password`() {
        val content = compressFlate(
            """
            BT
            /F1 10 Tf
            1 0 0 1 50 700 Tm (Date) Tj
            1 0 0 1 180 700 Tm (Narration) Tj
            1 0 0 1 380 700 Tm (Amount) Tj
            1 0 0 1 50 680 Tm (12/12/2026) Tj
            1 0 0 1 180 680 Tm (UPI PAYMENT) Tj
            1 0 0 1 380 680 Tm (INR 750.00) Tj
            ET
            """.trimIndent().toByteArray(Charsets.ISO_8859_1)
        )

        val pdf = buildEncryptedPdf(
            contentStream = content,
            userPassword = "secret-user-123",
            ownerPassword = "secret-owner-456",
            useAes = false
        )

        // Missing password -> throws EncryptedPdfException
        assertFailsWith<EncryptedPdfException> {
            ByteArrayInputStream(pdf).readPdfTables { }
        }

        // Wrong password -> throws EncryptedPdfException
        assertFailsWith<EncryptedPdfException> {
            ByteArrayInputStream(pdf).readPdfTables(
                config = ParserConfig(password = "wrong-pass")
            ) { }
        }

        // Correct user password -> extracts rows accurately
        val tables = mutableListOf<PdfTable>()
        ByteArrayInputStream(pdf).readPdfTables(
            config = ParserConfig(password = "secret-user-123")
        ) { tables.add(it) }

        assertEquals(1, tables.size)
        assertEquals(1, tables[0].rowCount)
        assertEquals("12/12/2026", tables[0].rows[0].getString("Date"))
        assertEquals("UPI PAYMENT", tables[0].rows[0].getString("Narration"))
        assertEquals(750.0, tables[0].rows[0].getAmount("Amount"))

        // Correct owner password -> also unlocks and extracts rows
        val ownerTables = mutableListOf<PdfTable>()
        ByteArrayInputStream(pdf).readPdfTables(
            config = ParserConfig(password = "secret-owner-456")
        ) { ownerTables.add(it) }
        assertEquals(1, ownerTables.size)
        assertEquals(750.0, ownerTables[0].rows[0].getAmount("Amount"))
    }

    @Test
    fun `decrypts V4 R4 AES-128 password-protected PDF`() {
        val content = compressFlate(
            """
            BT
            /F1 10 Tf
            1 0 0 1 50 700 Tm (Date) Tj
            1 0 0 1 180 700 Tm (Particulars) Tj
            1 0 0 1 380 700 Tm (Balance) Tj
            1 0 0 1 50 680 Tm (12/12/2026) Tj
            1 0 0 1 180 680 Tm (SALARY CREDIT) Tj
            1 0 0 1 380 680 Tm (50,000.25 Cr) Tj
            ET
            """.trimIndent().toByteArray(Charsets.ISO_8859_1)
        )

        val pdf = buildEncryptedPdf(
            contentStream = content,
            userPassword = "aes-pass-2026",
            ownerPassword = "aes-owner-2026",
            useAes = true
        )

        val tables = mutableListOf<PdfTable>()
        ByteArrayInputStream(pdf).readPdfTables(
            config = ParserConfig(password = "aes-pass-2026")
        ) { tables.add(it) }

        assertEquals(1, tables.size)
        assertEquals(1, tables[0].rowCount)
        assertEquals("SALARY CREDIT", tables[0].rows[0].getString("Particulars"))
        assertEquals(50000.25, tables[0].rows[0].getAmount("Balance"))
    }

    @Test
    fun `unlocks owner-only encrypted PDF automatically when user password is empty`() {
        val content = compressFlate(
            """
            BT
            /F1 10 Tf
            1 0 0 1 50 700 Tm (Date) Tj
            1 0 0 1 180 700 Tm (Description) Tj
            1 0 0 1 380 700 Tm (Amount) Tj
            1 0 0 1 50 680 Tm (01/12/2026) Tj
            1 0 0 1 180 680 Tm (ATM WITHDRAWAL) Tj
            1 0 0 1 380 680 Tm (2,000.00 Dr) Tj
            ET
            """.trimIndent().toByteArray(Charsets.ISO_8859_1)
        )

        val pdf = buildEncryptedPdf(
            contentStream = content,
            userPassword = "",
            ownerPassword = "owner-permissions-only",
            useAes = false
        )

        val tables = mutableListOf<PdfTable>()
        ByteArrayInputStream(pdf).readPdfTables { tables.add(it) }

        assertEquals(1, tables.size)
        assertEquals("ATM WITHDRAWAL", tables[0].rows[0].getString("Description"))
        assertEquals(2000.0, tables[0].rows[0].getAmount("Amount"))
    }

    private fun buildEncryptedPdf(
        contentStream: ByteArray,
        userPassword: String,
        ownerPassword: String,
        useAes: Boolean
    ): ByteArray {
        val padding = byteArrayOf(
            0x28, 0xBF.toByte(), 0x4E, 0x5E, 0x4E, 0x75, 0x8A.toByte(), 0x41,
            0x64, 0x00, 0x4E, 0x56, 0xFF.toByte(), 0xFA.toByte(), 0x01, 0x08,
            0x2E, 0x2E, 0x00, 0xB6.toByte(), 0xD0.toByte(), 0x68, 0x3E, 0x80.toByte(),
            0x2F, 0x0C, 0xA9.toByte(), 0xFE.toByte(), 0x64, 0x53, 0x69, 0x7A
        )

        fun pad(pw: String): ByteArray {
            val raw = pw.toByteArray(Charsets.ISO_8859_1)
            val out = ByteArray(32)
            val n = minOf(raw.size, 32)
            System.arraycopy(raw, 0, out, 0, n)
            if (n < 32) System.arraycopy(padding, 0, out, n, 32 - n)
            return out
        }

        fun rc4Crypt(key: ByteArray, input: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("ARCFOUR")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ARCFOUR"))
            return cipher.doFinal(input)
        }

        fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }

        val md5 = MessageDigest.getInstance("MD5")
        val id0 = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        val permissions = -4 // standard print-allowed permissions
        val r = if (useAes) 4 else 3
        val v = if (useAes) 4 else 2

        // Compute /O (Algorithm 3)
        var ownerDigest = md5.digest(pad(ownerPassword))
        repeat(50) {
            md5.reset()
            ownerDigest = md5.digest(ownerDigest)
        }
        val ownerRc4Key = ownerDigest.copyOf(16)
        var oBytes = rc4Crypt(ownerRc4Key, pad(userPassword))
        for (i in 1..19) {
            val tempKey = ByteArray(16) { j -> (ownerRc4Key[j].toInt() xor i).toByte() }
            oBytes = rc4Crypt(tempKey, oBytes)
        }

        // Compute file key (Algorithm 2)
        md5.reset()
        md5.update(pad(userPassword))
        md5.update(oBytes)
        md5.update(byteArrayOf(
            (permissions and 0xFF).toByte(),
            ((permissions ushr 8) and 0xFF).toByte(),
            ((permissions ushr 16) and 0xFF).toByte(),
            ((permissions ushr 24) and 0xFF).toByte()
        ))
        md5.update(id0)
        var fileDigest = md5.digest()
        repeat(50) {
            md5.reset()
            md5.update(fileDigest, 0, 16)
            fileDigest = md5.digest()
        }
        val fileKey = fileDigest.copyOf(16)

        // Compute /U (Algorithm 5)
        md5.reset()
        md5.update(padding)
        md5.update(id0)
        var uHash = rc4Crypt(fileKey, md5.digest())
        for (i in 1..19) {
            val tempKey = ByteArray(16) { j -> (fileKey[j].toInt() xor i).toByte() }
            uHash = rc4Crypt(tempKey, uHash)
        }
        val uBytes = uHash + ByteArray(16)

        // Encrypt content stream (obj 4, gen 0)
        md5.reset()
        md5.update(fileKey)
        md5.update(byteArrayOf(4, 0, 0, 0, 0))
        if (useAes) md5.update(byteArrayOf(0x73, 0x41, 0x6C, 0x54))
        val objKey = md5.digest().copyOf(16)

        val encryptedStream = if (useAes) {
            val iv = ByteArray(16) { it.toByte() }
            val padLen = 16 - (contentStream.size % 16)
            val padded = contentStream + ByteArray(padLen) { padLen.toByte() }
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(objKey, "AES"), IvParameterSpec(iv))
            iv + cipher.doFinal(padded)
        } else {
            rc4Crypt(objKey, contentStream)
        }

        val out = ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))

        w("%PDF-1.4\n")
        w("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
        w("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")
        w("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R >>\nendobj\n")
        w("4 0 obj\n<< /Filter /FlateDecode /Length ${encryptedStream.size} >>\nstream\n")
        out.write(encryptedStream)
        w("\nendstream\nendobj\n")

        val cfBlock = if (useAes) {
            "/CF << /StdCF << /CFM /AESV2 /Length 16 >> >> /StmF /StdCF /StrF /StdCF "
        } else {
            ""
        }
        w(
            "5 0 obj\n<< /Filter /Standard /V $v /R $r /Length 128 /P $permissions " +
                "$cfBlock/O <${toHex(oBytes)}> /U <${toHex(uBytes)}> >>\nendobj\n"
        )
        w("trailer\n<< /Root 1 0 R /Encrypt 5 0 R /ID [<${toHex(id0)}> <${toHex(id0)}>] >>\n%%EOF\n")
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
}
