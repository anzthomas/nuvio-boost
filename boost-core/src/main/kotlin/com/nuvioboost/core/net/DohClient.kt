package com.nuvioboost.core.net

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

@Serializable
enum class DohProvider(val wireName: String, val label: String, val endpoint: String?) {
    OFF("off", "Off (System DNS)", null),
    CLOUDFLARE("cloudflare", "Cloudflare (1.1.1.1)", "https://cloudflare-dns.com/dns-query"),
    QUAD9("quad9", "Quad9 (9.9.9.9)", "https://dns.quad9.net:5053/dns-query"),
}

/**
 * Lightweight RFC 8484 JSON DNS-over-HTTPS resolver using OkHttp (no extra dependencies).
 * Falls back transparently to [Dns.SYSTEM] on any error or when [providerProvider] returns [DohProvider.OFF].
 */
class ConfigurableDohDns(
    private val providerProvider: () -> DohProvider,
    private val resolverClient: OkHttpClient = OkHttpClient(),
) : Dns {
    private val json = Json { ignoreUnknownKeys = true }
    private val cache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    override fun lookup(hostname: String): List<InetAddress> {
        val provider = providerProvider()
        val endpoint = provider.endpoint ?: return Dns.SYSTEM.lookup(hostname)
        if (hostname == "127.0.0.1" || hostname == "localhost") return Dns.SYSTEM.lookup(hostname)

        val now = System.currentTimeMillis()
        cache[hostname]?.let { (expiresAt, addrs) ->
            if (now < expiresAt && addrs.isNotEmpty()) return addrs
        }

        val resolved = runCatching { queryDohJson(endpoint, hostname) }.getOrNull()
        if (!resolved.isNullOrEmpty()) {
            cache[hostname] = (now + 120_000L) to resolved
            return resolved
        }
        return Dns.SYSTEM.lookup(hostname)
    }

    private fun queryDohJson(endpoint: String, hostname: String): List<InetAddress> {
        val encodedHost = java.net.URLEncoder.encode(hostname, "UTF-8")
        val url = "$endpoint?name=$encodedHost&type=A"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .build()
        val body = resolverClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        val root = json.parseToJsonElement(body).jsonObject
        val answers = root["Answer"]?.jsonArray ?: return emptyList()
        return answers.mapNotNull { el ->
            val obj = el.jsonObject
            val type = obj["type"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            if (type != 1) return@mapNotNull null // A record
            val ip = obj["data"]?.jsonPrimitive?.content ?: return@mapNotNull null
            runCatching { InetAddress.getByName(ip) }.getOrNull()
        }
    }
}
