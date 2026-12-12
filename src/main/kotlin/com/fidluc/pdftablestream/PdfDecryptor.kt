package com.fidluc.pdftablestream

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin PDF Standard Security Handler (ISO 32000-1 Section 7.6) for `/V 1`–`/V 4` (`/R 2`–`/R 4`).
 *
 * Supports RC4-40, RC4-128, and AES-128-CBC using only standard `java.security.MessageDigest`
 * and `javax.crypto.Cipher` (built into Java 8 and Android API 1+).
 */
internal class PdfDecryptor private constructor(
    private val fileKey: ByteArray,
    private val useAesForStreams: Boolean,
    private val identityStreams: Boolean
) {

    fun decryptStream(objNum: Int, genNum: Int, encryptedBytes: ByteArray): ByteArray {
        if (identityStreams || encryptedBytes.isEmpty()) {
            return encryptedBytes
        }

        val md5 = MessageDigest.getInstance("MD5")
        md5.update(fileKey)
        md5.update(byteArrayOf(
            (objNum and 0xFF).toByte(),
            ((objNum ushr 8) and 0xFF).toByte(),
            ((objNum ushr 16) and 0xFF).toByte(),
            (genNum and 0xFF).toByte(),
            ((genNum ushr 8) and 0xFF).toByte()
        ))
        if (useAesForStreams) {
            md5.update(AES_SALT)
        }
        val objKeyLen = minOf(fileKey.size + 5, 16)
        val objKey = md5.digest().copyOf(objKeyLen)

        return if (useAesForStreams) {
            decryptAesCbc(objKey, encryptedBytes)
        } else {
            rc4(objKey, encryptedBytes)
        }
    }

    companion object {
        private val PADDING = byteArrayOf(
            0x28, 0xBF.toByte(), 0x4E, 0x5E, 0x4E, 0x75, 0x8A.toByte(), 0x41,
            0x64, 0x00, 0x4E, 0x56, 0xFF.toByte(), 0xFA.toByte(), 0x01, 0x08,
            0x2E, 0x2E, 0x00, 0xB6.toByte(), 0xD0.toByte(), 0x68, 0x3E, 0x80.toByte(),
            0x2F, 0x0C, 0xA9.toByte(), 0xFE.toByte(), 0x64, 0x53, 0x69, 0x7A
        )

        private val AES_SALT = byteArrayOf(0x73, 0x41, 0x6C, 0x54) // "sAlT"

        private val FILTER_REGEX = Regex("""/Filter\s*/([A-Za-z0-9_+.\-]+)""")
        private val V_REGEX = Regex("""/V\s+(\d+)""")
        private val R_REGEX = Regex("""/R\s+(\d+)""")
        private val LENGTH_REGEX = Regex("""/Length\s+(\d+)""")
        private val P_REGEX = Regex("""/P\s+(-?\d+)""")
        private val ENCRYPT_METADATA_REGEX = Regex("""/EncryptMetadata\s+(true|false)""")
        private val STMF_REGEX = Regex("""/StmF\s*/([A-Za-z0-9_+.\-]+)""")
        private val CFM_AESV2_REGEX = Regex("""/CFM\s*/AESV2\b""")

        fun create(
            encryptDictText: String,
            trailerId0: ByteArray?,
            password: String?
        ): PdfDecryptor {
            val filter = FILTER_REGEX.find(encryptDictText)?.groupValues?.get(1)
            if (filter != null && filter != "Standard") {
                throw EncryptedPdfException(
                    "Unsupported PDF security filter '/$filter'. Unlock the PDF first or supply a PdfOcrFallback adapter."
                )
            }

            val v = V_REGEX.find(encryptDictText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val r = R_REGEX.find(encryptDictText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (v !in 1..4 || r !in 2..4) {
                throw EncryptedPdfException(
                    "Unsupported PDF encryption revision (/V $v /R $r). Only V1-V4 (R2-R4) are supported; unlock the PDF first or supply a PdfOcrFallback adapter."
                )
            }

            val lengthBits = LENGTH_REGEX.find(encryptDictText)?.groupValues?.get(1)?.toIntOrNull()
                ?: if (r == 2) 40 else 128
            val keyLengthBytes = if (r == 2) 5 else (lengthBits / 8).coerceIn(5, 16)
            val permissions = P_REGEX.find(encryptDictText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val encryptMetadata = ENCRYPT_METADATA_REGEX.find(encryptDictText)?.groupValues?.get(1) != "false"

            val oBytes = extractNamedByteString(encryptDictText, "/O")
                ?: throw EncryptedPdfException("Invalid /Encrypt dictionary: missing /O entry.")
            val uBytes = extractNamedByteString(encryptDictText, "/U")
                ?: throw EncryptedPdfException("Invalid /Encrypt dictionary: missing /U entry.")
            val id0 = trailerId0 ?: ByteArray(0)

            var useAesForStreams = false
            var identityStreams = false
            if (v == 4) {
                val stmF = STMF_REGEX.find(encryptDictText)?.groupValues?.get(1) ?: "Identity"
                if (stmF == "Identity") {
                    identityStreams = true
                } else {
                    // Check if the named crypt filter or /CF section specifies /CFM /AESV2
                    val namedCfRegex = Regex("""/$stmF\s*<<(.*?)>>""", RegexOption.DOT_MATCHES_ALL)
                    val cfBody = namedCfRegex.find(encryptDictText)?.groupValues?.get(1) ?: encryptDictText
                    useAesForStreams = CFM_AESV2_REGEX.containsMatchIn(cfBody)
                }
            }

            val candidatePassword = password ?: ""
            val fileKey = authenticateUser(
                paddedUser = padPassword(candidatePassword),
                oBytes = oBytes,
                uBytes = uBytes,
                permissions = permissions,
                id0 = id0,
                r = r,
                keyLengthBytes = keyLengthBytes,
                encryptMetadata = encryptMetadata
            ) ?: authenticateOwner(
                ownerPassword = candidatePassword,
                oBytes = oBytes,
                uBytes = uBytes,
                permissions = permissions,
                id0 = id0,
                r = r,
                keyLengthBytes = keyLengthBytes,
                encryptMetadata = encryptMetadata
            ) ?: throw EncryptedPdfException(
                if (password == null) {
                    "PDF is encrypted (/Encrypt detected). Provide ParserConfig(password = ...), unlock the PDF first, or supply a PdfOcrFallback adapter."
                } else {
                    "Incorrect PDF password for encrypted document."
                }
            )

            return PdfDecryptor(
                fileKey = fileKey,
                useAesForStreams = useAesForStreams,
                identityStreams = identityStreams
            )
        }

        private fun authenticateUser(
            paddedUser: ByteArray,
            oBytes: ByteArray,
            uBytes: ByteArray,
            permissions: Int,
            id0: ByteArray,
            r: Int,
            keyLengthBytes: Int,
            encryptMetadata: Boolean
        ): ByteArray? {
            val fileKey = computeEncryptionKey(
                paddedUser = paddedUser,
                oBytes = oBytes,
                permissions = permissions,
                id0 = id0,
                r = r,
                keyLengthBytes = keyLengthBytes,
                encryptMetadata = encryptMetadata
            )

            val expectedU = computeUValue(fileKey, id0, r)
            val compareLen = if (r == 2) 32 else 16
            if (uBytes.size < compareLen || expectedU.size < compareLen) return null
            for (i in 0 until compareLen) {
                if (uBytes[i] != expectedU[i]) return null
            }
            return fileKey
        }

        private fun authenticateOwner(
            ownerPassword: String,
            oBytes: ByteArray,
            uBytes: ByteArray,
            permissions: Int,
            id0: ByteArray,
            r: Int,
            keyLengthBytes: Int,
            encryptMetadata: Boolean
        ): ByteArray? {
            val md5 = MessageDigest.getInstance("MD5")
            var digest = md5.digest(padPassword(ownerPassword))
            if (r >= 3) {
                repeat(50) {
                    md5.reset()
                    digest = md5.digest(digest)
                }
            }
            val rc4Key = digest.copyOf(keyLengthBytes)

            val decryptedUser = if (r == 2) {
                rc4(rc4Key, oBytes)
            } else {
                var data = oBytes
                for (i in 19 downTo 0) {
                    val tempKey = ByteArray(rc4Key.size) { j -> (rc4Key[j].toInt() xor i).toByte() }
                    data = rc4(tempKey, data)
                }
                data
            }

            if (decryptedUser.size < 32) return null
            return authenticateUser(
                paddedUser = decryptedUser.copyOf(32),
                oBytes = oBytes,
                uBytes = uBytes,
                permissions = permissions,
                id0 = id0,
                r = r,
                keyLengthBytes = keyLengthBytes,
                encryptMetadata = encryptMetadata
            )
        }

        private fun computeEncryptionKey(
            paddedUser: ByteArray,
            oBytes: ByteArray,
            permissions: Int,
            id0: ByteArray,
            r: Int,
            keyLengthBytes: Int,
            encryptMetadata: Boolean
        ): ByteArray {
            val md5 = MessageDigest.getInstance("MD5")
            md5.update(paddedUser)
            md5.update(oBytes)
            md5.update(byteArrayOf(
                (permissions and 0xFF).toByte(),
                ((permissions ushr 8) and 0xFF).toByte(),
                ((permissions ushr 16) and 0xFF).toByte(),
                ((permissions ushr 24) and 0xFF).toByte()
            ))
            md5.update(id0)
            if (r >= 4 && !encryptMetadata) {
                md5.update(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
            }

            var digest = md5.digest()
            if (r >= 3) {
                repeat(50) {
                    md5.reset()
                    md5.update(digest, 0, keyLengthBytes)
                    digest = md5.digest()
                }
            }
            return digest.copyOf(keyLengthBytes)
        }

        private fun computeUValue(fileKey: ByteArray, id0: ByteArray, r: Int): ByteArray {
            return if (r == 2) {
                rc4(fileKey, PADDING)
            } else {
                val md5 = MessageDigest.getInstance("MD5")
                md5.update(PADDING)
                md5.update(id0)
                var data = md5.digest()
                data = rc4(fileKey, data)
                for (i in 1..19) {
                    val tempKey = ByteArray(fileKey.size) { j -> (fileKey[j].toInt() xor i).toByte() }
                    data = rc4(tempKey, data)
                }
                data
            }
        }

        private fun padPassword(password: String): ByteArray {
            val raw = password.toByteArray(Charsets.ISO_8859_1)
            val out = ByteArray(32)
            val copyLen = minOf(raw.size, 32)
            System.arraycopy(raw, 0, out, 0, copyLen)
            if (copyLen < 32) {
                System.arraycopy(PADDING, 0, out, copyLen, 32 - copyLen)
            }
            return out
        }

        private fun rc4(key: ByteArray, input: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("ARCFOUR")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ARCFOUR"))
            return cipher.doFinal(input)
        }

        private fun decryptAesCbc(key: ByteArray, input: ByteArray): ByteArray {
            if (input.size < 16) return ByteArray(0)
            val iv = input.copyOfRange(0, 16)
            val cipherLen = input.size - 16
            if (cipherLen <= 0) return ByteArray(0)
            // AES/CBC/NoPadding requires block-aligned input (16 bytes)
            val alignedLen = cipherLen - (cipherLen % 16)
            if (alignedLen <= 0) return ByteArray(0)

            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val plain = cipher.doFinal(input, 16, alignedLen)
            if (plain.isEmpty()) return plain

            val pad = plain[plain.size - 1].toInt() and 0xFF
            if (pad in 1..16 && pad <= plain.size) {
                var valid = true
                for (i in plain.size - pad until plain.size) {
                    if ((plain[i].toInt() and 0xFF) != pad) {
                        valid = false
                        break
                    }
                }
                if (valid) {
                    return plain.copyOfRange(0, plain.size - pad)
                }
            }
            return plain
        }

        internal fun extractNamedByteString(dictText: String, key: String): ByteArray? {
            val regex = Regex("""${Regex.escape(key)}\s*([(<])""")
            val match = regex.find(dictText) ?: return null
            val startIdx = match.range.last
            return parsePdfByteString(dictText, startIdx)?.first
        }

        internal fun extractFirstIdBytes(trailerText: String): ByteArray? {
            val idMatch = Regex("""/ID\s*\[\s*([(<])""").find(trailerText) ?: return null
            val startIdx = idMatch.range.last
            return parsePdfByteString(trailerText, startIdx)?.first
        }

        internal fun parsePdfByteString(text: String, startIdx: Int): Pair<ByteArray, Int>? {
            if (startIdx >= text.length) return null
            return when (text[startIdx]) {
                '<' -> parseHexByteString(text, startIdx)
                '(' -> parseLiteralByteString(text, startIdx)
                else -> null
            }
        }

        private fun parseHexByteString(text: String, startIdx: Int): Pair<ByteArray, Int>? {
            val endIdx = text.indexOf('>', startIdx + 1)
            if (endIdx < 0) return null
            val hex = StringBuilder()
            for (i in startIdx + 1 until endIdx) {
                val c = text[i]
                if (!c.isWhitespace()) hex.append(c)
            }
            if (hex.length % 2 == 1) hex.append('0')
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out to (endIdx + 1)
        }

        private fun parseLiteralByteString(text: String, startIdx: Int): Pair<ByteArray, Int>? {
            val out = ByteArrayOutputStream()
            var i = startIdx + 1
            var depth = 1
            while (i < text.length && depth > 0) {
                val c = text[i]
                when (c) {
                    '(' -> {
                        depth++
                        out.write(c.code)
                        i++
                    }
                    ')' -> {
                        depth--
                        if (depth > 0) out.write(c.code)
                        i++
                    }
                    '\\' -> {
                        i++
                        if (i >= text.length) break
                        val esc = text[i]
                        when (esc) {
                            'n' -> { out.write('\n'.code); i++ }
                            'r' -> { out.write('\r'.code); i++ }
                            't' -> { out.write('\t'.code); i++ }
                            'b' -> { out.write('\b'.code); i++ }
                            'f' -> { out.write(0x0C); i++ }
                            '(', ')', '\\' -> { out.write(esc.code); i++ }
                            '\r' -> {
                                i++
                                if (i < text.length && text[i] == '\n') i++
                            }
                            '\n' -> i++
                            in '0'..'7' -> {
                                var oct = esc.code - '0'.code
                                i++
                                repeat(2) {
                                    if (i < text.length && text[i] in '0'..'7') {
                                        oct = (oct shl 3) or (text[i].code - '0'.code)
                                        i++
                                    }
                                }
                                out.write(oct and 0xFF)
                            }
                            else -> { out.write(esc.code); i++ }
                        }
                    }
                    else -> {
                        out.write(c.code and 0xFF)
                        i++
                    }
                }
            }
            return out.toByteArray() to i
        }
    }
}
