package io.github.funnyhell.daymark.data.cloud

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

/**
 * Everything one device needs to join the user's cloud account: where the server is, which account, the secret
 * token for the server, and the encryption key. The key never leaves the user's devices: the server stores only
 * data encrypted with it. Because the link contains the key, it must only be shown to the user, never logged.
 */
class CloudLink(val server: String, val accountId: String, val token: String, val key: ByteArray) {
    /** The text a user copies to another device. */
    fun toText(): String {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        return "$SCHEME://v1?server=${enc(server)}&id=${enc(accountId)}&token=${enc(token)}&key=${b64.encodeToString(key)}"
    }

    override fun toString() = "CloudLink($server, account ${accountId.take(6)}…)" // never print the token or the key

    companion object {
        const val SCHEME = "daymark-sync"
        const val KEY_BYTES = 32

        /** Parses text produced by [toText]; null when it is anything else. Surrounding spaces and line breaks are ignored. */
        fun parse(text: String): CloudLink? {
            val trimmed = text.trim()
            if (!trimmed.startsWith("$SCHEME://v1?")) return null
            val query = trimmed.substringAfter('?')
            val params = query.split('&').mapNotNull {
                val i = it.indexOf('=')
                if (i <= 0) null else it.substring(0, i) to runCatching { URLDecoder.decode(it.substring(i + 1), "UTF-8") }.getOrNull()
            }.toMap()
            val server = normalizeServer(params["server"] ?: return null) ?: return null
            val id = params["id"]?.takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return null
            val token = params["token"]?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return null
            val key = runCatching { Base64.getUrlDecoder().decode(params["key"] ?: return null) }.getOrNull()
                ?.takeIf { it.size == KEY_BYTES } ?: return null
            return CloudLink(server, id, token, key)
        }

        /**
         * Turns what the user typed into a server base URL (`http[s]://host[:port]`, no path), or null.
         * Without a scheme plain http is assumed: the owner's servers run on http://<public IP>:<port> without a
         * certificate (ADR-045). The token then travels in the clear; the data itself is encrypted either way.
         */
        fun normalizeServer(input: String): String? {
            var text = input.trim()
            if (text.isEmpty() || text.endsWith("://")) return null
            text = text.trimEnd('/')
            if (!text.contains("://")) text = "http://$text"
            val uri = runCatching { URI(text) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase() ?: return null
            if (scheme != "https" && scheme != "http") return null
            if (uri.userInfo != null || !(uri.path.isNullOrEmpty()) || uri.query != null || uri.fragment != null) return null
            val port = if (uri.port == -1) "" else ":${uri.port}"
            val shownHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
            return "$scheme://$shownHost$port"
        }
    }
}
