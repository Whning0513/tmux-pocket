package com.tmuxpocket.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class E2ECipherAndExtractorTest {
    companion object {
        private const val GOLDEN_PSK = "pocket-secret-密钥-2026!"
        private const val GOLDEN_PLAINTEXT = "你好 tmux-pocket! ⏺ Loss=0.1234\nLine 2"
        private const val GOLDEN_TOKEN =
            "v1:AQECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gGG6CbcXGqJZfaIRyiWst+KHwWat+uoOVji4g/xAW84GU56vDtTvaRZ/GMKgPrGm8YcTKEkRYqJHqwmxVRkQkUmYIHwqfzZLXkRU="
    }

    @Test
    fun testGoldenVectorMatchesPythonAndWebCrypto() {
        val salt = ByteArray(16) { (it + 1).toByte() }
        val nonce = ByteArray(16) { (it + 17).toByte() }
        val cipher = E2ECipher(GOLDEN_PSK, customSendSalt = salt)

        val encrypted = cipher.encryptText(GOLDEN_PLAINTEXT, salt = salt, nonce = nonce)
        assertEquals(GOLDEN_TOKEN, encrypted)
        assertEquals(GOLDEN_PLAINTEXT, cipher.decryptText(GOLDEN_TOKEN))
    }

    @Test
    fun testRoundTripAndTamperRejection() {
        val cipher = E2ECipher("another-strong-psk")
        val text = "multi-line\n终端输出\n" + "A".repeat(2048)
        val enc = cipher.encryptText(text)
        assertEquals(text, cipher.decryptText(enc))

        val wrongCipher = E2ECipher("wrong-psk")
        assertThrows(SecurityException::class.java) {
            wrongCipher.decryptText(enc)
        }

        // Flip last character of base64 payload
        val tampered = enc.dropLast(2) + (if (enc[enc.length - 2] == 'A') 'B' else 'A') + enc.last()
        assertThrows(Exception::class.java) {
            cipher.decryptText(tampered)
        }
    }

    @Test
    fun testV2ZlibCompressionRoundTrip() {
        val cipher = E2ECipher(GOLDEN_PSK)
        val largeText = ("⏺ Epoch 12/20 loss=0.1421 acc=0.9850 中文测试\n").repeat(60)
        val encV1 = cipher.encryptText(largeText, compress = false)
        val encV2 = cipher.encryptText(largeText, compress = true)
        assert(encV2.startsWith("v2:"))
        assert(encV2.length < encV1.length / 4)
        assertEquals(largeText, cipher.decryptText(encV2))
    }

    @Test
    fun testExtractLatestReplyThinkTag() {
        val screen = """
            > 帮我分析这个 loss 曲线
            <think>
            内部推理步骤...
            </think>
            训练在第 3 个 epoch 已经收敛，建议把学习率降到 1e-5。
            ─────────────────
            ❯
            ? for shortcuts
        """.trimIndent()
        assertEquals(
            "训练在第 3 个 epoch 已经收敛，建议把学习率降到 1e-5。",
            ReplyExtractor.extractLatestReply(screen)
        )
    }

    @Test
    fun testExtractLatestReplyClaudeBullet() {
        val screen = """
            ❯ 修复一下单测
            ⏺ Read(tests/test_app.py)
              ⎿  Read 42 lines
            ⏺ 已修复断言顺序问题，所有 12 个用例全部通过。
            ───────────────
            ❯
        """.trimIndent()
        assertEquals(
            "已修复断言顺序问题，所有 12 个用例全部通过。",
            ReplyExtractor.extractLatestReply(screen)
        )
    }

    @Test
    fun testExtractLatestReplyCustomRegex() {
        val screen = """
            old text
            === FINAL ===
            这是自定义正则提取的正文
            >
        """.trimIndent()
        assertEquals(
            "这是自定义正则提取的正文",
            ReplyExtractor.extractLatestReply(screen, "=== FINAL ===")
        )
    }
}
