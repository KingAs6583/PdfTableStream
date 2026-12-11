# Project Rules for PdfTableStream

## 1. Strict No-Emoji Policy
- Under no circumstances should emojis be added to this codebase, comments, docstrings, commit messages, pull requests, or markdown documentation.
- Maintain a strictly professional, clean plain-text standard.
- Use standard Markdown elements (such as `[x]`, `-`, `*`, or standard typography) instead of emoji symbols.

## 2. Core Architectural Invariants
- Zero third-party runtime dependencies in `build.gradle.kts`.
- Standard Java I/O only: `java.util.zip.Inflater`, `java.io.RandomAccessFile`, `java.io.InputStream`.
- O(1) heap / page-by-page streaming: Never load entire PDF documents or all decompressed page streams into memory simultaneously.
- Strict Image Exclusion: Skip `/Subtype /Image` streams at the byte-offset level without allocating or decoding image bytes.
- Java 8 bytecode target: Keep `jvmTarget = JVM_1_8` in Kotlin compilation for universal Android API 21+ and JVM compatibility.
- Zero `android.*` imports in the core engine: Operate purely on `java.io.InputStream` and `java.io.File`.
