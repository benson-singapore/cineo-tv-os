package com.nova.tv

import org.junit.Assert.*
import org.junit.Test

class OrbitArtworkDecoderTest {
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun decryptsCapturedImageBlocks() {
        val ciphertext = hex("4fe897a45e77d7d20e34ac4b0af97d431d7131eaf8c546c959c069b445d7b9c5")
        val expected = hex("ffd8ffdb008400100b0c0e0c0a100e0d0e1211101318281a181616183123251d")
        assertArrayEquals(expected, OrbitArtworkDecoder.decrypt(ciphertext))
        // A partial final cipher block is zero-filled; preceding complete blocks stay intact.
        assertArrayEquals(expected.copyOf(16), OrbitArtworkDecoder.decrypt(ciphertext.copyOf(19)).copyOf(16))
        assertEquals(19, OrbitArtworkDecoder.decrypt(ciphertext.copyOf(19)).size)
    }

    @Test fun limitsCompatibilityToExactImageHosts() {
        assertTrue(OrbitArtworkDecoder.supports("https://pic.drleao.cn/upload/a.jpeg"))
        assertTrue(OrbitArtworkDecoder.supports("https://pic.qnlycc.cn/upload/a.jpeg?auth_key=test"))
        assertFalse(OrbitArtworkDecoder.supports("https://pic.qnlycc.cn.example.org/a.jpeg"))
        assertTrue(OrbitArtworkDecoder.webpFallbacks("https://pic.qnlycc.cn/upload/a.jpeg?auth_key=test").isEmpty())
        assertFalse(OrbitArtworkDecoder.supports("https://pic.drleao.cn.example.org/a.jpeg"))
        assertFalse(OrbitArtworkDecoder.supports("file:///a.jpeg"))
        assertEquals(listOf("https://new2.drleao.cn/upload/a.jpeg.webp"),
            OrbitArtworkDecoder.webpFallbacks("https://pic.drleao.cn/upload/a.jpeg?auth_key=expired"))
        assertTrue(OrbitArtworkDecoder.webpFallbacks("https://example.org/a.jpeg").isEmpty())
        assertTrue(OrbitArtworkDecoder.webpFallbacks("https://pic.drleao.cn/static/a.jpeg").isEmpty())
    }

    @Test fun currentShortDramaCdnSupportsEncryptedOriginalAndWebp() {
        val original = "https://pic.adjykj.com/upload_01/upload/cover.jpeg?auth_key=example"
        val mirror = "https://new2.adjykj.com/upload_01/upload/cover.jpeg.webp"
        assertTrue(OrbitArtworkDecoder.supports(original))
        assertTrue(OrbitArtworkDecoder.supports(mirror))
        assertEquals(listOf(mirror), OrbitArtworkDecoder.webpFallbacks(original))
        assertTrue(OrbitArtworkDecoder.webpFallbacks(mirror).isEmpty())
        assertFalse(OrbitArtworkDecoder.supports("https://pic.adjykj.com.example.org/cover.jpeg"))
        assertTrue(OrbitArtworkDecoder.webpFallbacks("https://pic.adjykj.com@example.org/cover.jpeg").isEmpty())
        assertTrue(OrbitArtworkDecoder.webpFallbacks("https://huangguoai.com/upload/cover.jpeg").isEmpty())
        assertEquals(
            listOf("https://new2.adjykj.com/upload_01/cover.jpeg.webp", "https://new2.drleao.cn/upload_01/cover.jpeg.webp"),
            OrbitArtworkDecoder.webpFallbacks("https://aihuangdou.com/upload_01/cover.jpeg")
        )
    }

    @Test fun ninetyOneDramaCoversAreDecryptedFromTheirCdn() {
        val cover = "https://pic.hfdqcn.cn/yp225/upload-images/02b/up/2026-12-15/a.jpg?auth_key=example"
        assertTrue(OrbitArtworkDecoder.supports(cover))
        assertTrue(OrbitArtworkDecoder.webpFallbacks(cover).isEmpty())
        assertFalse(OrbitArtworkDecoder.supports("https://pic.hfdqcn.cn.example.org/a.jpg"))
    }

    @Test fun decryptionIsAttemptedForAnyHttpsHostButNotWebpMirrors() {
        assertTrue(OrbitArtworkDecoder.canDecrypt("https://pic-rotated-2027.example.net/a/b.jpg?auth_key=x"))
        assertFalse(OrbitArtworkDecoder.canDecrypt("http://pic.example.net/a.jpg"))
        assertFalse(OrbitArtworkDecoder.canDecrypt("https://user@pic.example.net/a.jpg"))
        assertFalse(OrbitArtworkDecoder.canDecrypt("file:///a.jpg"))
        // Webp mirrors remain host-specific; only the decrypt gate was widened.
        assertTrue(OrbitArtworkDecoder.webpFallbacks("https://example.org/a.jpeg").isEmpty())
    }

    @Test fun oldHuangtaoUploadStillUsesLegacyWebpMirror() {
        assertEquals(
            listOf("https://new2.drleao.cn/upload/cover.jpg.webp"),
            OrbitArtworkDecoder.webpFallbacks("https://aihuangdou.com/upload/cover.jpg?auth_key=expired")
        )
    }
}
