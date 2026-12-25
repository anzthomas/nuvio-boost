package com.nuvioboost.core.companion

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
data class NuvioBackendConfig(
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    val anonKey: String = DEFAULT_ANON_KEY,
) {
    val normalizedBaseUrl: String get() = apiBaseUrl.trim().trimEnd('/')

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.nuvio.tv"
        // Public Supabase client anon key used by Nuvio Companion (https://nuvio-companion.netlify.app/).
        // Users can override this in Settings for self-hosted backends.
        const val DEFAULT_ANON_KEY =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJyb2xlIjoiYW5vbiIsImlzcyI6InN1cGFiYXNlIiwiaWF0IjoxNzgxNTIxMzQ2LCJleHAiOjE5MzkyMDEzNDZ9.tmQaj682pwzehpqlgCDMnySOqiUvpgRbrE43T4VJpDI"
    }
}

@Serializable
data class NuvioSession(
    val email: String,
    val accessToken: String,
    val refreshToken: String,
    val userId: String = "",
    val profileId: Int = 1,
    val originClientId: String = "nuvio-boost-${UUID.randomUUID()}",
    val expiresAtEpochSec: Long = 0L,
)

@Serializable
data class NuvioProfileInfo(
    @SerialName("profile_index") val profileIndex: Int,
    val name: String = "Profile",
)

@Serializable
data class NuvioRemoteAddon(
    val url: String,
    val name: String = "",
    val enabled: Boolean = true,
    @SerialName("sort_order") val sortOrder: Int = 0,
)

/**
 * Client for Nuvio's official Cloud Sync backend (Supabase-compatible Auth + PostgREST RPC),
 * matching the exact endpoints and payload shapes used by `nuvio-companion.netlify.app` and
 * `NuvioMedia/NuvioMobile`.
 */
class NuvioCloudSyncClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun signIn(
        config: NuvioBackendConfig,
        email: String,
        password: String,
        originClientId: String = "nuvio-boost-${UUID.randomUUID()}",
    ): NuvioSession {
        val body = buildJsonObject {
            put("email", email.trim())
            put("password", password)
        }.toString().toRequestBody(jsonMedia)

        val req = Request.Builder()
            .url("${config.normalizedBaseUrl}/auth/v1/token?grant_type=password")
            .post(body)
            .header("apikey", config.anonKey)
            .header("X-Client-Info", CLIENT_INFO)
            .build()

        return httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw IOException(parseError(raw, "Sign-in failed (HTTP ${res.code})"))
            parseAuthSession(raw, email.trim(), originClientId)
        }
    }

    fun refreshSession(config: NuvioBackendConfig, session: NuvioSession): NuvioSession {
        val body = buildJsonObject {
            put("refresh_token", session.refreshToken)
        }.toString().toRequestBody(jsonMedia)

        val req = Request.Builder()
            .url("${config.normalizedBaseUrl}/auth/v1/token?grant_type=refresh_token")
            .post(body)
            .header("apikey", config.anonKey)
            .header("X-Client-Info", CLIENT_INFO)
            .build()

        return httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw IOException(parseError(raw, "Session refresh failed (HTTP ${res.code})"))
            parseAuthSession(raw, session.email, session.originClientId).copy(profileId = session.profileId)
        }
    }

    fun signOut(config: NuvioBackendConfig, session: NuvioSession) {
        runCatching {
            val req = Request.Builder()
                .url("${config.normalizedBaseUrl}/auth/v1/logout")
                .post("".toRequestBody(jsonMedia))
                .header("apikey", config.anonKey)
                .header("Authorization", "Bearer ${session.accessToken}")
                .header("X-Client-Info", CLIENT_INFO)
                .build()
            httpClient.newCall(req).execute().close()
        }
    }

    fun pullProfiles(config: NuvioBackendConfig, session: NuvioSession): List<NuvioProfileInfo> {
        val req = Request.Builder()
            .url("${config.normalizedBaseUrl}/rest/v1/rpc/sync_pull_profiles")
            .post("{}".toRequestBody(jsonMedia))
            .header("apikey", config.anonKey)
            .header("Authorization", "Bearer ${session.accessToken}")
            .header("X-Client-Info", CLIENT_INFO)
            .build()

        return httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw IOException(parseError(raw, "Failed to pull profiles (HTTP ${res.code})"))
            val arr = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrElse { return emptyList() }
            arr.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val idx = obj["profile_index"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "Profile $idx"
                NuvioProfileInfo(idx, name)
            }.sortedBy { it.profileIndex }
        }
    }

    fun pullAddons(
        config: NuvioBackendConfig,
        session: NuvioSession,
        profileId: Int = session.profileId,
    ): List<NuvioRemoteAddon> {
        val req = Request.Builder()
            .url("${config.normalizedBaseUrl}/rest/v1/addons?select=url,name,enabled,sort_order&profile_id=eq.$profileId&order=sort_order.asc")
            .get()
            .header("apikey", config.anonKey)
            .header("Authorization", "Bearer ${session.accessToken}")
            .header("X-Client-Info", CLIENT_INFO)
            .build()

        return httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw IOException(parseError(raw, "Failed to pull addons (HTTP ${res.code})"))
            val arr = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrElse { return emptyList() }
            arr.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                NuvioRemoteAddon(
                    url = ensureManifestSuffix(url),
                    name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    enabled = obj["enabled"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true,
                    sortOrder = obj["sort_order"]?.jsonPrimitive?.intOrNull ?: 0,
                )
            }
        }
    }

    fun pushAddons(
        config: NuvioBackendConfig,
        session: NuvioSession,
        addons: List<NuvioRemoteAddon>,
        profileId: Int = session.profileId,
    ) {
        val normalized = addons
            .distinctBy { ensureManifestSuffix(it.url) }
            .mapIndexed { index, addon ->
                NuvioRemoteAddon(
                    url = ensureManifestSuffix(addon.url),
                    name = addon.name,
                    enabled = addon.enabled,
                    sortOrder = index,
                )
            }
        val payload = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_addons", json.encodeToJsonElement(normalized))
            put("p_origin_client_id", session.originClientId)
        }.toString().toRequestBody(jsonMedia)

        val req = Request.Builder()
            .url("${config.normalizedBaseUrl}/rest/v1/rpc/sync_push_addons")
            .post(payload)
            .header("apikey", config.anonKey)
            .header("Authorization", "Bearer ${session.accessToken}")
            .header("X-Client-Info", CLIENT_INFO)
            .build()

        httpClient.newCall(req).execute().use { res ->
            if (res.code != 204 && !res.isSuccessful) {
                val raw = res.body?.string().orEmpty()
                throw IOException(parseError(raw, "Failed to push addons (HTTP ${res.code})"))
            }
        }
    }

    private fun parseAuthSession(raw: String, fallbackEmail: String, originClientId: String): NuvioSession {
        val obj = json.parseToJsonElement(raw).jsonObject
        val access = obj["access_token"]?.jsonPrimitive?.contentOrNull
            ?: throw IOException("Missing access_token in auth response")
        val refresh = obj["refresh_token"]?.jsonPrimitive?.contentOrNull
            ?: throw IOException("Missing refresh_token in auth response")
        val expiresIn = obj["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
        val user = obj["user"] as? JsonObject
        val email = user?.get("email")?.jsonPrimitive?.contentOrNull ?: fallbackEmail
        val userId = user?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty()
        return NuvioSession(
            email = email,
            accessToken = access,
            refreshToken = refresh,
            userId = userId,
            originClientId = originClientId,
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + expiresIn,
        )
    }

    private fun parseError(raw: String, fallback: String): String {
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return fallback
        return obj["error_description"]?.jsonPrimitive?.contentOrNull
            ?: obj["msg"]?.jsonPrimitive?.contentOrNull
            ?: obj["message"]?.jsonPrimitive?.contentOrNull
            ?: fallback
    }

    companion object {
        private const val CLIENT_INFO = "nuvio-boost-android/0.2"

        fun ensureManifestSuffix(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            val schemeNormalized = when {
                trimmed.startsWith("stremio://", true) -> "https://${trimmed.removePrefix("stremio://")}"
                trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
                else -> "https://$trimmed"
            }.substringBefore("#")
            val query = schemeNormalized.substringAfter("?", "")
            val path = schemeNormalized.substringBefore("?").trimEnd('/')
            val withManifest = if (path.endsWith("/manifest.json")) path else "$path/manifest.json"
            return if (query.isEmpty()) withManifest else "$withManifest?$query"
        }

        fun isLocalBoostUrl(url: String): Boolean {
            val lower = url.trim().lowercase()
            return lower.startsWith("http://127.0.0.1:") || lower.startsWith("http://localhost:")
        }
    }
}
