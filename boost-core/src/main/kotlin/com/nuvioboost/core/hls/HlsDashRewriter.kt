package com.nuvioboost.core.hls

import java.net.URI

/**
 * Rewrites HLS (`.m3u8`) playlists and DASH (`.mpd`) manifests so every segment,
 * init segment, key, and sub-playlist routes through our local dual-network Boost proxy.
 */
object HlsDashRewriter {
    private val uriAttrRegex = Regex("""URI="([^"]+)"""")
    private val baseUrlRegex = Regex("""<BaseURL>([^<]+)</BaseURL>""")
    private val segmentUrlRegex = Regex("""(media|initialization)="([^"]+)"""")

    /**
     * Rewrite an M3U8 playlist, converting every segment/variant/URI attribute to a proxied URL.
     * Returns both the rewritten playlist text and the ordered list of upstream segment URLs
     * (used to prefetch upcoming segments across Wi-Fi + mobile data).
     */
    fun rewriteM3u8(
        playlist: String,
        baseUrl: String,
        proxyUrlBuilder: (targetUrl: String) -> String,
    ): Pair<String, List<String>> {
        val segments = mutableListOf<String>()
        val out = StringBuilder(playlist.length + 512)
        playlist.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.isEmpty() -> out.append('\n')
                line.startsWith("#") -> {
                    val rewritten = uriAttrRegex.replace(rawLine) { m ->
                        val resolved = resolveUrl(baseUrl, m.groupValues[1])
                        """URI="${proxyUrlBuilder(resolved)}""""
                    }
                    out.append(rewritten).append('\n')
                }
                else -> {
                    val resolved = resolveUrl(baseUrl, line)
                    segments.add(resolved)
                    out.append(proxyUrlBuilder(resolved)).append('\n')
                }
            }
        }
        return out.toString() to segments
    }

    /**
     * Rewrite a DASH MPD manifest's `<BaseURL>` and `media`/`initialization` attributes.
     */
    fun rewriteMpd(
        mpd: String,
        baseUrl: String,
        proxyUrlBuilder: (targetUrl: String) -> String,
    ): String {
        var result = baseUrlRegex.replace(mpd) { m ->
            val raw = m.groupValues[1].trim()
            val resolved = resolveUrl(baseUrl, raw)
            "<BaseURL>${escapeXml(proxyUrlBuilder(resolved))}</BaseURL>"
        }
        result = segmentUrlRegex.replace(result) { m ->
            val attr = m.groupValues[1]
            val raw = m.groupValues[2].trim()
            // Keep DASH templates ($Number$, $Time$, $RepresentationID$) intact as base query prefix.
            if (raw.contains('$')) {
                m.value
            } else {
                val resolved = resolveUrl(baseUrl, raw)
                """$attr="${escapeXml(proxyUrlBuilder(resolved))}""""
            }
        }
        return result
    }

    fun isM3u8(url: String, contentType: String?): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        val ct = contentType?.lowercase().orEmpty()
        return path.endsWith(".m3u8") ||
            ct.contains("mpegurl") ||
            ct.contains("x-mpegurl")
    }

    fun isMpd(url: String, contentType: String?): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        val ct = contentType?.lowercase().orEmpty()
        return path.endsWith(".mpd") || ct.contains("dash+xml")
    }

    fun resolveUrl(baseUrl: String, ref: String): String = try {
        val trimmed = ref.trim()
        when {
            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
            else -> URI(baseUrl).resolve(trimmed).toString()
        }
    } catch (_: Exception) {
        ref
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
