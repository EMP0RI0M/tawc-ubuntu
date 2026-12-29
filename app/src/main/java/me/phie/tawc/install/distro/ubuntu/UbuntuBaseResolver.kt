package me.phie.tawc.install.distro.ubuntu

import me.phie.tawc.install.BootstrapFormat
import me.phie.tawc.install.BootstrapVerification
import me.phie.tawc.install.MirrorProxy
import me.phie.tawc.install.distro.TarballBootstrap
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Resolves the latest Ubuntu 24.04 LTS minimal (`ubuntu-base`) tarball
 * and its SHA-256 digest from `cdimage.ubuntu.com` `SHA256SUMS`.
 */
internal object UbuntuBaseResolver {
    private const val RELEASE_BASE = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release"
    private val LINE_RE = Regex("""^([0-9a-fA-F]{64})\s+\*?(\S+)$""")

    fun resolve(dpkgArch: String, mirrorProxy: MirrorProxy?): TarballBootstrap {
        val sumsUrl = "$RELEASE_BASE/SHA256SUMS"
        val effectiveSumsUrl = mirrorProxy?.wrap(sumsUrl) ?: sumsUrl
        val body = downloadText(effectiveSumsUrl)

        val suffix = "-base-$dpkgArch.tar.gz"
        val match = body.lineSequence()
            .mapNotNull { line -> LINE_RE.matchEntire(line.trim()) }
            .firstOrNull { m ->
                val filename = m.groupValues[2]
                filename.startsWith("ubuntu-base-24.04") && filename.endsWith(suffix)
            }
            ?: throw IOException("No ubuntu-base 24.04 tarball for $dpkgArch found in $sumsUrl")

        val sha256 = match.groupValues[1].lowercase()
        val filename = match.groupValues[2]
        val tarballUrl = "$RELEASE_BASE/$filename"

        return TarballBootstrap(
            url = tarballUrl,
            format = BootstrapFormat.GZIP,
            stripPrefix = null,
            verification = BootstrapVerification.Sha256(sha256),
        )
    }

    private fun downloadText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("GET $url returned HTTP $code")
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
