package me.phie.tawc.codync

/**
 * Connection configuration for the Codync host.
 *
 * Primary mode targets the local `codync-host` running inside TAWC's Ubuntu
 * rootfs (`127.0.0.1`). Secondary mode targets an external remote host URL.
 */
data class CodyncHostConfig(
    val isLocal: Boolean = true,
    val port: Int = DEFAULT_PORT,
    val remoteBaseUrl: String? = null,
) {
    val baseUrl: String
        get() = if (isLocal) "http://127.0.0.1:$port" else (remoteBaseUrl?.trimEnd('/') ?: "http://127.0.0.1:$port")

    val healthUrl: String
        get() = "$baseUrl/health"

    companion object {
        const val DEFAULT_PORT = 8787
        const val UBUNTU_DATA_DIR = "/root/.codync"
    }
}

enum class CodyncHostStatus {
    STOPPED,
    STARTING,
    HEALTHY,
    ERROR,
}
