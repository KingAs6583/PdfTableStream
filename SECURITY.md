# Security Policy

## Supported Versions

| Version | Supported |
| :--- | :--- |
| 1.0.x | Yes |

## Reporting a Vulnerability

If you discover a security vulnerability (such as a decompression bomb bypass, parser infinite loop, or memory exhaustion vector), please report it privately via GitHub Security Advisories rather than opening a public issue.

`PdfTableStream` enforces configurable safety limits in `ParserConfig` (`maxFileSizeBytes`, `maxPages`, `maxDecompressedStreamBytes`, `maxRowsPerPage`) to protect mobile devices from malformed or malicious PDF inputs.
