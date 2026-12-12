# PdfTableStream

> **Zero-dependency, O(1) memory, streaming PDF table extraction library for Kotlin & Android.**

PdfTableStream is the official PDF companion to [SheetStream](https://github.com/KingAs6583/SheetStream) (`com.fidluc.sheetstream`). It is engineered specifically for mobile apps (and backend services) that need to extract structured tabular data from bank statements, invoices, and financial PDFs without bloating the APK with 20+ MB PDF libraries or crashing with `OutOfMemoryError`.

---

## Why PdfTableStream?

| Feature | PdfBox-Android | Tabula / iText | PdfTableStream |
| :--- | :--- | :--- | :--- |
| **APK Size Impact** | +12 MB to 18 MB | +8 MB to 25 MB | **~103 KB (0 KB dependencies)** |
| **License** | Apache-2.0 | AGPL / Commercial | **Apache-2.0 (Play Store safe)** |
| **Memory Consumption** | High (full document DOM) | High (in-memory page trees) | **O(1) Page-by-Page Streaming** |
| **Embedded Images** | Decoded / buffered | Decoded / buffered | **Skipped at byte-offset level** |
| **Android Compatibility** | API 21+ (heavy DEX) | Risky (AWT dependencies) | **100% Native (API 21+, Java 8)** |
| **Dependencies** | FontBox, Commons Logging, BC | Multiple | **0 (Pure Kotlin + Java stdlib)** |

---

## Installation

### Option 1: JitPack (Recommended for Gradle projects)

Add JitPack repository to your root `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = java.net.URI("https://jitpack.io") }
    }
}
```

Add PdfTableStream to your app module `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.KingAs6583:PdfTableStream:1.1.0")
}
```

### Option 2: Direct GitHub Releases (JAR)

1. Download `pdftablestream-1.1.0.jar` from the GitHub Releases page.
2. Place the JAR into your Android project's `app/libs/` directory.
3. In `app/build.gradle.kts`, add:

```kotlin
dependencies {
    implementation(files("libs/pdftablestream-1.1.0.jar"))
}
```

---

## Quick Usage

```kotlin
import com.fidluc.pdftablestream.*
import java.io.File

File("bank_statement.pdf").readPdfTables(config = ParserConfig()) { table ->
    println("Page: ${table.pageNumber}, Headers: ${table.headers}")
    table.forEachRow { row ->
        val date = row.getString("Date")         // Case-insensitive header match
        val desc = row.getString(2)              // 1-based column index fallback
        val debit = row.getAmount("Debit")       // Parses "1,25,000.50 Dr" / "₹500.00" -> Double
        val credit = row.getAmount("Credit")
        val balance = row.getAmount("Balance")

        println("$date | $desc | -$debit | +$credit | Bal: $balance")
    }
}
```

---

## Integration into Android (ContentResolver + Room DB)

Works seamlessly on **any Android version (API 21+ through Android 15+)** with **Java 8 bytecode** compatibility and zero `android.*` dependencies in the core library.

```kotlin
suspend fun importStatement(context: Context, pdfUri: Uri, transactionDao: TransactionDao) {
    context.contentResolver.openInputStream(pdfUri)?.use { inputStream ->
        inputStream.readPdfTables { table ->
            val batch = mutableListOf<TransactionEntity>()
            table.forEachRow { row ->
                val date = row.getString("Date") ?: return@forEachRow
                val narration = row.getString("Narration")
                    ?: row.getString("Particulars")
                    ?: row.getString("Description")
                    ?: ""
                val debit = row.getAmount("Debit") ?: row.getAmount("Withdrawal") ?: 0.0
                val credit = row.getAmount("Credit") ?: row.getAmount("Deposit") ?: 0.0
                val amount = if (credit > 0.0) credit else -debit

                batch.add(TransactionEntity(date = date, narration = narration, amount = amount))
            }
            if (batch.isNotEmpty()) {
                transactionDao.insertAll(batch)
            }
        }
    }
}
```

---

## Optional Android OCR Fallback (`PdfOcrFallback`)

For scanned image-only PDFs or unsupported custom font encodings where pure-Kotlin stream extraction yields 0 rows on a page, supply a `PdfOcrFallback` using Android's built-in `PdfRenderer` + ML Kit Text Recognition. Returned `TextChunk` bounding boxes are routed through the exact same `TableGridSolver`:

```kotlin
val ocrFallback = PdfOcrFallback { pageIndex ->
    // 1. Open pageIndex via android.graphics.pdf.PdfRenderer and render to Bitmap
    // 2. Run ML Kit TextRecognition.getClient(...)
    // 3. Map each ML Kit Text.Line boundingBox to TextChunk(text, left, top, width, height)
    emptyList()
}

inputStream.readPdfTables(ocrFallback = ocrFallback) { table ->
    table.forEachRow { row ->
        // Identical TableRowRecord API
    }
}
```

---

## Testing Locally (Without Android Emulator)

### Command Line
```bash
./gradlew test
./gradlew run
```

---

## Package Structure & Architecture Rationale

PdfTableStream intentionally uses a flat package structure (`com.fidluc.pdftablestream`):

```text
src/main/kotlin/com/fidluc/pdftablestream/
├── PdfTableStream.kt        // Public DSL & streaming entry points (InputStream.readPdfTables { ... })
├── PdfObjectReader.kt       // Low-level PDF object scanner & FlateDecode (Inflater) stream extractor
├── ToUnicodeCMapParser.kt   // Parses font /ToUnicode CMaps to decode hex glyph strings to UTF-8
├── ContentStreamLexer.kt    // Extracts text coordinates (Tm/Td/Tj/TJ) & vector lines (m/l/re)
├── TableGridSolver.kt       // Hybrid Lattice (vector ruling lines) + Stream (header-anchored X/Y) solver
├── TableRowRecord.kt        // Flyweight typed row accessor matching SheetStream's RowRecord API
├── OcrFallbackAdapter.kt    // Optional lightweight interface allowing Android PdfRenderer + ML Kit plug-in
└── Exceptions.kt            // Clean, descriptive library exceptions & ParserConfig
```

---

## Documentation & Project Links

- [Project Architecture Spec](PROJECT_SPEC.md)
- [Changelog](CHANGELOG.md)
- [Contributing Guidelines](CONTRIBUTING.md)
- [Security Policy](SECURITY.md)
- [License](LICENSE)
