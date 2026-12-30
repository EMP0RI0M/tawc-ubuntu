package me.phie.tawc.codync

import me.phie.tawc.install.util.HostArch
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Downloads and verifies the prebuilt `codync-host` Linux binary from
 * `leepokai/Codync` GitHub Releases matching the device's ABI, and installs
 * it into `<rootfs>/usr/local/bin/codync-host`.
 */
internal object CodyncHostInstaller {
    private const val RELEASE_BASE = "https://github.com/leepokai/Codync/releases/latest/download"
    private val SHA_RE = Regex("""^([0-9a-fA-F]{64})\b""")

    fun ensureInstalled(rootfs: String, log: (String) -> Unit) {
        val target = File(rootfs, "usr/local/bin/codync-host")
        if (target.isFile && target.canExecute()) {
            return
        }

        val arch = when (val abi = HostArch.primaryAbi()) {
            "arm64-v8a" -> "arm64"
            "x86_64" -> "x86_64"
            else -> throw IOException("Unsupported ABI for codync-host: $abi")
        }

        val assetName = "codync-host-linux-$arch.tar.gz"
        val tarballUrl = "$RELEASE_BASE/$assetName"
        val shaUrl = "$tarballUrl.sha256"

        log("[codync-host] fetching checksum $shaUrl")
        val shaText = downloadText(shaUrl).trim()
        val expectedSha = SHA_RE.find(shaText)?.groupValues?.get(1)?.lowercase()
            ?: throw IOException("Invalid SHA-256 file from $shaUrl")

        val tmpFile = File.createTempFile("codync-host-", ".tar.gz")
        try {
            log("[codync-host] downloading $tarballUrl")
            val actualSha = downloadAndHash(tarballUrl, tmpFile)
            if (actualSha != expectedSha) {
                throw IOException("SHA-256 mismatch for $assetName: expected=$expectedSha actual=$actualSha")
            }
            log("[codync-host] verified sha256=$actualSha")

            target.parentFile?.mkdirs()
            extractBinary(tmpFile, target)
            target.setExecutable(true, false)
            log("[codync-host] installed at ${target.absolutePath}")
        } finally {
            tmpFile.delete()
        }
    }

    private fun extractBinary(tarGz: File, dest: File) {
        TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(FileInputStream(tarGz)))).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                if (!entry.isDirectory && entry.name.substringAfterLast('/') == "codync-host") {
                    FileOutputStream(dest).use { out -> tar.copyTo(out) }
                    return
                }
            }
        }
        throw IOException("Archive did not contain codync-host binary")
    }

    private fun downloadText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("GET $url returned HTTP $code")
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadAndHash(url: String, dest: File): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 120_000
            instanceFollowRedirects = true
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("GET $url returned HTTP $code")
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            conn.disconnect()
        }
    }
}
