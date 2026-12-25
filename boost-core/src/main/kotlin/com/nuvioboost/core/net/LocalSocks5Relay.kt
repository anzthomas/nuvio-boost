package com.nuvioboost.core.net

import com.nuvioboost.core.policy.MobileDataBudget
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local loopback SOCKS5 relay (RFC 1928 + RFC 1929) bound to `127.0.0.1:0`.
 *
 * Uses random per-run credentials separately for downloads vs. torrent peers so:
 * - No other app on the phone can hijack the user's mobile data line.
 * - Peer failures never poison the HTTP `mobileFailing` detector.
 * - Every byte moving in either direction spends from [MobileDataBudget] BEFORE reading.
 */
class LocalSocks5Relay(
    private val network: DualNetworkProvider,
    private val budget: MobileDataBudget,
    private val registry: SocketCancelRegistry,
) : Closeable {
    private val rng = SecureRandom()
    val downloadsUser: String = randomHex()
    val peersUser: String = randomHex()
    val password: String = randomHex()

    private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    private val running = AtomicBoolean(true)
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "nuvio-boost-socks5").apply { isDaemon = true }
    }

    init {
        executor.execute { acceptLoop() }
    }

    fun proxyUrl(usage: RelayUse): String {
        val user = if (usage == RelayUse.DOWNLOADS) downloadsUser else peersUser
        return "socks5h://$user:$password@127.0.0.1:$port"
    }

    private fun acceptLoop() {
        while (running.get()) {
            val client = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            executor.execute {
                try {
                    client.soTimeout = 10_000
                    serve(client)
                } catch (_: Exception) {
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun serve(local: Socket) {
        val input = DataInputStream(local.getInputStream())
        val output = local.getOutputStream()

        // Greeting
        val ver = input.readUnsignedByte()
        if (ver != 5) {
            local.close()
            return
        }
        val nMethods = input.readUnsignedByte()
        val methods = ByteArray(nMethods)
        input.readFully(methods)
        if (!methods.contains(2.toByte())) {
            output.write(byteArrayOf(5, 0xFF.toByte()))
            output.flush()
            local.close()
            return
        }
        output.write(byteArrayOf(5, 2))
        output.flush()

        // RFC 1929 username/password auth
        val authVer = input.readUnsignedByte()
        val uLen = input.readUnsignedByte()
        val uBytes = ByteArray(uLen)
        input.readFully(uBytes)
        val pLen = input.readUnsignedByte()
        val pBytes = ByteArray(pLen)
        input.readFully(pBytes)

        val isDownloads = constantTimeEquals(uBytes, downloadsUser.toByteArray())
        val isPeers = constantTimeEquals(uBytes, peersUser.toByteArray())
        val passOk = constantTimeEquals(pBytes, password.toByteArray())
        val authOk = authVer == 1 && passOk && (isDownloads || isPeers)
        output.write(byteArrayOf(1, if (authOk) 0 else 1))
        output.flush()
        if (!authOk) {
            local.close()
            return
        }
        val usage = if (isDownloads) RelayUse.DOWNLOADS else RelayUse.PEERS

        // CONNECT request
        val rVer = input.readUnsignedByte()
        val cmd = input.readUnsignedByte()
        input.readUnsignedByte() // RSV
        val atyp = input.readUnsignedByte()
        if (rVer != 5 || cmd != 1) {
            output.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
            local.close()
            return
        }
        val host = when (atyp) {
            1 -> {
                val b = ByteArray(4)
                input.readFully(b)
                InetAddress.getByAddress(b).hostAddress ?: throw IOException("bad ipv4")
            }
            3 -> {
                val len = input.readUnsignedByte()
                val d = ByteArray(len)
                input.readFully(d)
                String(d, Charsets.UTF_8)
            }
            4 -> {
                val b = ByteArray(16)
                input.readFully(b)
                InetAddress.getByAddress(b).hostAddress ?: throw IOException("bad ipv6")
            }
            else -> {
                output.write(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                local.close()
                return
            }
        }
        val destPort = input.readUnsignedShort()
        local.soTimeout = 0

        val (upstream, ticket) = try {
            network.openMobileSocket(host, destPort, 15_000, usage)
        } catch (_: IOException) {
            output.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
            local.close()
            return
        }

        ticket.onCancel {
            runCatching { local.close() }
            runCatching { upstream.close() }
        }
        output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        output.flush()

        ticket.use {
            val upFuture = executor.submit {
                copyCounted(local.getInputStream(), upstream.getOutputStream(), downstream = false, ticket = ticket)
                runCatching { upstream.shutdownOutput() }
            }
            try {
                copyCounted(upstream.getInputStream(), local.getOutputStream(), downstream = true, ticket = ticket)
                runCatching { local.shutdownOutput() }
            } finally {
                runCatching { upFuture.get() }
                runCatching { upstream.close() }
                runCatching { local.close() }
            }
        }
    }

    private fun copyCounted(
        input: InputStream,
        output: OutputStream,
        downstream: Boolean,
        ticket: SocketCancelRegistry.Ticket,
    ) {
        val buf = ByteArray(32 * 1024)
        while (!ticket.isCancelled()) {
            val grant = budget.take(buf.size.toLong())
            if (grant.bytes <= 0L) break
            val read = try {
                input.read(buf, 0, grant.bytes.toInt())
            } catch (_: IOException) {
                budget.giveBack(grant, 0L)
                break
            }
            if (read <= 0) {
                budget.giveBack(grant, 0L)
                break
            }
            budget.giveBack(grant, read.toLong())
            registry.recordMobileBytes(read.toLong(), countsAsDownstreamProof = downstream)
            try {
                output.write(buf, 0, read)
                output.flush()
            } catch (_: IOException) {
                break
            }
        }
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    private fun randomHex(): String {
        val b = ByteArray(16)
        rng.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket.close() }
        executor.shutdownNow()
    }
}
