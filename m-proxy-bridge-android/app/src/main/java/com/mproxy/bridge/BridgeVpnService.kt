package com.mproxy.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import libbox.BoxService
import libbox.Libbox
import libbox.SetupOptions
import java.net.InetSocketAddress
import java.net.Socket

class BridgeVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.mproxy.bridge.START"
        const val ACTION_STOP = "com.mproxy.bridge.STOP"
        const val NOTIFICATION_CHANNEL_ID = "mproxy_bridge_channel"
        const val NOTIFICATION_ID = 2
        private const val TAG = "BridgeVPN"

        const val STATE_DISCONNECTED = 0
        const val STATE_CONNECTING = 1
        const val STATE_CONNECTED = 2

        @Volatile
        var isActive = false
            internal set

        @Volatile
        var connectionState = STATE_DISCONNECTED
            internal set

        @Volatile
        var libboxReady = false
            private set

        @Volatile
        var startTimestamp = 0L

        @Volatile
        var lastIpAddress: String? = null

        @Volatile
        var detectedPort = 0

        @Volatile
        var detectedProtocol = "SOCKS5"

        private val PRIORITY_PORTS = intArrayOf(
            10808, 8000, 1080, 7071, 8080, 7890, 7897, 8888, 9090,
            8118, 3128, 1081, 1082, 1086, 2080, 2081, 4444, 5555,
            6666, 7777, 8001, 8008, 8081, 8088, 8880, 9000, 9050,
            9080, 9999, 10080, 10800, 10809, 10810, 20808, 20809
        )
    }

    @Volatile
    private var boxService: BoxService? = null
    @Volatile
    private var platformInterface: BoxPlatformInterface? = null
    @Volatile
    private var boxThread: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var keepAliveSocket: java.net.DatagramSocket? = null
    private var keepAliveThread: Thread? = null
    @Volatile
    private var isKeepAliveRunning = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile
    private var isPrecheckRunning = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val retryRunnable = Runnable {
        Log.d(TAG, "Retrying SOCKS5 bridge connection...")
        startVpn()
    }

    private var isTimeoutScheduled = false
    private val disconnectTimeoutRunnable = Runnable {
        Log.d(TAG, "5 minutes passed without connecting to the correct Wi-Fi. Stopping service to save battery.")
        stopVpn()
    }

    private fun startDisconnectTimeout() {
        if (!isTimeoutScheduled) {
            Log.d(TAG, "Scheduling 5-minute disconnect timeout")
            mainHandler.postDelayed(disconnectTimeoutRunnable, 300000) // 5 minutes (300,000 ms)
            isTimeoutScheduled = true
        }
    }

    private fun cancelDisconnectTimeout() {
        if (isTimeoutScheduled) {
            Log.d(TAG, "Cancelling 5-minute disconnect timeout")
            mainHandler.removeCallbacks(disconnectTimeoutRunnable)
            isTimeoutScheduled = false
        }
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MProxyBridge::WakeLock")
                wakeLock?.acquire()
            }
            if (wifiLock == null) {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "MProxyBridge::WifiLock")
                } else {
                    @Suppress("DEPRECATION")
                    wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MProxyBridge::WifiLock")
                }
                wifiLock?.acquire()
            }
            Log.d(TAG, "Acquired WakeLock and WifiLock")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire locks: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
            wakeLock = null
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
            wifiLock = null
            Log.d(TAG, "Released WakeLock and WifiLock")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to release locks: ${e.message}")
        }
    }

    private fun startWifiDirectKeepAlive(gatewayIp: String) {
        stopWifiDirectKeepAlive()
        isKeepAliveRunning = true
        keepAliveThread = Thread({
            try {
                val socket = java.net.DatagramSocket()
                protect(socket) // Bypasses the VPN TUN
                keepAliveSocket = socket
                val address = java.net.InetAddress.getByName(gatewayIp)
                val buf = ByteArray(1) { 0 }
                val packet = java.net.DatagramPacket(buf, buf.size, address, 9999) // Dummy port
                Log.d(TAG, "Starting Wi-Fi Direct Keep-Alive loop to $gatewayIp:9999")
                while (isKeepAliveRunning) {
                    try {
                        socket.send(packet)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error sending keep-alive packet: ${e.message}")
                    }
                    try {
                        Thread.sleep(300) // Send every 300ms to keep connection hot
                    } catch (ie: InterruptedException) {
                        break
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Keep-alive thread error: ${e.message}")
            }
        }, "wfd-keep-alive").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopWifiDirectKeepAlive() {
        isKeepAliveRunning = false
        try {
            keepAliveSocket?.close()
        } catch (_: Exception) {}
        keepAliveSocket = null
        try {
            keepAliveThread?.interrupt()
        } catch (_: Exception) {}
        keepAliveThread = null
    }

    private fun stopVpnEngineOnly() {
        stopWifiDirectKeepAlive()
        try {
            platformInterface?.closeTun()
        } catch (e: Throwable) {
            Log.e(TAG, "Error closing tun: ${e.message}")
        }
        try {
            boxService?.close()
        } catch (_: Throwable) {}
        boxService = null

        boxThread?.let { t ->
            try { t.join(1000) } catch (_: Throwable) {}
        }
        boxThread = null
        platformInterface = null
    }

    private fun getGatewayIp(): String {
        try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val activeNetwork = cm?.activeNetwork
            val linkProps = cm?.getLinkProperties(activeNetwork)
            for (route in linkProps?.routes ?: emptyList()) {
                if (route.isDefaultRoute && route.gateway is java.net.Inet4Address) {
                    val ip = route.gateway?.hostAddress
                    if (!ip.isNullOrEmpty() && ip != "0.0.0.0") {
                        Log.d(TAG, "Detected gateway IP via LinkProperties: $ip")
                        return ip
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error detecting gateway via LinkProperties: ${e.message}")
        }

        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val dhcpInfo = wifiManager?.dhcpInfo
            if (dhcpInfo != null && dhcpInfo.gateway != 0) {
                val ipInt = dhcpInfo.gateway
                val ip = "${ipInt and 0xFF}.${(ipInt shr 8) and 0xFF}.${(ipInt shr 16) and 0xFF}.${(ipInt shr 24) and 0xFF}"
                Log.d(TAG, "Detected gateway IP via DhcpInfo: $ip")
                return ip
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error detecting gateway IP: ${e.message}")
        }
        Log.d(TAG, "Using fallback gateway IP: 192.168.49.1")
        return "192.168.49.1"
    }

    private fun getTargetGatewayIp(): String {
        val prefs = getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("manual_mode", false)) {
            val manualIp = prefs.getString("manual_ip", "")?.trim() ?: ""
            if (manualIp.isNotEmpty()) return manualIp
        }
        return getGatewayIp()
    }

    private val checkRunnable = object : Runnable {
        override fun run() {
            if (isActive) {
                Thread({
                    val gatewayIp = getTargetGatewayIp()
                    val reachable = detectedPort > 0 && checkProxyReachable(gatewayIp, detectedPort)
                    if (!reachable && isActive) {
                        Log.w(TAG, "$detectedProtocol bridge at $gatewayIp:$detectedPort is no longer reachable. Reconnecting...")
                        mainHandler.post {
                            if (isActive) {
                                val prefs = getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE)
                                val shouldAuto = prefs.getBoolean("should_auto_connect", true)
                                if (shouldAuto) {
                                    broadcastState(STATE_CONNECTING, "Bağlantı kesildi. Yeniden aranıyor...")
                                    updateNotification("Proxy aranıyor... Wi-Fi bağlantınızı kontrol edin.")
                                    stopVpnEngineOnly()
                                    
                                    // Release locks while waiting
                                    releaseLocks()
                                    // Schedule 5-minute timeout if not already scheduled
                                    startDisconnectTimeout()
                                    
                                    mainHandler.removeCallbacks(retryRunnable)
                                    mainHandler.postDelayed(retryRunnable, 500)
                                } else {
                                    broadcastState(STATE_DISCONNECTED, "Proxy bağlantısı kesildi.")
                                    showDisconnectionNotification()
                                    stopVpn()
                                }
                            }
                        }
                    } else if (isActive) {
                        mainHandler.postDelayed(this, 5000)
                    }
                }, "bridge-connection-check").start()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "=== BridgeVpnService onCreate ===")
        createNotificationChannel()
        registerNetworkCallback()
    }

    private fun registerNetworkCallback() {
        try {
            val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            networkCallback = object : ConnectivityManager.NetworkCallback() {

                override fun onAvailable(network: Network) {
                    super.onAvailable(network)
                    Log.d(TAG, "Network available, checking if it is the target hotspot...")
                    val prefs = getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE)
                    val shouldAuto = prefs.getBoolean("should_auto_connect", true)
                    if (!shouldAuto) {
                        Log.d(TAG, "Auto-connect disabled, ignoring network event.")
                        return
                    }
                    Thread({
                        try {
                            Thread.sleep(1200)
                        } catch (_: Exception) {}

                        val isTarget = isTargetHotspot()
                        val gw = getGatewayIp()

                        mainHandler.post {
                            if (isTarget) {
                                Log.d(TAG, "Target hotspot confirmed ($gw). Auto-starting tunnel.")
                                cancelDisconnectTimeout()
                                if (!isActive && !isPrecheckRunning) {
                                    startVpn()
                                } else if (connectionState == STATE_CONNECTING) {
                                    mainHandler.removeCallbacks(retryRunnable)
                                    mainHandler.post(retryRunnable)
                                }
                            } else {
                                Log.d(TAG, "Connected to a non-target network (gateway: $gw). Starting disconnect timeout.")
                                if (isActive) {
                                    stopVpnEngineOnly()
                                    releaseLocks()
                                    broadcastState(STATE_CONNECTING, "Hedef hotspot bekleniyor...")
                                    updateNotification("Hedef hotspot aranıyor...")
                                }
                                startDisconnectTimeout()
                            }
                        }
                    }, "network-available-check").start()
                }

                override fun onLost(network: Network) {
                    super.onLost(network)
                    Log.d(TAG, "Network lost.")
                    val prefs = getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE)
                    val shouldAuto = prefs.getBoolean("should_auto_connect", true)
                    mainHandler.post {
                        if (isActive) {
                            Log.d(TAG, "Tunnel was active, network lost — stopping engine and entering retry mode.")
                            stopVpnEngineOnly()
                            releaseLocks()
                            if (shouldAuto) {
                                broadcastState(STATE_CONNECTING, "Ağ bağlantısı kesildi. Yeniden aranıyor...")
                                updateNotification("Ağ bekleniyor... Hotspot'a bağlanın.")
                                startDisconnectTimeout()
                            } else {
                                broadcastState(STATE_DISCONNECTED, "Ağ bağlantısı kesildi.")
                                showDisconnectionNotification()
                                stopVpn()
                            }
                        } else if (shouldAuto) {
                            // Already in retry mode; start/extend timeout
                            startDisconnectTimeout()
                        }
                    }
                }

                override fun onUnavailable() {
                    super.onUnavailable()
                    Log.d(TAG, "Network unavailable.")
                }
            }

            // Register for Wi-Fi networks specifically so we get events when hotspot appears
            val networkRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            connectivityManager.registerNetworkCallback(networkRequest, networkCallback!!)
            Log.d(TAG, "NetworkCallback registered for Wi-Fi transport.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    /**
     * Returns true when the device is connected to any valid Wi-Fi / Hotspot network with a detected gateway IP.
     * Supports M-Proxy Wi-Fi Direct as well as any other VPN / hotspot tethering sharing network.
     */
    private fun isTargetHotspot(): Boolean {
        return try {
            val gatewayIp = getGatewayIp()
            if (gatewayIp.isNotEmpty() && gatewayIp != "0.0.0.0") {
                Log.d(TAG, "isTargetHotspot: Valid gateway detected ($gatewayIp)")
                return true
            }
            false
        } catch (e: Exception) {
            Log.e(TAG, "Error checking target hotspot: ${e.message}")
            false
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            networkCallback?.let {
                val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                connectivityManager.unregisterNetworkCallback(it)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unregister network callback: ${e.message}")
        }
        networkCallback = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand action=${intent?.action}")
        if (intent == null) {
            val prefs = getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE)
            val shouldAuto = prefs.getBoolean("should_auto_connect", true)
            if (shouldAuto) {
                Log.d(TAG, "System restarted service with null intent, restarting VPN")
                startVpn()
            } else {
                Log.d(TAG, "System restarted service with null intent but auto-connect is disabled, stopping self")
                stopVpn()
            }
            return START_STICKY
        }
        when (intent.action) {
            ACTION_START -> {
                startVpn()
            }
            ACTION_STOP -> {
                stopVpn()
            }
        }
        return START_STICKY
    }

    private fun startVpn() {
        if (boxService != null) {
            Log.d(TAG, "VPN is already running, ignoring start request")
            return
        }
        if (isPrecheckRunning) {
            Log.d(TAG, "Pre-check is already running, ignoring")
            return
        }
        isPrecheckRunning = true
        acquireLocks()

        broadcastState(STATE_CONNECTING, null) // clear error/state on main screen

        try {
            startForeground(NOTIFICATION_ID, createNotification("Bağlantı kontrol ediliyor..."))
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start foreground immediately: ${e.message}")
        }

        Thread({
            try {
                val gatewayIp = getTargetGatewayIp()
                val activeProxy = detectActiveProxy(gatewayIp)
                if (activeProxy == null) {
                    Log.e(TAG, "No active proxy found on $gatewayIp via dynamic discovery")
                    mainHandler.post {
                        val prefs = getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE)
                        val shouldAuto = prefs.getBoolean("should_auto_connect", true)
                        if (shouldAuto) {
                            broadcastState(STATE_CONNECTING, "Dinamik proxy aranıyor ($gatewayIp)...")
                            updateNotification("Proxy taranıyor ($gatewayIp)... Wi-Fi kontrol edin.")
                            
                            // Release locks while waiting
                            releaseLocks()
                            // Schedule 5-minute timeout if not already scheduled
                            startDisconnectTimeout()
                            
                            mainHandler.removeCallbacks(retryRunnable)
                            mainHandler.postDelayed(retryRunnable, 1500)
                        } else {
                            broadcastState(STATE_DISCONNECTED, "Proxy sunucusuna erişilemedi ($gatewayIp). Lütfen Wi-Fi ve proxy paylaşımını kontrol edin.")
                            stopVpn()
                        }
                    }
                    return@Thread
                }

                detectedPort = activeProxy.port
                detectedProtocol = activeProxy.protocol
                getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE).edit()
                    .putInt("last_detected_port", activeProxy.port)
                    .putString("last_detected_protocol", activeProxy.protocol)
                    .apply()
                Log.i(TAG, "Active proxy confirmed at $gatewayIp:${activeProxy.port} (${activeProxy.protocol}). Launching VPN engine...")

                mainHandler.post {
                    runVpnEngine(gatewayIp, activeProxy.port, activeProxy.protocol)
                }
            } finally {
                isPrecheckRunning = false
            }
        }, "vpn-prestart-check").start()
    }

    private fun runVpnEngine(
        gatewayIp: String,
        proxyPort: Int = detectedPort,
        proxyProtocol: String = detectedProtocol
    ) {
        try {
            // Step 2: Setup libbox
            if (!libboxReady) {
                val basePath = cacheDir.absolutePath
                val workingPath = filesDir.absolutePath
                val tempPath = cacheDir.absolutePath

                val setupOpts = SetupOptions()
                setupOpts.setBasePath(basePath)
                setupOpts.setWorkingPath(workingPath)
                setupOpts.setTempPath(tempPath)

                Libbox.setup(setupOpts)
                libboxReady = true
                Log.d(TAG, "Libbox setup completed successfully")
            }

            val bridgeOutboundJson = if (proxyProtocol == "HTTP") {
                """
                {
                  "type": "http",
                  "tag": "bridge-out",
                  "server": "$gatewayIp",
                  "server_port": $proxyPort
                }
                """.trimIndent()
            } else {
                """
                {
                  "type": "socks",
                  "tag": "bridge-out",
                  "server": "$gatewayIp",
                  "server_port": $proxyPort,
                  "version": "5"
                }
                """.trimIndent()
            }

            // Step 3: sing-box config JSON
            val configJson = """
            {
              "log": {
                "level": "warn",
                "timestamp": true
              },
              "dns": {
                "fakeip": {
                  "enabled": true,
                  "inet4_range": "198.18.0.0/15"
                },
                "servers": [
                  {
                    "tag": "dns-remote",
                    "address": "tcp://8.8.8.8",
                    "detour": "bridge-out"
                  },
                  {
                    "tag": "dns-fakeip",
                    "address": "fakeip"
                  },
                  {
                    "tag": "dns-direct",
                    "address": "1.1.1.1",
                    "detour": "direct"
                  }
                ],
                "rules": [
                  {
                    "inbound": ["tun-in"],
                    "server": "dns-fakeip"
                  }
                ],
                "strategy": "prefer_ipv4"
              },
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "interface_name": "tun0",
                  "inet4_address": "172.20.0.1/30",
                  "inet6_address": "fdfe:dcba:9876::1/126",
                  "mtu": 1360,
                  "auto_route": true,
                  "strict_route": true,
                  "stack": "gvisor",
                  "sniff": true,
                  "sniff_override_destination": true
                }
              ],
              "outbounds": [
                $bridgeOutboundJson,
                {
                  "type": "dns",
                  "tag": "dns-out"
                },
                {
                  "type": "direct",
                  "tag": "direct"
                },
                {
                  "type": "block",
                  "tag": "block-out"
                }
              ],
              "route": {
                "auto_detect_interface": true,
                "final": "bridge-out",
                "rules": [
                  {
                    "protocol": "dns",
                    "action": "hijack-dns"
                  },
                  {
                    "port": [53],
                    "action": "hijack-dns"
                  },
                  {
                    "port": [853],
                    "outbound": "block-out"
                  },
                  {
                    "port": [443],
                    "network": "udp",
                    "outbound": "block-out"
                  },
                  {
                    "ip_cidr": [
                      "198.18.0.0/15"
                    ],
                    "outbound": "bridge-out"
                  },
                  {
                    "ip_cidr": [
                      "10.0.0.0/8",
                      "172.16.0.0/12",
                      "192.168.0.0/16",
                      "127.0.0.0/8",
                      "169.254.0.0/16"
                    ],
                    "outbound": "direct"
                  },
                  {
                    "ip_is_private": true,
                    "outbound": "direct"
                  }
                ]
              }
            }
            """.trimIndent()

            // Step 4: Create platform interface
            platformInterface = BoxPlatformInterface(applicationContext, this)

            // Step 5: Check config validity
            try {
                Libbox.checkConfig(configJson)
            } catch (e: Exception) {
                Log.e(TAG, "Config check failed: ${e.message}")
            }

            // Step 6: Create BoxService
            val service = Libbox.newService(configJson, platformInterface!!)
            boxService = service

            isActive = true
            startTimestamp = System.currentTimeMillis()

            // Step 7: Start service in background thread
            boxThread = Thread({
                try {
                    cancelDisconnectTimeout()
                    acquireLocks()
                    
                    broadcastState(STATE_CONNECTED, null)
                    updateNotification("Proxy Köprüsü Aktif ($proxyProtocol · $gatewayIp:$proxyPort)")
                    startWifiDirectKeepAlive(gatewayIp)
                    service.start()
                } catch (e: Throwable) {
                    Log.e(TAG, "Box service error: ${e.message}", e)
                    if (isActive) {
                        mainHandler.post {
                            val prefs = getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE)
                            val shouldAuto = prefs.getBoolean("should_auto_connect", true)
                            val currentGatewayIp = getGatewayIp()
                            if (shouldAuto) {
                                broadcastState(STATE_CONNECTING, "Motor hatası. Yeniden bağlanılıyor...")
                                stopVpnEngineOnly()
                                
                                releaseLocks()
                                startDisconnectTimeout()
                                
                                mainHandler.removeCallbacks(retryRunnable)
                                mainHandler.postDelayed(retryRunnable, 500)
                            } else {
                                broadcastState(STATE_DISCONNECTED, "Köprü motor hatası: ${e.message}")
                                stopVpn()
                            }
                        }
                    }
                }
            }, "sing-box-bridge").apply {
                isDaemon = true
                start()
            }

            // Step 8: Start connection monitor loop
            mainHandler.postDelayed(checkRunnable, 5000)

        } catch (e: Throwable) {
            Log.e(TAG, "Failed to run VPN engine: ${e.message}", e)
            val prefs = getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE)
            val shouldAuto = prefs.getBoolean("should_auto_connect", true)
            if (shouldAuto) {
                val currentGatewayIp = getGatewayIp()
                broadcastState(STATE_CONNECTING, "Bağlantı hatası. Yeniden deneniyor...")
                
                releaseLocks()
                startDisconnectTimeout()
                
                mainHandler.removeCallbacks(retryRunnable)
                mainHandler.postDelayed(retryRunnable, 500)
            } else {
                broadcastState(STATE_DISCONNECTED, "VPN başlatma hatası: ${e.message}")
                stopVpn()
            }
        }
    }

    private data class DetectedProxy(val port: Int, val protocol: String)

    private fun detectActiveProxy(ip: String): DetectedProxy? {
        val prefs = getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE)

        // 1. Check optional manual override (Clash Verge style manual lock)
        if (prefs.getBoolean("manual_mode", false)) {
            val manualPort = prefs.getInt("manual_port", 0)
            if (manualPort in 1..65535) {
                val manualProto = prefs.getString("manual_protocol", "AUTO") ?: "AUTO"
                if (manualProto == "SOCKS5" || manualProto == "HTTP") {
                    if (checkProxyReachable(ip, manualPort)) {
                        return DetectedProxy(manualPort, manualProto)
                    }
                    return null
                } else {
                    val detected = probeProxyProtocol(ip, manualPort, 800)
                    if (detected != null) return DetectedProxy(manualPort, detected)
                    if (checkProxyReachable(ip, manualPort)) return DetectedProxy(manualPort, "SOCKS5")
                    return null
                }
            }
        }

        // 2. Phase 1: Parallel probe of last used + priority ports (instant discovery)
        val priorityList = ArrayList<Int>()
        val lastPort = prefs.getInt("last_detected_port", 0)
        if (lastPort in 1..65535) priorityList.add(lastPort)
        if (detectedPort in 1..65535 && !priorityList.contains(detectedPort)) priorityList.add(detectedPort)
        for (p in PRIORITY_PORTS) {
            if (!priorityList.contains(p)) priorityList.add(p)
        }

        val phase1Results = java.util.concurrent.ConcurrentHashMap<Int, String>()
        val phase1Exec = java.util.concurrent.Executors.newFixedThreadPool(24)
        val phase1Latch = java.util.concurrent.CountDownLatch(priorityList.size)
        for (port in priorityList) {
            phase1Exec.execute {
                try {
                    val proto = probeProxyProtocol(ip, port, 350)
                    if (proto != null) {
                        phase1Results[port] = proto
                    }
                } finally {
                    phase1Latch.countDown()
                }
            }
        }
        try {
            phase1Latch.await(2400, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {}
        phase1Exec.shutdownNow()

        // Prefer SOCKS5 over HTTP according to priority order
        for (port in priorityList) {
            if (phase1Results[port] == "SOCKS5") {
                Log.i(TAG, "Phase 1 found SOCKS5 proxy at $ip:$port")
                return DetectedProxy(port, "SOCKS5")
            }
        }
        for (port in priorityList) {
            if (phase1Results[port] == "HTTP") {
                Log.i(TAG, "Phase 1 found HTTP proxy at $ip:$port")
                return DetectedProxy(port, "HTTP")
            }
        }

        // 3. Phase 2: Full dynamic port scan (1024..65535) for any custom sharing port
        Log.i(TAG, "Phase 1 found no proxy on $ip, starting full dynamic port discovery...")
        val fastRst = isFastRejectNetwork(ip)
        val connectTimeout = if (fastRst) 100 else 160
        val maxScanMs = if (fastRst) 4200L else 2200L
        val maxPort = if (fastRst) 65535 else 15000

        val prioritySet = priorityList.toHashSet()
        val foundSocks = java.util.concurrent.atomic.AtomicReference<DetectedProxy?>(null)
        val foundHttp = java.util.concurrent.atomic.AtomicReference<DetectedProxy?>(null)
        val stopScan = java.util.concurrent.atomic.AtomicBoolean(false)
        val deadline = System.currentTimeMillis() + maxScanMs
        val nextPort = java.util.concurrent.atomic.AtomicInteger(1024)

        val workerCount = 64
        val phase2Exec = java.util.concurrent.Executors.newFixedThreadPool(workerCount)
        val phase2Latch = java.util.concurrent.CountDownLatch(workerCount)

        for (w in 0 until workerCount) {
            phase2Exec.execute {
                try {
                    while (!stopScan.get() && System.currentTimeMillis() < deadline) {
                        val port = nextPort.getAndIncrement()
                        if (port > maxPort) break
                        if (prioritySet.contains(port)) continue

                        val proto = probeProxyProtocol(ip, port, connectTimeout)
                        if (proto == "SOCKS5") {
                            foundSocks.compareAndSet(null, DetectedProxy(port, "SOCKS5"))
                            stopScan.set(true)
                            break
                        } else if (proto == "HTTP") {
                            foundHttp.compareAndSet(null, DetectedProxy(port, "HTTP"))
                        }
                    }
                } finally {
                    phase2Latch.countDown()
                }
            }
        }

        try {
            phase2Latch.await(maxScanMs + 300, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {}
        stopScan.set(true)
        phase2Exec.shutdownNow()

        val result = foundSocks.get() ?: foundHttp.get()
        if (result != null) {
            Log.i(TAG, "Phase 2 dynamically discovered ${result.protocol} proxy at $ip:${result.port}")
        }
        return result
    }

    private fun isFastRejectNetwork(ip: String): Boolean {
        val testPorts = intArrayOf(65431, 65432)
        for (p in testPorts) {
            val start = System.currentTimeMillis()
            var s: Socket? = null
            try {
                s = Socket()
                try { protect(s) } catch (_: Exception) {}
                s.connect(InetSocketAddress(ip, p), 180)
                return true
            } catch (e: java.net.ConnectException) {
                if (System.currentTimeMillis() - start < 90) return true
            } catch (_: Exception) {
            } finally {
                try { s?.close() } catch (_: Exception) {}
            }
        }
        return false
    }

    private fun probeProxyProtocol(ip: String, port: Int, connectTimeoutMs: Int): String? {
        // 1. Test SOCKS5 (No-Auth greeting: 0x05 0x01 0x00 -> expects 0x05 0x00)
        var sock: Socket? = null
        var tcpOpen = false
        try {
            sock = Socket()
            try { protect(sock) } catch (_: Exception) {}
            sock.connect(InetSocketAddress(ip, port), connectTimeoutMs)
            tcpOpen = true
            sock.soTimeout = 450
            val out = sock.getOutputStream()
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val inp = sock.getInputStream()
            val buf = ByteArray(2)
            val n = inp.read(buf)
            if (n >= 2 && buf[0] == 0x05.toByte() && buf[1] == 0x00.toByte()) {
                return "SOCKS5"
            }
        } catch (_: Exception) {
            if (!tcpOpen) return null
        } finally {
            try { sock?.close() } catch (_: Exception) {}
        }

        if (!tcpOpen) return null

        // 2. TCP port is open but not SOCKS5 -> test HTTP CONNECT proxy
        var httpSock: Socket? = null
        try {
            httpSock = Socket()
            try { protect(httpSock) } catch (_: Exception) {}
            httpSock.connect(InetSocketAddress(ip, port), connectTimeoutMs)
            httpSock.soTimeout = 1300
            val out = httpSock.getOutputStream()
            out.write("CONNECT 1.1.1.1:443 HTTP/1.1\r\nHost: 1.1.1.1:443\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val reader = java.io.BufferedReader(java.io.InputStreamReader(httpSock.getInputStream()))
            val statusLine = reader.readLine() ?: return null
            if (statusLine.startsWith("HTTP/1.", ignoreCase = true) &&
                (statusLine.contains(" 200 ") ||
                 statusLine.contains(" 502 ") ||
                 statusLine.contains(" 503 ") ||
                 statusLine.contains("connection established", ignoreCase = true))
            ) {
                return "HTTP"
            }
        } catch (_: Exception) {
        } finally {
            try { httpSock?.close() } catch (_: Exception) {}
        }
        return null
    }

    private fun checkProxyReachable(ip: String, port: Int = detectedPort): Boolean {
        if (port <= 0) return false
        var socket: Socket? = null
        return try {
            socket = Socket()
            try { protect(socket) } catch (_: Exception) {}
            socket.connect(InetSocketAddress(ip, port), 2000)
            true
        } catch (e: Exception) {
            false
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun stopVpn() {
        Log.d(TAG, "=== stopVpn called ===")
        isActive = false
        startTimestamp = 0L
        mainHandler.removeCallbacks(checkRunnable)
        mainHandler.removeCallbacks(retryRunnable)
        cancelDisconnectTimeout()

        Thread({
            stopVpnEngineOnly()
            releaseLocks()

            mainHandler.post {
                if (connectionState != STATE_DISCONNECTED) {
                    broadcastState(STATE_DISCONNECTED, null)
                }
                safeStopSelf()
            }
        }, "vpn-stop-thread").start()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d(TAG, "=== onTaskRemoved ===")
        val prefs = getSharedPreferences("mproxy_bridge_prefs", Context.MODE_PRIVATE)
        val shouldAuto = prefs.getBoolean("should_auto_connect", true)
        if (shouldAuto) {
            val restartServiceIntent = Intent(applicationContext, this.javaClass).apply {
                setPackage(packageName)
                action = ACTION_START
            }
            val restartServicePendingIntent = PendingIntent.getService(
                applicationContext, 1, restartServiceIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmService = applicationContext.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmService.setAndAllowWhileIdle(
                        android.app.AlarmManager.RTC_WAKEUP,
                        System.currentTimeMillis() + 1000,
                        restartServicePendingIntent
                    )
                } else {
                    alarmService.set(
                        android.app.AlarmManager.RTC_WAKEUP,
                        System.currentTimeMillis() + 1000,
                        restartServicePendingIntent
                    )
                }
                Log.d(TAG, "Scheduled service restart via AlarmManager in 1s")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to schedule restart alarm: ${e.message}")
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        Log.d(TAG, "=== onDestroy ===")
        unregisterNetworkCallback()
        stopVpn()
        super.onDestroy()
    }

    private fun safeStopSelf() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        try { stopSelf() } catch (_: Exception) {}
    }

    private fun broadcastState(state: Int, error: String?) {
        connectionState = state
        isActive = (state == STATE_CONNECTED || state == STATE_CONNECTING)
        if (!isActive) {
            lastIpAddress = null
        }
        try {
            val intent = Intent("com.mproxy.bridge.VPN_STATE").apply {
                setPackage(packageName)
                putExtra("state", state)
                putExtra("active", state == STATE_CONNECTED || state == STATE_CONNECTING)
                putExtra("startTimestamp", startTimestamp)
                putExtra("lastIpAddress", lastIpAddress)
                putExtra("detectedPort", detectedPort)
                putExtra("detectedProtocol", detectedProtocol)
                error?.let { putExtra("error", it) }
            }
            sendBroadcast(intent)
        } catch (e: Exception) {
            Log.e(TAG, "broadcastState error: ${e.message}")
        }

        // Widget'ı da güncelle
        try {
            MProxyBridgeWidgetProvider.triggerUpdate(applicationContext)
        } catch (e: Exception) {
            Log.e(TAG, "Widget güncelleme hatası: ${e.message}")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "M-Proxy Bridge Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "M-Proxy Köprü VPN Servisi Bildirimi"
                setShowBadge(false)
            }
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("M-Proxy Bridge")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
        }

    private fun updateNotification(text: String) {
        try {
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.notify(NOTIFICATION_ID, createNotification(text))
        } catch (_: Exception) {}
    }

    private fun showDisconnectionNotification() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
                .setContentTitle("M-Proxy Bridge Bağlantısı Kesildi")
                .setContentText("Ana telefon hotspot bağlantısı kapandığı için VPN durduruldu.")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.notify(NOTIFICATION_ID + 10, builder.build())
        } catch (_: Exception) {}
    }
}
