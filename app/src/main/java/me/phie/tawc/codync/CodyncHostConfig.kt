package me.phie.tawc.codync

import android.content.Context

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

    fun save(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_IS_LOCAL, isLocal)
            .putInt(KEY_PORT, port)
            .putString(KEY_REMOTE_URL, remoteBaseUrl)
            .apply()
    }

    companion object {
        const val DEFAULT_PORT = 8787
        const val UBUNTU_DATA_DIR = "/root/.codync"
        private const val PREFS_NAME = "tawc-codync-host"
        private const val KEY_IS_LOCAL = "is_local"
        private const val KEY_PORT = "port"
        private const val KEY_REMOTE_URL = "remote_url"

        fun load(context: Context): CodyncHostConfig {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return CodyncHostConfig(
                isLocal = prefs.getBoolean(KEY_IS_LOCAL, true),
                port = prefs.getInt(KEY_PORT, DEFAULT_PORT),
                remoteBaseUrl = prefs.getString(KEY_REMOTE_URL, null),
            )
        }
    }
}

enum class CodyncHostStatus {
    STOPPED,
    STARTING,
    HEALTHY,
    ERROR,
}
