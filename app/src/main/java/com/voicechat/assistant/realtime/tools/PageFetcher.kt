package com.voicechat.assistant.realtime.tools

import java.net.URI

/**
 * Reads a fetched web page as text.
 *
 * The assistant answers current questions on every transport, so it needs the
 * page itself, not only a search snippet: a list ("today's items"), a table or
 * an article is only on the page. A browser engine is out of scope, so this
 * keeps the readable text of the HTML and drops the parts that only exist for
 * the browser: scripts, styles, comments and tags. JSON answers stay JSON, which
 * is what an API URL returns.
 */
object PageFetcher {

    /** Pages are read up to a megabyte and a half before the body is ignored. */
    const val MAX_BYTES = 1_500_000

    /** Text handed to the model per page; enough for a list, short enough for speech. */
    const val MAX_CHARS = 6_000

    private val ALLOWED_SCHEMES = setOf("http", "https")

    /** A tag body that is never part of what a reader sees. */
    private val HIDDEN_TAGS = Regex(
        "(?is)<(script|style|noscript|svg|template|iframe|canvas)\\b[^>]*>.*?</\\1\\s*>",
    )

    private val COMMENTS = Regex("(?s)<!--.*?-->")
    private val LINE_BREAKS = Regex("(?i)<(br|hr)\\s*/?>")
    private val BLOCK_END = Regex("(?i)</(p|div|li|tr|h[1-6]|section|article|header|footer|td|th)>")
    private val TAGS = Regex("<[^>]+>")
    private val SPACE_RUN = Regex("[ \\t\\u00a0]+")
    private val LINE_PADDING = Regex(" ?\\n ?")
    private val BLANK_RUN = Regex("\\n{3,}")
    private val WHITESPACE = Regex("\\s+")

    private val NAMED_ENTITIES = mapOf(
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to " ",
        "ndash" to "–",
        "mdash" to "—",
        "hellip" to "…",
        "rsquo" to "’",
        "lsquo" to "‘",
        "ldquo" to "“",
        "rdquo" to "”",
        "middot" to "·",
        "copy" to "©",
        "reg" to "®",
        "trade" to "™",
        "deg" to "°",
        "eacute" to "é",
        "egrave" to "è",
        "aacute" to "á",
        "oacute" to "ó",
        "uacute" to "ú",
        "ntilde" to "ñ",
    )

    private val ENTITY = Regex("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);")

    /**
     * The URL a tool call may read. Only public http(s) hosts are allowed: a
     * model must never be able to reach the device, its router or a LAN service,
     * whether by name (`localhost`, `.local`, `.internal`) or by a private,
     * loopback or link-local address literal.
     */
    fun resolveUrl(raw: String): String? {
        val trimmed = raw.trim().trim('<', '>', '"', '\'')
        if (trimmed.isEmpty()) return null
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in ALLOWED_SCHEMES) return null
        if (uri.userInfo != null) return null
        val host = uri.host?.lowercase()?.trim('[', ']')?.takeIf { it.isNotBlank() } ?: return null
        if (host == "localhost" || host.endsWith(".localhost")) return null
        if (host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".lan")) return null
        if (isPrivateHost(host)) return null
        return uri.toString()
    }

    /** Loopback, link-local, private and carrier-grade ranges, and single-label LAN names. */
    private fun isPrivateHost(host: String): Boolean {
        if (host.contains(':')) {
            return host == "::" || host == "::1" ||
                host.startsWith("fe80") || host.startsWith("fc") || host.startsWith("fd")
        }
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() != null }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            return a == 0 || a == 10 || a == 127 || a >= 224 ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127)
        }
        // "router" or "printer" is a LAN name; a public host has a dot.
        return !host.contains('.')
    }

    /**
     * Readable text of a body. JSON is kept as JSON (an API answer is facts, not
     * prose); HTML is stripped to its text and clipped at a word boundary.
     */
    fun text(body: String, contentType: String): String {
        val type = contentType.lowercase()
        if (type.contains("json") || body.trimStart().startsWith("{") || body.trimStart().startsWith("[")) {
            return clip(body.replace(WHITESPACE, " ").trim(), MAX_CHARS)
        }
        return clip(htmlToText(body), MAX_CHARS)
    }

    fun htmlToText(html: String): String {
        var text = HIDDEN_TAGS.replace(html, " ")
        text = COMMENTS.replace(text, " ")
        text = LINE_BREAKS.replace(text, "\n")
        text = BLOCK_END.replace(text, "\n")
        text = TAGS.replace(text, " ")
        text = decode(text)
        text = SPACE_RUN.replace(text, " ")
        text = LINE_PADDING.replace(text, "\n")
        text = BLANK_RUN.replace(text, "\n\n")
        return text.trim()
    }

    fun decode(text: String): String = ENTITY.replace(text) { match ->
        val token = match.groupValues[1]
        if (token.startsWith("#")) {
            val code = if (token.startsWith("#x", true)) {
                token.drop(2).toIntOrNull(16)
            } else {
                token.drop(1).toIntOrNull()
            }
            code?.takeIf { it in 1..0x10FFFF }?.let { String(Character.toChars(it)) } ?: match.value
        } else {
            NAMED_ENTITIES[token.lowercase()] ?: match.value
        }
    }

    /** Keeps whole words up to [maxChars] instead of cutting mid-word. */
    fun clip(text: String, maxChars: Int = MAX_CHARS): String {
        if (text.length <= maxChars) return text
        val cut = text.substring(0, maxChars)
        val boundary = cut.lastIndexOf(' ')
        return (if (boundary > maxChars * 2 / 3) cut.substring(0, boundary) else cut).trim()
    }
}
