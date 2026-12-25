package com.nuvioboost.core.companion

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

@Serializable
data class MarketplaceAddon(
    val id: String,
    val name: String,
    val description: String,
    val manifestUrl: String,
    val version: String = "",
    val types: List<String> = emptyList(),
    val resources: List<String> = emptyList(),
    val logoUrl: String? = null,
    val source: String = "stremio-addons.net",
)

data class MarketplaceFetchResult(
    val addons: List<MarketplaceAddon>,
    val sourceUsed: String,
    val error: String? = null,
)

/**
 * Fetches live Stremio/Nuvio addons using the same source chain as
 * `https://nuvio-companion.netlify.app/#market`:
 * 1. `https://stremio-addons.net/api/v0/addons?limit=100&page={page}`
 * 2. `https://api.stremio.com/addonsofficialcollection.json`
 * 3. `https://api9.stremio.io/addonsrepo.json`
 * 4. Curated built-in picks fallback
 */
class MarketplaceClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun fetchAddons(page: Int = 1): MarketplaceFetchResult {
        // 1. Primary live API (same as Nuvio Companion)
        fetchStremioAddonsNet(page)?.let { list ->
            if (list.isNotEmpty()) return MarketplaceFetchResult(list, "stremio-addons.net (live)")
        }

        // 2. Official collection fallback
        fetchCollectionArray("https://api.stremio.com/addonsofficialcollection.json", "stremio official")?.let { list ->
            if (list.isNotEmpty()) return MarketplaceFetchResult(list, "api.stremio.com (official)")
        }

        // 3. Legacy repo fallback
        fetchCollectionArray("https://api9.stremio.io/addonsrepo.json", "stremio legacy")?.let { list ->
            if (list.isNotEmpty()) return MarketplaceFetchResult(list, "api9.stremio.io (legacy)")
        }

        // 4. Built-in curated picks
        return MarketplaceFetchResult(
            addons = CURATED_PICKS,
            sourceUsed = "curated picks (offline fallback)",
            error = "Could not reach live marketplace APIs; showing curated picks.",
        )
    }

    fun filterAddons(
        all: List<MarketplaceAddon>,
        query: String,
        resourceType: String,
    ): List<MarketplaceAddon> {
        val q = query.trim().lowercase()
        val resFilter = resourceType.trim().lowercase()
        return all.filter { addon ->
            val matchesQuery = q.isEmpty() ||
                addon.name.lowercase().contains(q) ||
                addon.description.lowercase().contains(q) ||
                addon.manifestUrl.lowercase().contains(q)
            val matchesType = resFilter.isEmpty() ||
                addon.resources.any { it.equals(resFilter, ignoreCase = true) }
            matchesQuery && matchesType
        }
    }

    private fun fetchStremioAddonsNet(page: Int): List<MarketplaceAddon>? = runCatching {
        val url = "https://stremio-addons.net/api/v0/addons?limit=100&page=$page"
        val req = Request.Builder().url(url).header("User-Agent", "NuvioBoost/0.2").build()
        httpClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return null
            val raw = res.body?.string() ?: return null
            parseStremioAddonsNetJson(raw)
        }
    }.getOrNull()

    fun parseStremioAddonsNetJson(raw: String): List<MarketplaceAddon> {
        val root = json.parseToJsonElement(raw).jsonObject
        val arr = root["addons"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val manifestUrl = obj["manifestUrl"]?.jsonPrimitive?.contentOrNull?.trim()
                ?: obj["transportUrl"]?.jsonPrimitive?.contentOrNull?.trim()
                ?: return@mapNotNull null
            val manifest = obj["manifest"] as? JsonObject ?: return@mapNotNull null
            parseManifestEntry(manifestUrl, manifest, "stremio-addons.net")
        }
    }

    private fun fetchCollectionArray(url: String, source: String): List<MarketplaceAddon>? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", "NuvioBoost/0.2").build()
        httpClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return null
            val raw = res.body?.string() ?: return null
            parseCollectionArrayJson(raw, source)
        }
    }.getOrNull()

    fun parseCollectionArrayJson(raw: String, source: String): List<MarketplaceAddon> {
        val arr = json.parseToJsonElement(raw).jsonArray
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val transportUrl = obj["transportUrl"]?.jsonPrimitive?.contentOrNull?.trim()
                ?: obj["manifestUrl"]?.jsonPrimitive?.contentOrNull?.trim()
                ?: return@mapNotNull null
            val manifest = obj["manifest"] as? JsonObject ?: return@mapNotNull null
            parseManifestEntry(transportUrl, manifest, source)
        }
    }

    private fun parseManifestEntry(
        manifestUrl: String,
        manifest: JsonObject,
        source: String,
    ): MarketplaceAddon? {
        val id = manifest["id"]?.jsonPrimitive?.contentOrNull ?: manifestUrl
        val name = manifest["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: id
        val description = manifest["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val version = manifest["version"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val logo = manifest["logo"]?.jsonPrimitive?.contentOrNull
        val types = (manifest["types"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        val resources = (manifest["resources"] as? JsonArray)?.mapNotNull { r ->
            when (r) {
                is JsonPrimitive -> r.contentOrNull
                is JsonObject -> r["name"]?.jsonPrimitive?.contentOrNull
                else -> null
            }
        }.orEmpty()
        return MarketplaceAddon(
            id = id,
            name = name,
            description = description,
            manifestUrl = NuvioCloudSyncClient.ensureManifestSuffix(manifestUrl),
            version = version,
            types = types,
            resources = resources,
            logoUrl = logo,
            source = source,
        )
    }

    companion object {
        val CURATED_PICKS = listOf(
            MarketplaceAddon(
                id = "com.linvo.cinemeta",
                name = "Cinemeta",
                description = "Official catalog and metadata for movies and series.",
                manifestUrl = "https://v3-cinemeta.strem.io/manifest.json",
                types = listOf("movie", "series"),
                resources = listOf("catalog", "meta"),
                source = "curated",
            ),
            MarketplaceAddon(
                id = "org.stremio.opensubtitlesv3",
                name = "OpenSubtitles v3",
                description = "Subtitles from OpenSubtitles.com in multiple languages.",
                manifestUrl = "https://opensubtitles-v3.strem.io/manifest.json",
                types = listOf("movie", "series"),
                resources = listOf("subtitles"),
                source = "curated",
            ),
            MarketplaceAddon(
                id = "org.stremio.watchhub",
                name = "WatchHub",
                description = "Official streaming availability links.",
                manifestUrl = "https://watchhub.strem.io/manifest.json",
                types = listOf("movie", "series"),
                resources = listOf("stream"),
                source = "curated",
            ),
            MarketplaceAddon(
                id = "org.stremio.publicdomain",
                name = "Public Domain Movies",
                description = "Free legal public domain movies.",
                manifestUrl = "https://publicdomainmovies.info/manifest.json",
                types = listOf("movie"),
                resources = listOf("catalog", "stream"),
                source = "curated",
            ),
        )
    }
}
