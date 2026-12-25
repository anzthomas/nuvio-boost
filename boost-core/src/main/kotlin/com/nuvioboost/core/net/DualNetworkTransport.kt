package com.nuvioboost.core.net

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Abstraction for opening TCP connections specifically over Wi-Fi (default) or cellular.
 *
 * On Android, the cellular provider wraps `android.net.Network.socketFactory` and
 * `android.net.Network.getAllByName(host)` so DNS and packets both travel over mobile data.
 * On JVM tests, callers can supply loopback test sockets directly.
 */
interface DualNetworkProvider {
    /** True when Boost Mode is enabled AND cellular is currently permitted & bound. */
    fun isMobileBoostActive(): Boolean

    /** Open a raw TCP socket over the default (Wi-Fi) network. */
    @Throws(IOException::class)
    fun openWifiSocket(host: String, port: Int, connectTimeoutMs: Int): Socket

    /**
     * Open a raw TCP socket bound to the cellular network, registered with [SocketCancelRegistry].
     * Returns the connected socket plus its [SocketCancelRegistry.Ticket].
     */
    @Throws(IOException::class)
    fun openMobileSocket(
        host: String,
        port: Int,
        connectTimeoutMs: Int,
        usage: RelayUse,
    ): Pair<Socket, SocketCancelRegistry.Ticket>

    /** True when an incoming accepted socket arrived on the cellular network mark (must reject for torrents). */
    fun isIncomingOnMobile(socket: Socket): Boolean = false

    /** Default OkHttpClient routed over Wi-Fi. */
    val wifiHttpClient: OkHttpClient

    /** Cellular OkHttpClient routed via the bound mobile network (or null if unavailable). */
    fun mobileHttpClientOrNull(): OkHttpClient?

    /** Address filter (public IPs only on device; relaxed in JVM loopback tests). */
    fun isAllowedMobileAddress(addr: InetAddress): Boolean = PublicAddressFilter.isPublic(addr)
}

/**
 * Standard JVM/Android OkHttp helper that binds sockets and DNS through a caller-supplied factory.
 */
object HttpClientFactory {
    private val sharedPool = okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES)

    fun buildClient(
        socketFactory: SocketFactory? = null,
        dns: Dns = Dns.SYSTEM,
        connectTimeoutSec: Long = 10,
        readTimeoutSec: Long = 15,
    ): OkHttpClient = OkHttpClient.Builder().apply {
        connectionPool(sharedPool)
        if (socketFactory != null) socketFactory(socketFactory)
        dns(dns)
        connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
        readTimeout(readTimeoutSec, TimeUnit.SECONDS)
        writeTimeout(15, TimeUnit.SECONDS)
        followRedirects(true)
        followSslRedirects(true)
        retryOnConnectionFailure(true)
    }.build()

    fun connectWithSocketFactory(
        factory: SocketFactory,
        addresses: List<InetAddress>,
        port: Int,
        connectTimeoutMs: Int,
    ): Socket {
        var lastError: IOException? = null
        for (addr in addresses.take(3)) {
            val socket = factory.createSocket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(addr, port), connectTimeoutMs)
                return socket
            } catch (e: IOException) {
                runCatching { socket.close() }
                lastError = e
            }
        }
        throw lastError ?: IOException("No reachable address for port $port")
    }
}
