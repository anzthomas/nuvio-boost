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
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Serializable
data class UpstreamAddon(
    val id: String,
    val name: String,
    val manifestUrl: String,
    val enabled: Boolean = true,
    /** Discovered manifest resources (e.g. "stream", "catalog", "meta", "subtitles"). */
    val resources: List<String> = emptyList(),
) {
    val providesStreams: Boolean
        get() = resources.isEmpty() || resources.any { it.equals("stream", ignoreCase = true) }
}

data class AddonManifestProbe(
    val ok: Boolean,
    val name: String? = null,
    val resources: List<String> = emptyList(),
    val error: String? = null,
)

data class AddonHealthStatus(
    val manifestUrl: String,
    val ok: Boolean,
    val statusCode: Int? = null,
    val message: String,
    val lastCheckedMs: Long = System.currentTimeMillis(),
)

/**
 * Stremio/Nuvio-compatible addon aggregator and URL rewriter.
 *
 * Optimizations for fast stream discovery and clean inline ExoPlayer playback:
 * - Parallel fan-out with tight timeouts (5s connect / 8s read / 8s overall deadline).
 * - Warm OkHttp connection pool + 60s in-memory stream response cache.
 * - Strips `externalUrl`, `notWebReady`, and `proxyHeaders` (already forwarded inside `&h=`)
 *   and appends filename extensions to proxy paths (`/boost/video.mp4?...`, `/boost/master.m3u8?...`)
 *   so Nuvio's built-in ExoPlayer plays inline without popping up an external chooser.
 */
class StremioAddonProxy(
    private val httpClient: OkHttpClient,
    private val upstreamProvider: () -> List<UpstreamAddon>,
    private val prefsProvider: () -> BoostPrefs,
    private val baseUrlProvider: () -> String,
    private val sessionTokenProvider: () -> String,
) : Closeable {
    private val json = Json { ignoreUnknownKeys = true }
    private val fanoutClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(9, TimeUnit.SECONDS)
            .build()
    }
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "nuvio-boost-addon").apply { isDaemon = true }
    }
    private val healthMap = ConcurrentHashMap<String, AddonHealthStatus>()

    private data class CachedResponse(val body: String, val expiresAtMs: Long)
    private val streamCache = ConcurrentHashMap<String, CachedResponse>()

    fun getHealthStatuses(): Map<String, AddonHealthStatus> = healthMap.toMap()

    fun clearStreamCache() {
        streamCache.clear()
    }

    fun probeManifest(manifestUrl: String): AddonManifestProbe {
        val normalized = normalizeManifestUrl(manifestUrl)
        return try {
            val req = Request.Builder()
                .url(normalized)
                .header("User-Agent", USER_AGENT)
                .build()
            fanoutClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    val msg = "HTTP ${res.code}"
                    healthMap[normalized] = AddonHealthStatus(normalized, false, res.code, msg)
                    return AddonManifestProbe(ok = false, error = msg)
                }
                val text = res.body?.string().orEmpty()
                val obj = json.parseToJsonElement(text).jsonObject
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val resources = (obj["resources"] as? JsonArray)?.mapNotNull { r ->
                    when (r) {
                        is JsonPrimitive -> r.contentOrNull
                        is JsonObject -> r["name"]?.jsonPrimitive?.contentOrNull
                        else -> null
                    }
                }.orEmpty()
                healthMap[normalized] = AddonHealthStatus(
                    manifestUrl = normalized,
                    ok = true,
                    statusCode = res.code,
                    message = if (resources.isEmpty()) "OK" else "OK (${resources.joinToString(", ")})",
                )
                AddonManifestProbe(ok = true, name = name, resources = resources)
            }
        } catch (e: Exception) {
            val msg = e.message ?: e::class.java.simpleName
            healthMap[normalized] = AddonHealthStatus(normalized, false, null, msg)
            AddonManifestProbe(ok = false, error = msg)
        }
    }

    fun buildManifestJson(): String {
        val prefs = prefsProvider()
        val upstreams = upstreamProvider().filter { it.enabled }
        val resources = linkedSetOf("stream", "subtitles")
        upstreams.forEach { addon ->
            addon.resources.forEach { r ->
                if (r in SUPPORTED_RESOURCES) resources.add(r)
            }
        }
        val manifest = buildJsonObject {
            put("id", "com.nuvioboost.addon")
            put("version", "0.6.4")
            put("name", "Nuvio Boost (Wi-Fi + Mobile)")
            put(
                "description",
                "Boosts HTTP, HLS, DASH, and Torrent/Magnet streams across Wi-Fi + mobile data (${upstreams.size} upstream addon(s), port ${prefs.proxyPort}).",
            )
            put("resources", buildJsonArray { resources.forEach { add(JsonPrimitive(it)) } })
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
        val upstreams = upstreamProvider().filter { it.enabled && it.providesStreams }
        if (upstreams.isEmpty()) {
            return EMPTY_STREAMS_JSON
        }

        val prefs = prefsProvider()
        val baseUrl = baseUrlProvider()
        val token = sessionTokenProvider()
        val cacheKey = "$type|$id|${prefs.enabled}|${prefs.allowAuthenticatedOrDebrid}|${upstreams.joinToString(",") { it.manifestUrl }}"
        val now = System.currentTimeMillis()
        streamCache[cacheKey]?.takeIf { it.expiresAtMs > now }?.let { return it.body }

        val tasks = upstreams.map { addon ->
            Callable<List<JsonElement>> {
                val targetUrl = buildResourceUrl(addon.manifestUrl, "stream", type, id)
                val responseJson = fetchUpstreamJson(addon.manifestUrl, targetUrl) ?: return@Callable emptyList()
                val streams = (responseJson["streams"] as? JsonArray) ?: return@Callable emptyList()
                healthMap[addon.manifestUrl] = AddonHealthStatus(
                    manifestUrl = addon.manifestUrl,
                    ok = true,
                    statusCode = 200,
                    message = "OK · ${streams.size} stream(s)",
                )
                streams.mapNotNull { elem ->
                    val obj = elem as? JsonObject ?: return@mapNotNull null
                    rewriteStreamObject(obj, addon.name, prefs, baseUrl, token)
                }
            }
        }

        val allStreams = mutableListOf<JsonElement>()
        val futures = runCatching { executor.invokeAll(tasks, FANOUT_DEADLINE_SECONDS, TimeUnit.SECONDS) }
            .getOrElse { emptyList() }
        futures.forEach { future ->
            if (!future.isCancelled) {
                runCatching { allStreams.addAll(future.get()) }
            }
        }

        val body = buildJsonObject { put("streams", JsonArray(allStreams)) }.toString()
        if (allStreams.isNotEmpty()) {
            if (streamCache.size > 64) streamCache.entries.removeIf { it.value.expiresAtMs <= now }
            streamCache[cacheKey] = CachedResponse(body, now + STREAM_CACHE_TTL_MS)
        }
        return body
    }

    fun proxyPassthrough(resource: String, type: String, id: String, extraPath: String? = null): String {
        val upstreams = upstreamProvider().filter { addon ->
            addon.enabled && (addon.resources.isEmpty() || addon.resources.any { it.equals(resource, ignoreCase = true) })
        }
        val key = when (resource) {
            "subtitles" -> "subtitles"
            "catalog" -> "metas"
            "meta" -> "meta"
            else -> return "{}"
        }
        if (resource == "meta") {
            upstreams.forEach { addon ->
                val url = buildResourceUrl(addon.manifestUrl, resource, type, id, extraPath)
                val resp = fetchUpstreamJson(addon.manifestUrl, url)
                if (resp != null && resp.containsKey("meta")) return resp.toString()
            }
            return "{}"
        }
        val tasks = upstreams.map { addon ->
            Callable<List<JsonElement>> {
                val url = buildResourceUrl(addon.manifestUrl, resource, type, id, extraPath)
                val resp = fetchUpstreamJson(addon.manifestUrl, url) ?: return@Callable emptyList()
                (resp[key] as? JsonArray)?.toList().orEmpty()
            }
        }
        val merged = mutableListOf<JsonElement>()
        val futures = runCatching { executor.invokeAll(tasks, FANOUT_DEADLINE_SECONDS, TimeUnit.SECONDS) }
            .getOrElse { emptyList() }
        futures.forEach { f ->
            if (!f.isCancelled) runCatching { merged.addAll(f.get()) }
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
        val rawTitle = obj["title"]?.jsonPrimitive?.contentOrNull
            ?: obj["description"]?.jsonPrimitive?.contentOrNull
            ?: ""
        val hintFilename = (obj["behaviorHints"] as? JsonObject)?.get("filename")?.jsonPrimitive?.contentOrNull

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
            val fileSlug = sanitizeSlug(hintFilename ?: "video.mkv")
            val torrentUrl = if (infoHash != null) {
                buildTorrentProxyUrl(baseUrl, token, infoHash, fileIdx, trackers, webSeeds, fileSlug)
            } else {
                "$baseUrl/torrent/$fileSlug?token=${enc(token)}&magnet=${enc(rawUrl!!)}"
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
            val fileSlug = guessStreamSlug(rawUrl, hintFilename)
            val proxiedUrl = buildHttpProxyUrl(baseUrl, token, rawUrl, headers, fileSlug)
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
        fileSlug: String = guessStreamSlug(targetUrl, null),
    ): String = buildString {
        append(baseUrl).append("/boost/").append(fileSlug)
        append("?token=").append(enc(token))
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
        fileSlug: String = "video.mkv",
    ): String = buildString {
        append(baseUrl).append("/torrent/").append(fileSlug)
        append("?token=").append(enc(token))
        append("&ih=").append(enc(infoHash))
        if (fileIdx != null) append("&file=").append(fileIdx)
        trackers.take(12).forEach { append("&tr=").append(enc(it)) }
        webSeeds.take(6).forEach { append("&ws=").append(enc(it)) }
    }

    /**
     * Build ExoPlayer-friendly stream JSON:
     * - Removes `externalUrl` so Nuvio doesn't launch the Android chooser.
     * - Strips `proxyHeaders` & sets `notWebReady = false` because our local proxy already attaches
     *   all upstream request headers via `&h=`.
     */
    private fun copyWithOverride(
        original: JsonObject,
        newUrl: String,
        newName: String,
        newTitle: String,
        stripInfoHash: Boolean,
    ): JsonObject = buildJsonObject {
        original.forEach { (k, v) ->
            when {
                k == "url" || k == "name" || k == "title" || k == "externalUrl" -> Unit
                stripInfoHash && (k == "infoHash" || k == "fileIdx" || k == "sources") -> Unit
                k == "behaviorHints" && v is JsonObject -> {
                    put(
                        "behaviorHints",
                        buildJsonObject {
                            v.forEach { (hk, hv) ->
                                when (hk) {
                                    "notWebReady" -> put("notWebReady", false)
                                    "proxyHeaders" -> Unit // already forwarded via &h=
                                    else -> put(hk, hv)
                                }
                            }
                        },
                    )
                }
                else -> put(k, v)
            }
        }
        if (!original.containsKey("behaviorHints")) {
            put("behaviorHints", buildJsonObject { put("notWebReady", false) })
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

    private fun fetchUpstreamJson(manifestUrl: String, url: String): JsonObject? = try {
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        fanoutClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) {
                healthMap[manifestUrl] = AddonHealthStatus(manifestUrl, false, res.code, "HTTP ${res.code}")
                return null
            }
            val text = res.body?.string() ?: return null
            json.parseToJsonElement(text).jsonObject
        }
    } catch (e: Exception) {
        healthMap[manifestUrl] = AddonHealthStatus(manifestUrl, false, null, e.message ?: "Request failed")
        null
    }

    fun buildResourceUrl(
        manifestUrl: String,
        resource: String,
        type: String,
        id: String,
        extraPath: String? = null,
    ): String {
        val cleanBase = manifestUrl.substringBefore("?").removeSuffix("/manifest.json").trimEnd('/')
        val query = manifestUrl.substringAfter("?", "").takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
        val encodedId = enc(id).replace("+", "%20")
        return if (extraPath.isNullOrBlank()) {
            "$cleanBase/$resource/$type/$encodedId.json$query"
        } else {
            "$cleanBase/$resource/$type/$encodedId/$extraPath.json$query"
        }
    }

    private fun guessStreamSlug(url: String, hintFilename: String?): String {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        val ext = cleanPath.substringAfterLast('.', "").lowercase()
        val candidate = when {
            ext in KNOWN_MEDIA_EXTS -> "stream.$ext"
            !hintFilename.isNullOrBlank() && hintFilename.contains('.') -> sanitizeSlug(hintFilename)
            else -> "stream.mp4"
        }
        return candidate
    }

    private fun sanitizeSlug(name: String): String {
        val safe = name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
        return safe.ifBlank { "stream.mp4" }
    }

    private fun normalizeManifestUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val scheme = when {
            trimmed.startsWith("stremio://", true) -> "https://${trimmed.removePrefix("stremio://")}"
            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
            else -> "https://$trimmed"
        }.substringBefore("#")
        val query = scheme.substringAfter("?", "")
        val path = scheme.substringBefore("?").trimEnd('/')
        val withSuffix = if (path.endsWith("/manifest.json")) path else "$path/manifest.json"
        return if (query.isEmpty()) withSuffix else "$withSuffix?$query"
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    override fun close() {
        streamCache.clear()
        executor.shutdownNow()
    }

    companion object {
        private const val USER_AGENT = "NuvioMobile"
        private const val FANOUT_DEADLINE_SECONDS = 8L
        private const val STREAM_CACHE_TTL_MS = 60_000L
        private const val EMPTY_STREAMS_JSON = """{"streams":[]}"""
        private val SUPPORTED_RESOURCES = setOf("stream", "subtitles", "catalog", "meta")
        private val KNOWN_MEDIA_EXTS = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "m3u8", "mpd")
    }
}
