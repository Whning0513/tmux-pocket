package com.tmuxpocket.app

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Interoperable E2E cipher (tmux-pocket-e2e-v1).
 * Wire format: "v1:" + base64(version(1) || salt(16) || nonce(16) || ciphertext || tag(32))
 * Matches agent/tmux_agent.py and relay/pwa/index.html byte-for-byte.
 */
class E2ECipher(
    psk: String,
    customSendSalt: ByteArray? = null,
) {
    companion object {
        const val VERSION: Byte = 1
        const val VERSION_ZLIB: Byte = 2
        const val PREFIX = "v1:"
        const val PREFIX_V2 = "v2:"
        const val PBKDF2_ITERATIONS = 100_000
        const val SALT_LEN = 16
        const val NONCE_LEN = 16
        const val TAG_LEN = 32
    }

    private val pskBytes: ByteArray = psk.toByteArray(Charsets.UTF_8).also {
        require(it.isNotEmpty()) { "E2E_PSK must not be empty" }
    }
    private val random = SecureRandom()
    private val sendSalt: ByteArray = customSendSalt?.copyOf() ?: ByteArray(SALT_LEN).also {
        random.nextBytes(it)
    }
    private val keyCache = LinkedHashMap<String, Pair<ByteArray, ByteArray>>(32, 0.75f, true)

    init {
        require(sendSalt.size == SALT_LEN) { "salt must be $SALT_LEN bytes" }
    }

    @Synchronized
    private fun deriveKeys(salt: ByteArray): Pair<ByteArray, ByteArray> {
        val cacheKey = Base64.getEncoder().encodeToString(salt)
        keyCache[cacheKey]?.let { return it }

        val master = pbkdf2HmacSha256(pskBytes, salt, PBKDF2_ITERATIONS, 64)
        val pair = master.copyOfRange(0, 32) to master.copyOfRange(32, 64)
        if (keyCache.size >= 32) {
            val eldest = keyCache.entries.iterator().next().key
            keyCache.remove(eldest)
        }
        keyCache[cacheKey] = pair
        return pair
    }

    private fun pbkdf2HmacSha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        dkLen: Int,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val hLen = 32
        val blocks = (dkLen + hLen - 1) / hLen
        val output = ByteArray(blocks * hLen)
        val intBuf = ByteArray(4)

        for (blockIdx in 1..blocks) {
            intBuf[0] = (blockIdx ushr 24).toByte()
            intBuf[1] = (blockIdx ushr 16).toByte()
            intBuf[2] = (blockIdx ushr 8).toByte()
            intBuf[3] = blockIdx.toByte()

            mac.reset()
            mac.update(salt)
            mac.update(intBuf)
            var u = mac.doFinal()
            val t = u.copyOf()

            for (iter in 2..iterations) {
                mac.reset()
                u = mac.doFinal(u)
                for (j in 0 until hLen) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, output, (blockIdx - 1) * hLen, hLen)
        }
        return output.copyOf(dkLen)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray, offset: Int = 0, len: Int = data.size): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(data, offset, len)
        return mac.doFinal()
    }

    private fun xorKeystream(encKey: ByteArray, nonce: ByteArray, data: ByteArray): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        val out = ByteArray(data.size)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(encKey, "HmacSHA256"))
        val counterInput = ByteArray(NONCE_LEN + 4)
        System.arraycopy(nonce, 0, counterInput, 0, NONCE_LEN)
        val bb = ByteBuffer.wrap(counterInput, NONCE_LEN, 4)

        var counter = 0
        var offset = 0
        while (offset < data.size) {
            bb.putInt(NONCE_LEN, counter)
            mac.reset()
            val block = mac.doFinal(counterInput)
            val take = minOf(32, data.size - offset)
            for (i in 0 until take) {
                out[offset + i] = (data[offset + i].toInt() xor block[i].toInt()).toByte()
            }
            offset += take
            counter += 1
        }
        return out
    }

    private fun compressZlib(input: ByteArray): ByteArray {
        val deflater = Deflater(6)
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream(input.size)
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val count = deflater.deflate(buf)
            if (count > 0) out.write(buf, 0, count)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun decompressZlib(input: ByteArray): ByteArray {
        val inflater = Inflater()
        inflater.setInput(input)
        val out = ByteArrayOutputStream(input.size * 3)
        val buf = ByteArray(4096)
        try {
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count > 0) out.write(buf, 0, count)
                else if (inflater.needsInput() || inflater.needsDictionary()) break
            }
        } finally {
            inflater.end()
        }
        return out.toByteArray()
    }

    fun encryptText(
        text: String,
        salt: ByteArray? = null,
        nonce: ByteArray? = null,
        compress: Boolean = false,
    ): String {
        val useSalt = salt ?: sendSalt
        val useNonce = nonce ?: ByteArray(NONCE_LEN).also { random.nextBytes(it) }
        require(useSalt.size == SALT_LEN && useNonce.size == NONCE_LEN) { "Invalid salt or nonce length" }

        val rawPlain = text.toByteArray(Charsets.UTF_8)
        var ver = VERSION
        var prefix = PREFIX
        var payload = rawPlain
        if (compress && rawPlain.size >= 128) {
            val zipped = compressZlib(rawPlain)
            if (zipped.size < rawPlain.size) {
                ver = VERSION_ZLIB
                prefix = PREFIX_V2
                payload = zipped
            }
        }

        val (encKey, macKey) = deriveKeys(useSalt)
        val ciphertext = xorKeystream(encKey, useNonce, payload)

        val headerAndCt = ByteArray(1 + SALT_LEN + NONCE_LEN + ciphertext.size)
        headerAndCt[0] = ver
        System.arraycopy(useSalt, 0, headerAndCt, 1, SALT_LEN)
        System.arraycopy(useNonce, 0, headerAndCt, 1 + SALT_LEN, NONCE_LEN)
        System.arraycopy(ciphertext, 0, headerAndCt, 1 + SALT_LEN + NONCE_LEN, ciphertext.size)

        val tag = hmacSha256(macKey, headerAndCt)
        val full = ByteArray(headerAndCt.size + TAG_LEN)
        System.arraycopy(headerAndCt, 0, full, 0, headerAndCt.size)
        System.arraycopy(tag, 0, full, headerAndCt.size, TAG_LEN)

        return prefix + Base64.getEncoder().encodeToString(full)
    }

    fun decryptText(token: String): String {
        val expectedVer: Byte
        val b64Part: String
        when {
            token.startsWith(PREFIX_V2) -> {
                expectedVer = VERSION_ZLIB
                b64Part = token.substring(PREFIX_V2.length)
            }
            token.startsWith(PREFIX) -> {
                expectedVer = VERSION
                b64Part = token.substring(PREFIX.length)
            }
            else -> throw IllegalArgumentException("Unsupported ciphertext prefix")
        }
        val raw = Base64.getDecoder().decode(b64Part)
        val minLen = 1 + SALT_LEN + NONCE_LEN + TAG_LEN
        require(raw.size >= minLen) { "Ciphertext too short" }
        require(raw[0] == expectedVer) { "Unsupported E2E version: ${raw[0]}" }

        val salt = raw.copyOfRange(1, 1 + SALT_LEN)
        val nonce = raw.copyOfRange(1 + SALT_LEN, 1 + SALT_LEN + NONCE_LEN)
        val ctStart = 1 + SALT_LEN + NONCE_LEN
        val ctEnd = raw.size - TAG_LEN
        val ciphertext = raw.copyOfRange(ctStart, ctEnd)
        val tag = raw.copyOfRange(ctEnd, raw.size)

        val (encKey, macKey) = deriveKeys(salt)
        val expectedTag = hmacSha256(macKey, raw, 0, ctEnd)
        if (!MessageDigest.isEqual(tag, expectedTag)) {
            throw SecurityException("Authentication failed (invalid PSK or tampered payload)")
        }

        val rawOut = xorKeystream(encKey, nonce, ciphertext)
        val plaintext = if (expectedVer == VERSION_ZLIB) decompressZlib(rawOut) else rawOut
        return String(plaintext, Charsets.UTF_8)
    }
}
