package com.limelight.local.plugin

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.zip.DataFormatException
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec
import okio.ByteString.Companion.toByteString

/**
 * Thrown when decompressed plugin output exceeds [PluginCrypto.MAX_DECOMPRESSED_BYTES] (8 MB)
 * so zip bombs cannot OOM the 64 MB QuickJS runtime.
 */
class DecompressionLimitException(message: String) : IllegalArgumentException(message)

/**
 * Implements `ctx.crypto` (protocol §5):
 * md5, md5Bytes, sha1, sha256, sha256Base64, hmac, aes (CBC/GCM), rsa (public-key encrypt),
 * inflateRaw, inflateZlib, gunzip, randomBytes, base64, hex.
 */
object PluginCrypto {
    private val secureRandom = SecureRandom()
    private const val MAX_RANDOM_BYTES = 65_536
    const val MAX_DECOMPRESSED_BYTES = 8 * 1024 * 1024
    const val MAX_COMPRESSED_INPUT_BYTES = 8 * 1024 * 1024
    private const val INFLATE_CHUNK_BYTES = 8_192

    fun md5(data: ByteArray): String = digest("MD5", data)
    fun md5Bytes(data: ByteArray): String = digest("MD5", data)
    fun sha1(data: ByteArray): String = digest("SHA-1", data)
    fun sha256(data: ByteArray): String = digest("SHA-256", data)
    fun sha256Base64(data: ByteArray): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(data))

    /**
     * Decompresses raw DEFLATE (`nowrap = true`) with a strict [maxOutputBytes] ceiling (default 8 MB).
     * Falls back to zlib-wrapped DEFLATE (`nowrap = false`) only when raw DEFLATE fails with a format
     * error AND the input begins with a valid RFC 1950 zlib header (never on size-limit errors).
     */
    fun inflateRaw(
        data: ByteArray,
        maxOutputBytes: Int = MAX_DECOMPRESSED_BYTES,
    ): ByteArray {
        validateDecompressInputs(data, maxOutputBytes)
        return try {
            inflateWithInflater(data, nowrap = true, maxOutputBytes = maxOutputBytes)
        } catch (limit: DecompressionLimitException) {
            throw limit
        } catch (rawErr: IllegalArgumentException) {
            if (looksLikeZlibHeader(data)) {
                inflateWithInflater(data, nowrap = false, maxOutputBytes = maxOutputBytes)
            } else {
                throw rawErr
            }
        }
    }

    /**
     * Decompresses zlib-wrapped DEFLATE (`nowrap = false`, RFC 1950) with a strict [maxOutputBytes] ceiling.
     */
    fun inflateZlib(
        data: ByteArray,
        maxOutputBytes: Int = MAX_DECOMPRESSED_BYTES,
    ): ByteArray {
        validateDecompressInputs(data, maxOutputBytes)
        return inflateWithInflater(data, nowrap = false, maxOutputBytes = maxOutputBytes)
    }

    /**
     * Decompresses a GZIP stream (RFC 1952) with a strict [maxOutputBytes] ceiling (default 8 MB).
     */
    fun gunzip(
        data: ByteArray,
        maxOutputBytes: Int = MAX_DECOMPRESSED_BYTES,
    ): ByteArray {
        validateDecompressInputs(data, maxOutputBytes)
        val out = ByteArrayOutputStream(minOf(data.size * 2, 65_536))
        val buf = ByteArray(INFLATE_CHUNK_BYTES)
        var total = 0L
        try {
            GZIPInputStream(ByteArrayInputStream(data), INFLATE_CHUNK_BYTES).use { gis ->
                while (true) {
                    val read = gis.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > maxOutputBytes) {
                        throw DecompressionLimitException(
                            "Decompressed GZIP payload exceeds ${maxOutputBytes / (1024 * 1024)} MB limit",
                        )
                    }
                    out.write(buf, 0, read)
                }
            }
        } catch (limit: DecompressionLimitException) {
            throw limit
        } catch (e: IOException) {
            throw IllegalArgumentException("Invalid GZIP stream: ${e.message}", e)
        }
        return out.toByteArray()
    }

    private fun validateDecompressInputs(data: ByteArray, maxOutputBytes: Int) {
        require(maxOutputBytes in 1..MAX_DECOMPRESSED_BYTES) {
            "maxOutputBytes must be in 1..$MAX_DECOMPRESSED_BYTES"
        }
        require(data.isNotEmpty()) { "Compressed input must not be empty" }
        require(data.size <= MAX_COMPRESSED_INPUT_BYTES) {
            "Compressed input exceeds ${MAX_COMPRESSED_INPUT_BYTES / (1024 * 1024)} MB limit"
        }
    }

    private fun inflateWithInflater(
        data: ByteArray,
        nowrap: Boolean,
        maxOutputBytes: Int,
    ): ByteArray {
        val inflater = Inflater(nowrap)
        val out = ByteArrayOutputStream(minOf(data.size * 2, 65_536))
        val buf = ByteArray(INFLATE_CHUNK_BYTES)
        var total = 0L
        try {
            inflater.setInput(data)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count > 0) {
                    total += count
                    if (total > maxOutputBytes) {
                        throw DecompressionLimitException(
                            "Decompressed DEFLATE payload exceeds ${maxOutputBytes / (1024 * 1024)} MB limit",
                        )
                    }
                    out.write(buf, 0, count)
                } else if (inflater.needsDictionary()) {
                    throw IllegalArgumentException("Preset dictionary DEFLATE streams are not supported")
                } else if (inflater.needsInput()) {
                    break
                }
            }
            if (!inflater.finished()) {
                throw IllegalArgumentException("Invalid or truncated DEFLATE stream")
            }
            return out.toByteArray()
        } catch (limit: DecompressionLimitException) {
            throw limit
        } catch (e: DataFormatException) {
            throw IllegalArgumentException("Invalid DEFLATE stream: ${e.message}", e)
        } finally {
            inflater.end()
        }
    }

    internal fun looksLikeZlibHeader(data: ByteArray): Boolean {
        if (data.size < 2) return false
        val cmf = data[0].toInt() and 0xFF
        val flg = data[1].toInt() and 0xFF
        val cm = cmf and 0x0F
        val cinfo = cmf ushr 4
        return cm == 8 && cinfo <= 7 && (((cmf shl 8) or flg) % 31 == 0)
    }

    fun hmac(algorithm: String, key: ByteArray, data: ByteArray): String {
        val jcaAlgo = when (algorithm.lowercase(Locale.ROOT).replace("-", "")) {
            "md5" -> "HmacMD5"
            "sha1" -> "HmacSHA1"
            "sha256" -> "HmacSHA256"
            "sha512" -> "HmacSHA512"
            else -> throw IllegalArgumentException("Unsupported HMAC algorithm: $algorithm")
        }
        val mac = Mac.getInstance(jcaAlgo)
        mac.init(SecretKeySpec(key, jcaAlgo))
        return hexEncode(mac.doFinal(data))
    }

    fun aesEncrypt(
        mode: String,
        key: ByteArray,
        iv: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray? = null,
    ): ByteArray = aesOp(Cipher.ENCRYPT_MODE, mode, key, iv, plaintext, aad)

    fun aesDecrypt(
        mode: String,
        key: ByteArray,
        iv: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray? = null,
    ): ByteArray = aesOp(Cipher.DECRYPT_MODE, mode, key, iv, ciphertext, aad)

    private fun aesOp(
        opMode: Int,
        mode: String,
        key: ByteArray,
        iv: ByteArray,
        input: ByteArray,
        aad: ByteArray?,
    ): ByteArray {
        require(key.size == 16 || key.size == 24 || key.size == 32) {
            "AES key must be 16, 24, or 32 bytes (got ${key.size})"
        }
        val secretKey = SecretKeySpec(key, "AES")
        return when (mode.uppercase(Locale.ROOT)) {
            "CBC", "AES-CBC" -> {
                require(iv.size == 16) { "AES-CBC IV must be 16 bytes (got ${iv.size})" }
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(opMode, secretKey, IvParameterSpec(iv))
                cipher.doFinal(input)
            }
            "GCM", "AES-GCM" -> {
                require(iv.size == 12 || iv.size == 16) { "AES-GCM IV must be 12 or 16 bytes (got ${iv.size})" }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(opMode, secretKey, GCMParameterSpec(128, iv))
                if (aad != null && aad.isNotEmpty()) {
                    cipher.updateAAD(aad)
                }
                cipher.doFinal(input)
            }
            else -> throw IllegalArgumentException("Unsupported AES mode: $mode (use CBC or GCM)")
        }
    }

    /**
     * Encrypts [data] with an RSA public key in PEM (SPKI) or raw base64 DER format.
     */
    fun rsaEncrypt(
        publicKeyPem: String,
        data: ByteArray,
        padding: String = "PKCS1",
    ): ByteArray {
        val cleaned = publicKeyPem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace(Regex("\\s+"), "")
        val der = base64Decode(cleaned)
        val pubKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der))
        val cipher = when (padding.uppercase(Locale.ROOT)) {
            "PKCS1", "RSA/ECB/PKCS1PADDING" -> {
                Cipher.getInstance("RSA/ECB/PKCS1Padding").also { it.init(Cipher.ENCRYPT_MODE, pubKey) }
            }
            "OAEP", "OAEP-SHA256", "OAEPWITHSHA-256ANDMGF1PADDING" -> {
                Cipher.getInstance("RSA/ECB/OAEPPadding").also {
                    it.init(
                        Cipher.ENCRYPT_MODE,
                        pubKey,
                        OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
                    )
                }
            }
            "OAEP-SHA1", "OAEPWITHSHA-1ANDMGF1PADDING" -> {
                Cipher.getInstance("RSA/ECB/OAEPPadding").also {
                    it.init(
                        Cipher.ENCRYPT_MODE,
                        pubKey,
                        OAEPParameterSpec("SHA-1", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT),
                    )
                }
            }
            else -> throw IllegalArgumentException("Unsupported RSA padding: $padding")
        }
        return cipher.doFinal(data)
    }

    fun randomBytes(length: Int): ByteArray {
        require(length in 0..MAX_RANDOM_BYTES) { "randomBytes length must be in 0..$MAX_RANDOM_BYTES" }
        return ByteArray(length).also { secureRandom.nextBytes(it) }
    }

    fun base64Encode(data: ByteArray, urlSafe: Boolean = false): String =
        if (urlSafe) Base64.getUrlEncoder().withoutPadding().encodeToString(data)
        else Base64.getEncoder().encodeToString(data)

    fun base64Decode(encoded: String): ByteArray {
        val normalized = encoded.trim().replace('-', '+').replace('_', '/')
        val padded = when (normalized.length % 4) {
            2 -> "$normalized=="
            3 -> "$normalized="
            else -> normalized
        }
        return Base64.getDecoder().decode(padded)
    }

    fun hexEncode(data: ByteArray): String = data.toByteString().hex()

    fun hexDecode(hex: String): ByteArray {
        val cleaned = hex.trim()
        require(cleaned.length % 2 == 0) { "Hex string must have even length" }
        val out = ByteArray(cleaned.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(cleaned[i * 2], 16)
            val lo = Character.digit(cleaned[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character at index ${i * 2}" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun digest(algo: String, data: ByteArray): String =
        hexEncode(MessageDigest.getInstance(algo).digest(data))
}
