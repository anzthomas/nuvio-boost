package com.nuvioboost.core.net

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Ensures cellular Boost sockets only ever reach public internet addresses
 * (never loopback, LAN, link-local, or CGNAT), matching Maglev's `public_ip`.
 */
object PublicAddressFilter {
    fun isPublic(address: InetAddress): Boolean = when (address) {
        is Inet4Address -> isPublicIpv4(address.address)
        is Inet6Address -> {
            val bytes = address.address
            // Check IPv4-mapped IPv6 (::ffff:a.b.c.d)
            val isV4Mapped = (0..9).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                isPublicIpv4(bytes.copyOfRange(12, 16))
            } else {
                isPublicIpv6(address, bytes)
            }
        }
        else -> false
    }

    private fun isPublicIpv4(octets: ByteArray): Boolean {
        val a = octets[0].toInt() and 0xFF
        val b = octets[1].toInt() and 0xFF
        val c = octets[2].toInt() and 0xFF
        return when {
            a == 0 -> false // 0.0.0.0/8 unspecified
            a == 10 -> false // 10.0.0.0/8 RFC1918
            a == 100 && (b and 0xC0) == 64 -> false // 100.64.0.0/10 CGNAT
            a == 127 -> false // 127.0.0.0/8 loopback
            a == 169 && b == 254 -> false // 169.254.0.0/16 link-local
            a == 172 && b in 16..31 -> false // 172.16.0.0/12 RFC1918
            a == 192 && b == 0 && c == 0 -> false // IETF protocol assignments
            a == 192 && b == 0 && c == 2 -> false // TEST-NET-1
            a == 192 && b == 168 -> false // 192.168.0.0/16 RFC1918
            a == 198 && b in 18..19 -> false // benchmarking
            a == 198 && b == 51 && c == 100 -> false // TEST-NET-2
            a == 203 && b == 0 && c == 113 -> false // TEST-NET-3
            a >= 224 -> false // multicast & reserved
            else -> true
        }
    }

    private fun isPublicIpv6(addr: Inet6Address, bytes: ByteArray): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) {
            return false
        }
        val first = bytes[0].toInt() and 0xFF
        // fc00::/7 unique local address
        if ((first and 0xFE) == 0xFC) return false
        return true
    }
}

/**
 * Decides whether a URL should skip mobile Boost to avoid HTTP 403 on IP-bound URLs
 * or account-sharing flags on debrid services (matching Maglev's `skip_host` + `boost_skips`).
 */
object SkipHostRules {
    private val ipLockedDomains = setOf(
        "googlevideo.com",
        "googleusercontent.com",
        "youtube.com",
        "youtu.be",
    )

    private val debridDomains = setOf(
        "real-debrid.com",
        "download.real-debrid.com",
        "alldebrid.com",
        "torbox.app",
        "premiumize.me",
        "offcloud.com",
        "debrid-link.com",
    )

    fun skipReason(
        host: String,
        headers: Map<String, String> = emptyMap(),
        allowAuthenticatedOrDebrid: Boolean = false,
        allowLoopback: Boolean = false,
    ): String? {
        val h = host.trim().trimEnd('.').lowercase()
        if (!allowLoopback && (h == "localhost" || h == "127.0.0.1" || h == "::1")) return "loopback"
        if (ipLockedDomains.any { h == it || h.endsWith(".$it") }) return "ip-locked host"
        if (!allowAuthenticatedOrDebrid) {
            if (debridDomains.any { h == it || h.endsWith(".$it") }) return "debrid host (dual-IP protection)"
            val hasSensitiveHeader = headers.keys.any { k ->
                k.equals("Cookie", ignoreCase = true) || k.equals("Authorization", ignoreCase = true)
            }
            if (hasSensitiveHeader) return "authenticated headers"
        }
        return null
    }
}
