package com.tmuxpocket.app

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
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
        const val PREFIX = "v1:"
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

    fun encryptText(
        text: String,
        salt: ByteArray? = null,
        nonce: ByteArray? = null,
    ): String {
        val useSalt = salt ?: sendSalt
        val useNonce = nonce ?: ByteArray(NONCE_LEN).also { random.nextBytes(it) }
        require(useSalt.size == SALT_LEN && useNonce.size == NONCE_LEN) { "Invalid salt or nonce length" }

        val plaintext = text.toByteArray(Charsets.UTF_8)
        val (encKey, macKey) = deriveKeys(useSalt)
        val ciphertext = xorKeystream(encKey, useNonce, plaintext)

        val headerAndCt = ByteArray(1 + SALT_LEN + NONCE_LEN + ciphertext.size)
        headerAndCt[0] = VERSION
        System.arraycopy(useSalt, 0, headerAndCt, 1, SALT_LEN)
        System.arraycopy(useNonce, 0, headerAndCt, 1 + SALT_LEN, NONCE_LEN)
        System.arraycopy(ciphertext, 0, headerAndCt, 1 + SALT_LEN + NONCE_LEN, ciphertext.size)

        val tag = hmacSha256(macKey, headerAndCt)
        val full = ByteArray(headerAndCt.size + TAG_LEN)
        System.arraycopy(headerAndCt, 0, full, 0, headerAndCt.size)
        System.arraycopy(tag, 0, full, headerAndCt.size, TAG_LEN)

        return PREFIX + Base64.getEncoder().encodeToString(full)
    }

    fun decryptText(token: String): String {
        require(token.startsWith(PREFIX)) { "Unsupported ciphertext prefix" }
        val raw = Base64.getDecoder().decode(token.substring(PREFIX.length))
        val minLen = 1 + SALT_LEN + NONCE_LEN + TAG_LEN
        require(raw.size >= minLen) { "Ciphertext too short" }
        require(raw[0] == VERSION) { "Unsupported E2E version: ${raw[0]}" }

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

        val plaintext = xorKeystream(encKey, nonce, ciphertext)
        return String(plaintext, Charsets.UTF_8)
    }
}
