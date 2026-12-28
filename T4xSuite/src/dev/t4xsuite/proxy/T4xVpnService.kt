package dev.t4xsuite.proxy

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.content.pm.ServiceInfo
import dev.t4xsuite.core.NativeCore
import dev.t4xsuite.core.VpnSocketProtector
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/** Explicit-consent, selected-app IPv4 capture with stateless IPv6 refusal. */
class T4xVpnService : VpnService() {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var active = false
    private var shuttingDown = false
    @Volatile private var tunInterface: ParcelFileDescriptor? = null
    @Volatile private var packetEngine: TunPacketEngine? = null
    @Volatile private var reactorHandle = 0L
    @Volatile private var input: FileInputStream? = null
    @Volatile private var output: FileOutputStream? = null
    private val packetWriteLock = Any()
    private val bridges = ConcurrentHashMap<Long, TransparentProxyBridge>()
    @Volatile private var nioLoop: VpnNioEventLoop? = null
    private var foregroundStarted = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        T4xNotification.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdownVpn()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP_VPN) {
            ProxyRuntime.stopProxy(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY
        if (shuttingDown) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action != ACTION_START) return START_NOT_STICKY
        try {
            // The manifest declares specialUse and its required subtype for this FGS.
            startForegroundIfNeeded()
            startTunnel()
            return START_NOT_STICKY
        } catch (failure: Throwable) {
            ProxyRuntime.vpnStartFailed(failure)
            ProxyRuntime.stopProxy(this)
            stopForegroundCompat()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        ProxyRuntime.stopProxy(this)
        stopSelf()
        super.onRevoke()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        ProxyRuntime.stopProxy(this)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        shutdownVpn()
        super.onDestroy()
    }

    /** Close the actual TUN now, not later in Android's asynchronous onDestroy callback. */
    @Synchronized
    fun shutdownVpn() {
        if (shuttingDown) return
        shuttingDown = true
        ProxyRuntime.isVpnRunning = false
        ProxyRuntime.socketProtector = null
        active = false
        networkCallback?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback) }
        }
        networkCallback = null
        main.removeCallbacksAndMessages(null)
        val handle = reactorHandle
        reactorHandle = 0L
        if (handle != 0L) {
            // Clear the reference first so a re-entrant or failed stop can never
            // leave a stale handle behind; stopReactor itself is idempotent.
            runCatching { NativeCore.stopReactor(handle) } // Wakes epoll, joins the owner, closes the TUN once.
        }
        ProxyRuntime.detachReactor()
        runCatching { packetEngine?.close() }
        packetEngine = null
        bridges.values.toList().forEach { it.close() }
        bridges.clear()
        nioLoop?.close() // Wakes select; its owner closes every channel without UI-thread joins.
        nioLoop = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        runCatching { input?.close() }; input = null
        runCatching { output?.close() }; output = null
        ProxyRuntime.detachVpnService(this)
        if (activeInstance === this) activeInstance = null
        stopForegroundCompat()
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    override fun protect(socket: java.net.Socket): Boolean {
        if (socket.channel == null && !socket.isBound && !socket.isConnected && !socket.isClosed) {
            runCatching { socket.bind(java.net.InetSocketAddress(0)) }
        }
        val protected = super.protect(socket)
        if (!protected) {
            android.util.Log.w("T4xVpn", "protect(Socket) failed channel=${socket.channel != null} bound=${socket.isBound}")
        }
        return protected
    }

    @Synchronized
    private fun startTunnel() {
        check(!shuttingDown) { "VPN is stopping" }
        val runtime = ProxyRuntime.get(applicationContext)
        check(runtime.running) { "The local proxy must be active before the VPN starts" }
        val selected = AppScopeStore.get(applicationContext).selectedPackages
            .filter { it.isNotBlank() && it != packageName }.toSortedSet()
        check(selected.isNotEmpty()) { "Select at least one target app" }

        val connectivity = getSystemService(ConnectivityManager::class.java)
        val builder = Builder()
            .setSession("T4X-SUITE selected-app capture")
            .setMtu(MTU)
            .addAddress(VPN_IPV4, 30)
            .addAddress("fd00:7434:78::1", 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer(VPN_DNS)
            .setBlocking(true)
        // null follows the system's current physical default instead of pinning a lost Wi-Fi Network.
        builder.setUnderlyingNetworks(null)
        var allowedCount = 0
        selected.forEach { app ->
            try { builder.addAllowedApplication(app); allowedCount++ }
            catch (_: android.content.pm.PackageManager.NameNotFoundException) { /* Stale selection: don't widen scope. */ }
        }
        check(allowedCount > 0) { "None of the selected apps is currently installed" }
        var descriptor = builder.establish() ?: throw java.io.IOException("VPN permission or interface unavailable")
        tunInterface = descriptor
        if (NativeCore.isAvailable.get()) {
            // The native owner may process queued TUN bytes before start returns.
            ProxyRuntime.socketProtector = ::protect
            val rawFd = descriptor.detachFd()
            tunInterface = null
            reactorHandle = try {
                NativeCore.startReactor(VpnSocketProtector { fd -> protect(fd) }, rawFd, runtime.port, MTU)
            } catch (_: LinkageError) {
                runCatching { ParcelFileDescriptor.adoptFd(rawFd).close() }
                0L
            }
            if (reactorHandle != 0L) {
                active = true
                watchNetworks(connectivity)
                ProxyRuntime.attachVpnService(this)
                ProxyRuntime.attachReactor(reactorHandle)
                main.post(object : Runnable {
                    override fun run() {
                        if (!active || reactorHandle == 0L) return
                        if (!NativeCore.isReactorRunning(reactorHandle)) {
                            ProxyRuntime.stopProxy(this@T4xVpnService)
                        } else {
                            T4xNotification.requestStatsUpdate(applicationContext)
                            main.postDelayed(this, 1000L)
                        }
                    }
                })
                ProxyRuntime.notifyChanged()
                updateNotification()
                return
            }
            // Entered JNI owns/closes rawFd on failure; closing it again could close a reused FD.
            descriptor = builder.establish() ?: throw java.io.IOException("VPN fallback interface unavailable")
            tunInterface = descriptor
        }
        input = FileInputStream(descriptor.fileDescriptor)
        output = FileOutputStream(descriptor.fileDescriptor)
        val eventLoop = VpnNioEventLoop(
            protectDatagram = ::protect,
            udpResponse = { id, bytes -> packetEngine?.sendUdpResponse(id, bytes); Unit },
            maintenance = { packetEngine?.tick(); Unit },
            fatalError = { if (active) main.post { ProxyRuntime.stopProxy(this) }; Unit }
        )
        nioLoop = eventLoop
        val engine = TunPacketEngine(object : TunPacketEngine.Listener {
            override fun writePacket(packet: ByteArray) {
                synchronized(packetWriteLock) {
                    val stream = output ?: return
                    runCatching { stream.write(packet); stream.flush() }
                }
            }

            override fun openTcp(flowId: Long, destinationAddress: String, destinationPort: Int) {
                val bridge = TransparentProxyBridge(runtime.port, destinationAddress, destinationPort, ::protect,
                    object : TransparentProxyBridge.Callbacks {
                        override fun connected() = Unit
                        override fun serverData(data: ByteArray) {
                            if (packetEngine?.sendTcpData(flowId, data) == false) bridges.remove(flowId)?.close()
                        }
                        override fun serverEof() { packetEngine?.finishTcp(flowId) }
                        override fun failed() { packetEngine?.failTcp(flowId) }
                        override fun readAllowance() = packetEngine?.tcpReadAllowance(flowId) ?: 0
                        override fun clientBytesWritten(count: Int) { packetEngine?.tcpBytesWritten(flowId, count) }
                    }, eventLoop, { ip -> packetEngine?.fakeDns?.resolve(ip) },
                    onFailureDiagnostic = { detail -> android.util.Log.w("T4xVpn", detail) })
                bridges[flowId] = bridge
                bridge.start()
            }

            override fun tcpData(flowId: Long, data: ByteArray) {
                if (bridges[flowId]?.clientData(data) == false) {
                    bridges.remove(flowId)?.close()
                    packetEngine?.failTcp(flowId)
                }
            }
            override fun tcpHalfClosed(flowId: Long) { bridges[flowId]?.clientHalfClose() }
            override fun closeTcp(flowId: Long) { bridges.remove(flowId)?.close() }
            override fun tcpWindowChanged(flowId: Long) { bridges[flowId]?.windowChanged() }

            override fun udpPacket(flowId: Long, destinationAddress: String, destinationPort: Int, data: ByteArray) {
                eventLoop.udpPacket(flowId, destinationAddress, destinationPort, data)
            }

            override fun closeUdp(flowId: Long) { eventLoop.closeUdp(flowId) }
        })
        packetEngine = engine
        active = true
        watchNetworks(connectivity)
        ProxyRuntime.attachVpnService(this)
        val packetInput = requireNotNull(input)
        Thread({
            val buffer = ByteArray(65_535)
            try {
                while (active) {
                    val count = packetInput.read(buffer)
                    if (count < 0) break
                    if (count == 0) { Thread.sleep(5L); continue }
                    engine.process(buffer, count)
                }
                if (active) main.post { ProxyRuntime.stopProxy(this) }
            } catch (_: Exception) {
                if (active) main.post { ProxyRuntime.stopProxy(this) }
            }
        }, "t4xsuite-tun-reader").apply { isDaemon = true; start() }
        ProxyRuntime.notifyChanged()
        updateNotification()
    }

    private fun watchNetworks(connectivity: ConnectivityManager) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            // Update the hint without rebuilding TUN, DNS mappings or existing proxy sessions.
            override fun onAvailable(network: Network) { if (active) setUnderlyingNetworks(null) }
            override fun onLost(network: Network) { if (active) setUnderlyingNetworks(null) }
        }
        connectivity.registerNetworkCallback(NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback, main)
        networkCallback = callback
    }

    private fun startForegroundIfNeeded() {
        if (foregroundStarted) return
        val (notification, content) = T4xNotification.build(this)
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION_ID, notification)
        foregroundStarted = true
        T4xNotification.setVpnForeground(true)
        T4xNotification.posted(content)
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        T4xNotification.requestUpdate(this)
    }

    /** Detach only while the proxy still owns the shared card; otherwise remove it. */
    private fun stopForegroundCompat() {
        if (!foregroundStarted) return
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            main.post { stopForegroundCompat() }
            return
        }
        foregroundStarted = false
        T4xNotification.setVpnForeground(false)
        if (T4xNotification.isProxyForeground() && ProxyRuntime.get(applicationContext).running) {
            stopForeground(STOP_FOREGROUND_DETACH)
            T4xNotification.requestUpdate(this)
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            T4xNotification.cancel(this)
        }
    }

    companion object {
        @Volatile var activeInstance: T4xVpnService? = null
        const val ACTION_START = "dev.t4xsuite.proxy.action.START_VPN"
        const val ACTION_STOP = "dev.t4xsuite.proxy.action.STOP_VPN_ONLY"
        const val ACTION_STOP_VPN = "dev.t4xsuite.proxy.action.STOP_VPN"
        const val NOTIFICATION_ID = T4xNotification.ID
        private const val VPN_IPV4 = "10.215.173.1"
        private const val VPN_DNS = "10.215.173.2"
        private const val MTU = 1500
    }
}
