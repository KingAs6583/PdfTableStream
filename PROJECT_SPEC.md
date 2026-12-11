# PdfTableStream — Project Requirements & Architecture Specification

> **Project Name:** `PdfTableStream`
> **Target Ecosystem:** Kotlin (JVM & Android API 21+)
> **Package Name:** `com.fidluc.pdftablestream`
> **Maven Coordinates:** `com.fidluc:pdftablestream:1.0.0` (JitPack: `com.github.KingAs6583:PdfTableStream:1.0.0`)
> **Repository Type:** Standalone Pure Kotlin Library (Zero-Dependency)

---

## 1. Problem Statement & Motivation

Mobile developers (especially on Android using Room DB and Jetpack Compose) need to import structured financial tables from PDF bank statements, invoices, and reports. Existing JVM/Android PDF libraries fail on mobile:
1. **PdfBox-Android / iText:** Bloat APK size by **+12 MB to 25 MB**, introduce `java.awt.*` or AGPL/commercial licensing issues, and load full document object models into RAM.
2. **Naive Text Extraction:** Loses column alignment, captures bank logos/addresses/disclaimers as transaction rows, and splits multi-line UPI narrations into broken rows.

---

## 2. Core Architectural Principles

1. **Zero Third-Party Dependencies:**
   - Pure Kotlin utilizing standard Java runtime I/O (`java.util.zip.Inflater`, `java.io.RandomAccessFile`, `java.io.InputStream`).
   - Zero `android.*` imports in the core engine.
2. **O(1) Heap Page-by-Page Streaming:**
   - `File` inputs are read directly via `RandomAccessFile`; `InputStream` inputs spool to a bounded, delete-on-close temp file.
   - Only an object byte-offset index is held in memory, and only one page's content stream is decompressed and solved at a time.
3. **Strict Image Exclusion:**
   - Any object dictionary containing `/Subtype /Image` or `/Subtype/Image` is skipped immediately without allocating or decoding image bytes.
4. **Hybrid Table Detection:**
   - **Mode A (Lattice):** Clusters horizontal/vertical vector lines (`m`, `l`, `re`) within `±1.5pt` into grid cells.
   - **Mode B (Stream):** Clusters text chunks by `topDownY` (`±3.5pt`), locks onto a configurable 3+ keyword header row, computes dynamic column midpoint boundaries, merges multi-line wrapped narrations, supports multi-page continuation, and stops at footer markers.
5. **Backward Compatibility:**
   - Java 8 bytecode target (`JVM_1_8`) for Android API 21+ through Android 15+.
