package app.tether.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local-only TCP transport over Wi-Fi or the Android phone's own hotspot (`ap0`, `swlan0`, `softap0`, `wlan0`).
 * Uses the exact same Record framing, P-256 handshake, and AES-256-GCM session as BLE, with `TCP_NODELAY` for
 * ultra-low-latency call audio and fast sync while both phones are on the same hotspot/Wi-Fi.
 */
class WifiTransport(private val socket: Socket) : Transport {
    override val label = "wifi"
    override val packets = false
    override val address: String = socket.inetAddress?.hostAddress ?: "?"
    private val out = socket.getOutputStream()
    private val closed = AtomicBoolean(false)

    init {
        runCatching {
            socket.tcpNoDelay = true
            socket.keepAlive = true
        }
    }

    override fun start(onBytes: (ByteArray, Int) -> Unit, onClosed: () -> Unit) {
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val buf = ByteArray(8192)
            try {
                val input = socket.getInputStream()
                while (!closed.get()) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) onBytes(buf, n)
                }
            } catch (e: IOException) {
                if (!closed.get()) Log.i(TAG, "wifi read ended: ${e.message}")
            } finally {
                close()
                onClosed()
            }
        }, "wifi-rx").start()
    }

    override fun write(bytes: ByteArray) {
        if (closed.get()) throw IOException("closed")
        synchronized(out) {
            out.write(bytes)
            out.flush()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
    }

    companion object { const val TAG = "Tether" }
}

/** Pure address & interface filtering for [WifiPeripheral] (unit-tested without sockets). */
object WifiLocalNet {
    private val EXCLUDED_IFACES = Regex("^(rmnet|ccmni|pdp|seth|v4-|clat|tun|ppp|ipsec|wwan|ccinet|rev_rmnet|dummy|lo).*")
    private val HOTSPOT_IFACES = Regex("^(ap|swlan|softap|ap_br_).*")

    fun isAllowedInterface(name: String): Boolean = name.isNotBlank() && !EXCLUDED_IFACES.matches(name)
    fun isHotspotInterface(name: String): Boolean = HOTSPOT_IFACES.matches(name)

    fun isPrivateOrLinkLocalV4(addr: InetAddress): Boolean {
        if (addr !is Inet4Address) return false
        val b = addr.address
        val a0 = b[0].toInt() and 0xff
        val a1 = b[1].toInt() and 0xff
        return a0 == 10 ||
            (a0 == 172 && a1 in 16..31) ||
            (a0 == 192 && a1 == 168) ||
            (a0 == 169 && a1 == 254)
    }
}

/**
 * Listens for the paired iPhone on local Wi-Fi / hotspot interfaces on TCP [PREFERRED_PORT] and advertises `_tether._tcp.`
 * via DNS-SD (`NsdManager`). Never listens on cellular or VPN interfaces, and rejects non-local peers.
 */
class WifiPeripheral(
    private val ctx: Context,
    private val onTransport: (Transport) -> Unit,
) {
    companion object {
        const val TAG = "Tether"
        const val PREFERRED_PORT = 47820
        const val SERVICE_TYPE = "_tether._tcp."
        private const val ACTION_TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
    }

    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val nsd = runCatching { ctx.getSystemService(NsdManager::class.java) }.getOrNull()
    private val control = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "wifi-ctl").apply { isDaemon = true } }
    private val acceptPool = Executors.newCachedThreadPool { r -> Thread(r, "wifi-accept").apply { isDaemon = true } }
    private val listeners = ConcurrentHashMap<String, Pair<String, ServerSocket>>() // ip -> (iface, server)
    @Volatile private var running = false
    @Volatile private var port = PREFERRED_PORT
    @Volatile private var registeredPort = 0
    private var registration: NsdManager.RegistrationListener? = null
    private var periodic: ScheduledFuture<*>? = null
    private var pendingRescan: ScheduledFuture<*>? = null
    private var registeredNetCallback = false

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = scheduleRescan(500)
        override fun onLost(network: Network) = scheduleRescan(500)
        override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) = scheduleRescan(500)
    }

    private val tetherReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            scheduleRescan(800)
            scheduleRescan(3000)
        }
    }

    @Synchronized fun start() {
        if (running) return
        running = true
        control.execute {
            runCatching {
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm?.registerNetworkCallback(req, netCallback)
                registeredNetCallback = true
            }
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(ACTION_TETHER_STATE_CHANGED)
                    addAction(ACTION_WIFI_AP_STATE_CHANGED)
                }
                if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(tetherReceiver, filter, Context.RECEIVER_EXPORTED)
                else @Suppress("DEPRECATION") ctx.registerReceiver(tetherReceiver, filter)
            }
            periodic = control.scheduleWithFixedDelay({ runCatching { rescan() } }, 15, 15, TimeUnit.SECONDS)
            rescan()
        }
    }

    @Synchronized fun stop() {
        if (!running) return
        running = false
        control.execute {
            if (registeredNetCallback) {
                runCatching { cm?.unregisterNetworkCallback(netCallback) }
                registeredNetCallback = false
            }
            runCatching { ctx.unregisterReceiver(tetherReceiver) }
            periodic?.cancel(false); periodic = null
            pendingRescan?.cancel(false); pendingRescan = null
            unregisterService()
            listeners.values.forEach { (_, s) -> runCatching { s.close() } }
            listeners.clear()
            registeredPort = 0
        }
    }

    private fun scheduleRescan(delayMs: Long = 500) {
        if (!running) return
        control.execute {
            pendingRescan?.cancel(false)
            pendingRescan = control.schedule({ runCatching { rescan() } }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    /** Local `ip:port` endpoints currently listening, hotspot interfaces first. */
    fun endpoints(): List<String> = listeners.entries
        .sortedByDescending { WifiLocalNet.isHotspotInterface(it.value.first) }
        .map { "${it.key}:${it.value.second.localPort}" }

    fun primaryEndpoint(): String? = endpoints().firstOrNull()

    fun localAddresses(): List<Pair<String, String>> {
        val blockedIfaces = try {
            @Suppress("DEPRECATION")
            cm?.allNetworks?.mapNotNull { n ->
                val nc = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                    cm.getLinkProperties(n)?.interfaceName
                else null
            }?.toSet() ?: emptySet()
        } catch (_: Throwable) { emptySet() }

        val out = ArrayList<Pair<String, String>>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces() ?: return out) {
                if (!ni.isUp || ni.isLoopback || ni.isPointToPoint || ni.name in blockedIfaces) continue
                if (!WifiLocalNet.isAllowedInterface(ni.name)) continue
                for (addr in ni.inetAddresses) {
                    if (WifiLocalNet.isPrivateOrLinkLocalV4(addr)) {
                        addr.hostAddress?.let { out.add(ni.name to it) }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "wifi interfaces unreadable: ${t.message}")
        }
        return out
    }

    private fun rescan() {
        if (!running) return
        val want = localAddresses().associate { (iface, ip) -> ip to iface }
        for ((ip, pair) in listeners.entries.toList()) {
            if (ip !in want) {
                runCatching { pair.second.close() }
                listeners.remove(ip)
                Log.i(TAG, "wifi listener stopped on ${pair.first} ($ip)")
            }
        }
        for ((ip, iface) in want) {
            if (listeners.containsKey(ip)) continue
            val server = bindServer(ip) ?: continue
            listeners[ip] = iface to server
            port = server.localPort
            acceptPool.execute { acceptLoop(server) }
            Log.i(TAG, "wifi listener up on $iface ($ip:${server.localPort})")
        }
        if (listeners.isNotEmpty()) ensureServiceRegistered(port)
        else unregisterService()
    }

    private fun bindServer(ip: String): ServerSocket? {
        val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return null
        for (tryPort in listOf(port, PREFERRED_PORT, 0).distinct()) {
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(addr, tryPort), 16)
                }
            } catch (_: IOException) {}
        }
        return null
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running && !server.isClosed) {
            val sock = try { server.accept() } catch (_: IOException) { break }
            val peer = sock.inetAddress
            if (peer == null || !WifiLocalNet.isPrivateOrLinkLocalV4(peer)) {
                Log.w(TAG, "wifi rejected non-local peer ${peer?.hostAddress}")
                runCatching { sock.close() }
                continue
            }
            Log.i(TAG, "wifi accepted from ${peer.hostAddress}")
            onTransport(WifiTransport(sock))
        }
    }

    private fun ensureServiceRegistered(p: Int) {
        val mgr = nsd ?: return
        if (registration != null && registeredPort == p) return
        unregisterService()
        val info = NsdServiceInfo().apply {
            serviceName = "SimLink-${Build.MODEL.take(12).replace(Regex("[^A-Za-z0-9-]"), "")}"
            serviceType = SERVICE_TYPE
            port = p
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "wifi mDNS registered ${serviceInfo.serviceName}:$p")
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "wifi mDNS registration failed: $errorCode")
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registration = listener
        registeredPort = p
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { registration = null; registeredPort = 0 }
    }

    private fun unregisterService() {
        val reg = registration ?: return
        registration = null
        registeredPort = 0
        runCatching { nsd?.unregisterService(reg) }
    }
}
