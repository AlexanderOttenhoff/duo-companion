package net.ottenhoff.duocompanion

import android.content.SharedPreferences
import android.net.Uri

/** Where a console's phone bridge listens, and the token its QR code carries (docs/PROTOCOL.md, "Connecting"). */
data class ConsoleAddress(val host: String, val port: Int, val token: String?) {

    val url: String get() = "ws://${if (host.contains(':') && !host.startsWith("[")) "[$host]" else host}:$port/v1"
    val label: String get() = if (port == DEFAULT_PORT) host else "$host:$port"

    fun save(p: SharedPreferences) {
        p.edit().putString("last_host", host).putInt("last_port", port).putString("last_token", token).apply()
    }

    companion object {
        const val DEFAULT_PORT = 8765
        const val SCHEME = "pncompanion"

        /** The QR code's text, `pncompanion://<host>:<port>/v1?k=<token>`; null when it is something else. */
        fun fromQr(text: String): ConsoleAddress? {
            val uri = Uri.parse(text.trim())
            if (uri.scheme?.lowercase() != SCHEME) return null
            val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
            val path = uri.path ?: ""
            if (path.isNotEmpty() && path != "/v1") return null   // another protocol version: not ours to speak
            val port = if (uri.port in 1..65535) uri.port else DEFAULT_PORT
            return ConsoleAddress(host, port, uri.getQueryParameter("k")?.takeIf { it.isNotEmpty() })
        }

        /** A typed address (Advanced): `host`, `host:port`, `[v6]:port`, `ws://host:port/v1` or a pasted QR text. */
        fun fromTyped(text: String, token: String?): ConsoleAddress? {
            val tok = token?.trim()?.takeIf { it.isNotEmpty() }
            val s0 = text.trim()
            if (s0.isEmpty()) return null
            fromQr(s0)?.let { return if (tok != null) it.copy(token = tok) else it }
            val s = s0.removePrefix("ws://").substringBefore('/')
            val host: String
            val port: Int
            when {
                s.startsWith("[") -> {
                    host = s.substringBefore(']') + "]"
                    port = s.substringAfter("]:", "").toIntOrNull() ?: DEFAULT_PORT
                }
                s.count { it == ':' } == 1 -> {
                    host = s.substringBefore(':')
                    port = s.substringAfter(':').toIntOrNull() ?: return null
                }
                else -> { host = s; port = DEFAULT_PORT }
            }
            if (host.isEmpty() || host == "[]" || port !in 1..65535) return null
            return ConsoleAddress(host, port, tok)
        }

        fun load(p: SharedPreferences): ConsoleAddress? {
            val host = p.getString("last_host", null) ?: return null
            return ConsoleAddress(host, p.getInt("last_port", DEFAULT_PORT), p.getString("last_token", null))
        }
    }
}
