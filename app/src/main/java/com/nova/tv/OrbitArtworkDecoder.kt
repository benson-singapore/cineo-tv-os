package com.nova.tv

import java.net.URI
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Matches the site's crypto-image-worker.js; credentials are UTF-8, not hex. */
internal object OrbitArtworkDecoder {
    private val legacyWebpHosts = setOf(
        "pic.drleao.cn", "new.drleao.cn", "image.drleao.cn", "pic.aluxvl.cn", "aihuangdou.com"
    )
    private val currentWebpHosts = setOf(
        "pic.adjykj.com", "new.adjykj.com", "image.adjykj.com", "pic.aluxvl.cn", "aihuangdou.com", "huangguoai.com"
    )
    private val hosts = legacyWebpHosts + currentWebpHosts + setOf(
        "pic.qnlycc.cn", "new2.drleao.cn", "new2.adjykj.com",
        // 91短剧 covers: AES-encrypted JPEG blocks, verified to decrypt to JPEG on 2026-12-15.
        "pic.hfdqcn.cn"
    )

    fun supports(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme in setOf("http", "https") && uri.host?.lowercase() in hosts && uri.userInfo == null
    }.getOrDefault(false)

    /**
     * Decryption is only attempted after a plain decode fails, so a host list is not needed to
     * decide whether an image is encrypted. CDN hostnames rotate; the bytes must still decode to a bitmap.
     */
    fun canDecrypt(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null
    }.getOrDefault(false)

    fun webpFallbacks(url: String): List<String> = runCatching {
        val uri = URI(url)
        val host = uri.host?.lowercase()
        val path = uri.rawPath.orEmpty()
        if (!supports(url) || path.startsWith("/static/") ||
            !Regex("\\.(jpe?g|png|bmp)$", RegexOption.IGNORE_CASE).containsMatchIn(path)
        ) return@runCatching emptyList()
        // The current mirror skips first-party /upload/ files. Older
        // Huangtao links can still use their legacy mirror for these paths.
        val firstPartyUpload = host in setOf("aihuangdou.com", "huangguoai.com") && path.startsWith("/upload/")
        buildList {
            if (host in currentWebpHosts && !firstPartyUpload) add("https://new2.adjykj.com$path.webp")
            if (host in legacyWebpHosts) add("https://new2.drleao.cn$path.webp")
        }
    }.getOrDefault(emptyList())

    fun decrypt(bytes: ByteArray): ByteArray {
        require(bytes.isNotEmpty())
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        // Public page configuration observed 2026-11-11. Recheck if the site rotates it.
        cipher.init(Cipher.DECRYPT_MODE,
            SecretKeySpec("f5d965df75336270".toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec("97b60394abc2fbe1".toByteArray(Charsets.UTF_8)))
        val aligned = bytes.copyOf(((bytes.size + 15) / 16) * 16)
        return cipher.doFinal(aligned).copyOf(bytes.size)
    }
}
