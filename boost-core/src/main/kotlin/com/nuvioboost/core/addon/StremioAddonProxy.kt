package com.nuvioboost.core.addon

import com.nuvioboost.core.net.SkipHostRules
import com.nuvioboost.core.policy.BoostPrefs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Base64

@Serializable
data class UpstreamAddon(
    val id: String,
    val name: String,
    val manifestUrl: String,
    val enabled: Boolean = true,
)

/**
 * Stremio/Nuvio-compatible addon aggregator and URL rewriter.
 *
 * Fans out `/stream/{type}/{id}.json` (plus optional `/catalog`, `/meta`, `/subtitles`)
 * across all enabled upstream addons and rewrites:
 * - Direct HTTP/HTTPS/HLS/DASH URLs -> `http://127.0.0.1:<port>/boost?...`
 * - Torrent / Magnet `infoHash` streams -> `http://127.0.0.1:<port>/torrent?...`
 */
class StremioAddonProxy(
    private val httpClient: OkHttpClient,
    private val upstreamProvider: () -> List<UpstreamAddon>,
    private val prefsProvider: () -> BoostPrefs,
    private val baseUrlProvider: () -> String,
    private val sessionTokenProvider: () -> String,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun buildManifestJson(): String {
        val prefs = prefsProvider()
        val upstreams = upstreamProvider().filter { it.enabled }
        val manifest = buildJsonObject {
            put("id", "com.nuvioboost.addon")
            put("version", "0.1.0")
            put("name", "Nuvio Boost (Wi-Fi + Mobile)")
            put(
                "description",
                "Boosts HTTP, HLS, DASH, and Torrent/Magnet streams across Wi-Fi + mobile data (${upstreams.size} upstream addon(s), port ${prefs.proxyPort}).",
            )
            put(
                "resources",
                buildJsonArray {
                    add(JsonPrimitive("stream"))
                    add(JsonPrimitive("subtitles"))
                },
            )
            put(
                "types",
                buildJsonArray {
                    add(JsonPrimitive("movie"))
                    add(JsonPrimitive("series"))
                    add(JsonPrimitive("anime"))
                    add(JsonPrimitive("tv"))
                },
            )
            put("catalogs", buildJsonArray {})
            put(
                "behaviorHints",
                buildJsonObject {
                    put("configurable", false)
                    put("configurationRequired", false)
                },
            )
        }
        return manifest.toString()
    }

    fun fetchAndRewriteStreams(type: String, id: String): String {
        val upstreams = upstreamProvider().filter { it.enabled }
        val allStreams = mutableListOf<JsonElement>()
        val prefs = prefsProvider()
        val baseUrl = baseUrlProvider()
        val token = sessionTokenProvider()

        upstreams.forEach { addon ->
            val targetUrl = buildResourceUrl(addon.manifestUrl, "stream", type, id)
            val responseJson = fetchUpstreamJson(targetUrl) ?: return@forEach
            val streams = (responseJson["streams"] as? JsonArray) ?: return@forEach
            streams.forEach { elem ->
                val obj = elem as? JsonObject ?: return@forEach
                val rewritten = rewriteStreamObject(obj, addon.name, prefs, baseUrl, token)
                allStreams.add(rewritten)
            }
        }

        return buildJsonObject {
            put("streams", JsonArray(allStreams))
        }.toString()
    }

    fun proxyPassthrough(resource: String, type: String, id: String): String {
        val upstreams = upstreamProvider().filter { it.enabled }
        val key = when (resource) {
            "subtitles" -> "subtitles"
            "catalog" -> "metas"
            else -> return "{}"
        }
        val merged = mutableListOf<JsonElement>()
        upstreams.forEach { addon ->
            val url = buildResourceUrl(addon.manifestUrl, resource, type, id)
            val resp = fetchUpstreamJson(url) ?: return@forEach
            (resp[key] as? JsonArray)?.forEach { merged.add(it) }
        }
        return buildJsonObject { put(key, JsonArray(merged)) }.toString()
    }

    fun rewriteStreamObject(
        obj: JsonObject,
        addonName: String,
        prefs: BoostPrefs,
        baseUrl: String,
        token: String,
    ): JsonObject {
        val rawUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val infoHash = obj["infoHash"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val fileIdx = obj["fileIdx"]?.jsonPrimitive?.intOrNull
        val headers = extractHeaders(obj)
        val rawName = obj["name"]?.jsonPrimitive?.contentOrNull ?: addonName
        val rawTitle = obj["title"]?.jsonPrimitive?.contentOrNull ?: obj["description"]?.jsonPrimitive?.contentOrNull ?: ""

        // Case 1: Magnet URL or Stremio infoHash torrent stream
        if (infoHash != null || (rawUrl != null && rawUrl.startsWith("magnet:", ignoreCase = true))) {
            val trackers = mutableListOf<String>()
            val webSeeds = mutableListOf<String>()
            (obj["sources"] as? JsonArray)?.forEach { src ->
                val s = src.jsonPrimitive.contentOrNull ?: return@forEach
                when {
                    s.startsWith("tracker:", ignoreCase = true) -> trackers.add(s.removePrefix("tracker:"))
                    s.startsWith("url-list:", ignoreCase = true) -> webSeeds.add(s.removePrefix("url-list:"))
                }
            }
            val torrentUrl = if (infoHash != null) {
                buildTorrentProxyUrl(baseUrl, token, infoHash, fileIdx, trackers, webSeeds)
            } else {
                "$baseUrl/torrent?token=${enc(token)}&magnet=${enc(rawUrl!!)}"
            }
            return copyWithOverride(
                original = obj,
                newUrl = torrentUrl,
                newName = "⚡ Boost · $rawName",
                newTitle = if (rawTitle.isNotBlank()) "$rawTitle\n[P2P Wi-Fi + Mobile Boost]" else "[P2P Wi-Fi + Mobile Boost]",
                stripInfoHash = true,
            )
        }

        // Case 2: Direct HTTP/HTTPS stream (MP4/MKV/M3U8/MPD)
        if (rawUrl != null && (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true))) {
            val host = rawUrl.toHttpUrlOrNull()?.host ?: ""
            val skipReason = SkipHostRules.skipReason(host, headers, prefs.allowAuthenticatedOrDebrid)
            val badge = if (skipReason == null) "⚡ Boost" else "Wi-Fi Only ($skipReason)"
            val proxiedUrl = buildHttpProxyUrl(baseUrl, token, rawUrl, headers)
            return copyWithOverride(
                original = obj,
                newUrl = proxiedUrl,
                newName = "$badge · $rawName",
                newTitle = rawTitle,
                stripInfoHash = false,
            )
        }

        return obj
    }

    fun buildHttpProxyUrl(
        baseUrl: String,
        token: String,
        targetUrl: String,
        headers: Map<String, String> = emptyMap(),
    ): String = buildString {
        append(baseUrl).append("/boost?token=").append(enc(token))
        append("&url=").append(enc(targetUrl))
        if (headers.isNotEmpty()) {
            val hJson = buildJsonObject {
                headers.forEach { (k, v) -> put(k, v) }
            }.toString()
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(hJson.toByteArray(Charsets.UTF_8))
            append("&h=").append(enc(encoded))
        }
    }

    fun buildTorrentProxyUrl(
        baseUrl: String,
        token: String,
        infoHash: String,
        fileIdx: Int? = null,
        trackers: List<String> = emptyList(),
        webSeeds: List<String> = emptyList(),
    ): String = buildString {
        append(baseUrl).append("/torrent?token=").append(enc(token))
        append("&ih=").append(enc(infoHash))
        if (fileIdx != null) append("&file=").append(fileIdx)
        trackers.take(12).forEach { append("&tr=").append(enc(it)) }
        webSeeds.take(6).forEach { append("&ws=").append(enc(it)) }
    }

    private fun copyWithOverride(
        original: JsonObject,
        newUrl: String,
        newName: String,
        newTitle: String,
        stripInfoHash: Boolean,
    ): JsonObject = buildJsonObject {
        original.forEach { (k, v) ->
            when {
                k == "url" || k == "name" || k == "title" -> Unit
                stripInfoHash && (k == "infoHash" || k == "fileIdx" || k == "sources") -> Unit
                k == "behaviorHints" && v is JsonObject -> {
                    // Remove proxyHeaders stripping conflict and mark direct local stream
                    put(k, v)
                }
                else -> put(k, v)
            }
        }
        put("url", newUrl)
        put("name", newName)
        if (newTitle.isNotBlank()) put("title", newTitle)
    }

    private fun extractHeaders(obj: JsonObject): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val hints = obj["behaviorHints"] as? JsonObject ?: return result
        val proxyHeaders = hints["proxyHeaders"] as? JsonObject ?: return result
        val requestHeaders = proxyHeaders["request"] as? JsonObject ?: return result
        requestHeaders.forEach { (k, v) ->
            v.jsonPrimitive.contentOrNull?.let { result[k] = it }
        }
        return result
    }

    private fun fetchUpstreamJson(url: String): JsonObject? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", "NuvioBoost/0.1").build()
        httpClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return null
            val text = res.body?.string() ?: return null
            json.parseToJsonElement(text).jsonObject
        }
    }.getOrNull()

    private fun buildResourceUrl(manifestUrl: String, resource: String, type: String, id: String): String {
        val cleanBase = manifestUrl.substringBefore("?").removeSuffix("/manifest.json").trimEnd('/')
        val query = manifestUrl.substringAfter("?", "").takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
        val encodedId = enc(id).replace("+", "%20")
        return "$cleanBase/$resource/$type/$encodedId.json$query"
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
