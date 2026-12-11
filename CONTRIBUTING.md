# Contributing to PdfTableStream

Thank you for your interest in contributing to `PdfTableStream`.

## Architectural Invariants

All pull requests must preserve the core design principles:
1. **Zero Third-Party Runtime Dependencies:** Only standard Kotlin stdlib and standard Java SE APIs (`java.io.*`, `java.util.zip.*`) are allowed in `main`.
2. **No `java.awt.*` or `android.*` Imports:** The core library must remain 100% compatible with both JVM and Android API 21+ (`JVM_1_8` bytecode target).
3. **O(1) Heap Streaming:** Never buffer entire multi-page PDFs or all decompressed streams in memory.
4. **Strict No-Emoji Policy:** No emojis in code, comments, commit messages, or documentation.

## Running Tests Locally

```bash
./gradlew test
./gradlew assemble
```
