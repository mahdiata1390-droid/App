package com.codleander.gamebooster

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Optional private DNS.
 *
 * Android only lets system apps write the global "Private DNS" setting, so an ordinary app
 * changes DNS the same way every DNS app does: [DnsVpnService] brings up a tunnel that
 * advertises a single virtual DNS address, only that address is routed into the tunnel, and
 * every query captured there is forwarded to a DNS-over-TLS resolver. Game traffic never
 * enters the tunnel, so bandwidth and ping are untouched.
 */
object PrivateDns {
    const val PRESET_OFF = -1
    const val PRESET_CLOUDFLARE = 0
    const val PRESET_GOOGLE = 1
    const val PRESET_QUAD9 = 2
    const val PRESET_ADGUARD = 3
    const val PRESET_CUSTOM = 4

    private const val TAG = "PrivateDns"
    private const val REPORT_INTERVAL_MS = 30_000L
    private const val DOT_PORT = 853

    /** An IP (used for the socket) and the TLS hostname (used for SNI and certificate checks). */
    data class Resolver(val preset: Int, val ip: String, val host: String)

    private val builtIn = listOf(
        Resolver(PRESET_CLOUDFLARE, "1.1.1.1", "one.one.one.one"),
        Resolver(PRESET_GOOGLE, "8.8.8.8", "dns.google"),
        Resolver(PRESET_QUAD9, "9.9.9.9", "dns.quad9.net"),
        Resolver(PRESET_ADGUARD, "94.140.14.14", "dns.adguard-dns.com")
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastReportAt = 0L

    /** Lets the service register itself so failures raised off the UI can still be shown. */
    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * Failures used to be swallowed, so a dead tunnel looked exactly like a button that does
     * nothing. This logs every failure and shows a short toast, at most once per 30 seconds.
     */
    fun reportFailure(message: String) {
        Log.e(TAG, message)
        val context = appContext ?: return
        val now = System.currentTimeMillis()
        if (now - lastReportAt < REPORT_INTERVAL_MS) return
        lastReportAt = now
        mainHandler.post {
            runCatching { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
        }
    }

    fun builtInResolvers(): List<Resolver> = builtIn

    fun titleRes(preset: Int): Int = when (preset) {
        PRESET_CLOUDFLARE -> R.string.dns_cloudflare
        PRESET_GOOGLE -> R.string.dns_google
        PRESET_QUAD9 -> R.string.dns_quad9
        PRESET_ADGUARD -> R.string.dns_adguard
        PRESET_CUSTOM -> R.string.dns_custom
        else -> R.string.dns_off
    }

    /** The resolver the user picked, or null when private DNS is off or still unset. */
    fun resolver(context: Context): Resolver? = when (val preset = Prefs.dnsPreset(context)) {
        PRESET_OFF -> null
        PRESET_CUSTOM -> {
            val ip = Prefs.dnsIp(context)
            val host = Prefs.dnsHost(context)
            if (isValidIp(ip) && isValidHost(host)) Resolver(PRESET_CUSTOM, ip, host) else null
        }
        else -> builtIn.firstOrNull { it.preset == preset }
    }

    /** The resolver serving lookups right now, or null when private DNS is off. */
    fun active(context: Context): Resolver? =
        if (Prefs.dnsEnabled(context)) resolver(context) else null

    fun label(context: Context): String =
        context.getString(titleRes(active(context)?.preset ?: PRESET_OFF))

    fun enable(context: Context, preset: Int, ip: String = "", host: String = "") {
        Prefs.setDnsPreset(context, preset)
        if (preset == PRESET_CUSTOM) {
            Prefs.setDnsIp(context, ip.trim())
            Prefs.setDnsHost(context, host.trim())
        }
        Prefs.setDnsEnabled(context, true)
        ensureStarted(context)
    }

    fun disable(context: Context) {
        Prefs.setDnsEnabled(context, false)
        runCatching {
            context.startService(
                Intent(context, DnsVpnService::class.java).setAction(DnsVpnService.ACTION_STOP)
            )
        }
        runCatching { context.stopService(Intent(context, DnsVpnService::class.java)) }
    }

    /**
     * Brings the tunnel back after a restart or a process death. It is a no-op while the
     * service is already running, and it clears the stored state when the resolver is gone.
     */
    fun ensureStarted(context: Context) {
        appContext = context.applicationContext
        if (!Prefs.dnsEnabled(context)) return
        if (resolver(context) == null) {
            Prefs.setDnsEnabled(context, false)
            return
        }
        val intent = Intent(context, DnsVpnService::class.java)
        intent.action = DnsVpnService.ACTION_START
        try {
            context.startService(intent)
        } catch (error: Exception) {
            // Without this the toggle claimed "on" while no service was running at all.
            Prefs.setDnsEnabled(context, false)
            reportFailure(
                "DNS service could not start: " + error.javaClass.simpleName + " " + error.message
            )
        }
    }

    /**
     * A keep-alive DNS-over-TLS client.
     *
     * One TLS connection is reused for every query, so a lookup costs one round trip instead
     * of a handshake plus a round trip. A connection the resolver closed is detected on the
     * next exchange, dropped and re-opened once.
     */
    class Session(
        private val resolver: Resolver,
        private val protect: ((Socket) -> Boolean)? = null
    ) {
        private var socket: SSLSocket? = null
        private val lock = Any()

        fun exchange(query: ByteArray, timeoutMs: Int): ByteArray? = synchronized(lock) {
            exchangeLocked(query, timeoutMs)
        }

        private fun exchangeLocked(query: ByteArray, timeoutMs: Int): ByteArray? {
            var attempt = 0
            while (attempt < 2) {
                val connection = connection(timeoutMs) ?: return null
                val answer = runCatching { transfer(connection, query, timeoutMs) }.getOrNull()
                if (answer != null) return answer
                close()
                attempt++
            }
            reportFailure("No answer from " + resolver.host + " (" + resolver.ip + ":853)")
            return null
        }

        fun close() {
            runCatching { socket?.close() }
            socket = null
        }

        private fun connection(timeoutMs: Int): SSLSocket? {
            socket?.let { if (!it.isClosed) return it }
            var plain: Socket? = null
            return try {
                val raw = Socket()
                plain = raw
                // The tunnel captures port 53 only, but protecting the upstream socket keeps
                // the resolver reachable even if the routes ever widen.
                if (protect?.invoke(raw) == false) {
                    reportFailure("Could not protect the DNS socket from the tunnel")
                }
                raw.connect(InetSocketAddress(resolver.ip, DOT_PORT), timeoutMs)
                raw.soTimeout = timeoutMs
                raw.tcpNoDelay = true
                val secure = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, resolver.host, DOT_PORT, true) as SSLSocket
                secure.useClientMode = true
                // Without this an SSLSocket validates the chain but not the name on it, so a
                // resolver IP that was hijacked could present any valid certificate.
                val parameters = secure.sslParameters
                parameters.endpointIdentificationAlgorithm = "HTTPS"
                secure.sslParameters = parameters
                secure.startHandshake()
                socket = secure
                secure
            } catch (error: SSLException) {
                runCatching { plain?.close() }
                reportFailure("TLS check for " + resolver.host + " failed: " + error.message)
                null
            } catch (error: IOException) {
                runCatching { plain?.close() }
                reportFailure(
                    "Cannot reach " + resolver.ip + ":853 (" + error.javaClass.simpleName +
                        "). Port 853 may be blocked on this network"
                )
                null
            } catch (error: SecurityException) {
                runCatching { plain?.close() }
                reportFailure("Network access denied: " + error.message)
                null
            }
        }

        /** DNS-over-TLS frames every message with a two-byte big-endian length. */
        private fun transfer(connection: SSLSocket, query: ByteArray, timeoutMs: Int): ByteArray? {
            connection.soTimeout = timeoutMs
            val out = connection.outputStream
            out.write((query.size ushr 8) and 0xFF)
            out.write(query.size and 0xFF)
            out.write(query)
            out.flush()

            val input = connection.inputStream
            val high = input.read()
            val low = input.read()
            if (high < 0 || low < 0) return null
            val length = (high shl 8) or low
            if (length < 12 || length > 8192) return null
            val answer = ByteArray(length)
            var read = 0
            while (read < length) {
                val count = input.read(answer, read, length - read)
                if (count <= 0) return null
                read += count
            }
            return answer
        }
    }

    fun isValidIp(value: String): Boolean {
        val parts = value.trim().split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return@all false
            val octet = part.toIntOrNull() ?: return@all false
            octet in 0..255
        }
    }

    /** A DoT hostname: certificate validation needs a name, a bare IP is not enough. */
    fun isValidHost(value: String): Boolean {
        val host = value.trim()
        if (host.isEmpty() || host.length > 253 || isValidIp(host)) return false
        if (!host.contains('.')) return false
        return host.split('.').all { part ->
            part.isNotEmpty() && part.length <= 63 &&
                part.all { it.isLetterOrDigit() || it == '-' } &&
                !part.startsWith('-') && !part.endsWith('-')
        }
    }
}
