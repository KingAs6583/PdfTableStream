# Changelog

All notable changes to `PdfTableStream` will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.0.0] - 2026-12-11

### Added
- Initial release of `PdfTableStream` (`com.fidluc.pdftablestream`).
- `PdfObjectReader`: O(1)-heap `RandomAccessFile` object scanner, `FlateDecode` (`Inflater`) decompression, `/Encrypt` detection (`EncryptedPdfException`), `/Pages`/`/Kids` page order resolution, and zero-allocation `/Subtype /Image` skipping.
- `ToUnicodeCMapParser`: `beginbfchar` and `beginbfrange` hex glyph-to-UTF-8 decoding.
- `ContentStreamLexer`: Graphics state (`q`/`Q`/`cm`), text positioning (`Tm`/`Td`/`TD`/`TL`/`T*`/`Tf`/`Tj`/`TJ`), and vector path (`m`/`l`/`re`) extraction normalized to top-down coordinates.
- `TableGridSolver`: Hybrid Lattice + Stream table solver with header keyword anchoring, dynamic column boundaries, multi-line narration merging, multi-page continuation, and footer stop detection.
- `TableRowRecord`: Flyweight row accessor with `getString`, `getAmount` (currency/comma/`Cr`/`Dr` parsing), `getInt`, `getLong`, and `toMap`.
- `PdfOcrFallback`: Optional functional interface for Android `PdfRenderer` + ML Kit integration.
