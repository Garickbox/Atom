package com.garickbox.atom

import android.content.Context
import android.content.SharedPreferences
import com.mesh.core.InAppLogger
import com.mesh.core.MeshNode
import com.mesh.core.WifiDirectManager
import android.net.wifi.p2p.WifiP2pDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

object AtomController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)


    private lateinit var prefs: SharedPreferences
    @Volatile private var appCtx: android.content.Context? = null
    private var helloJob: Job? = null
    private var _meshNode: MeshNode? = null
    var wifiDirect: WifiDirectManager? = null
        private set

    val peers = MutableStateFlow<List<Peer>>(emptyList())
    val p2pPeers = MutableStateFlow<List<WifiP2pDevice>>(emptyList())
    val transferState = MutableStateFlow<TransferState>(TransferState.Idle)

    var myName: String = ""
    var myId: String = ""
    var lastPeer: Peer? = null
    @Volatile var appForeground: Boolean = false
    @Volatile var currentP2pFrequencyHz: Int = 0  // B121: 0=unknown, 2412/5180 MHz после connect
    @Volatile var nfcFlowActive: Boolean = false   // B188: NFC-flow → skip continuousDiscover (axiom#212)
    @Volatile var hotspotReservation: android.net.wifi.WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile var qrP2pChannel: android.net.wifi.p2p.WifiP2pManager.Channel? = null
    var onKnownPeersUpdated: ((List<KnownP2pPeer>) -> Unit)? = null

    fun closeHotspot() {
        try { hotspotReservation?.close() } catch (_: Exception) {}
        hotspotReservation = null
    }

    fun closeQrP2pChannel() {
        val ch = qrP2pChannel
        qrP2pChannel = null
        if (ch != null && android.os.Build.VERSION.SDK_INT >= 27) {
            try { ch.close() } catch (_: Exception) {}
        }
    }

    fun defaultP2pConnectedHandler(conn: WifiDirectManager.P2PConnection) {
        currentP2pFrequencyHz = conn.frequencyHz
        val bandStr = when {
            conn.frequencyHz >= 5000 -> "5 GHz"
            conn.frequencyHz >= 2400 -> "2.4 GHz"
            else -> "unknown"
        }
        InAppLogger.d(
            "AtomController",
            "p2p connected isGO=${conn.isGroupOwner} goIp=${conn.groupOwnerAddress} band=$bandStr (${conn.frequencyHz} MHz)"
        )
        if (!conn.isGroupOwner && conn.groupOwnerAddress.isNotBlank()) {
            _meshNode?.sendHello(conn.groupOwnerAddress)
            InAppLogger.d("AtomController", "HELLO → GO ${conn.groupOwnerAddress}")
        }
    }

    fun resetWifiDirectCallbacks() {
        val wd = wifiDirect ?: return
        wd.onConnected = ::defaultP2pConnectedHandler
        wd.onPeersChanged = null
        wd.onError = null
    }

    val meshNode: MeshNode? get() = _meshNode

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("atom", Context.MODE_PRIVATE)
        appCtx = ctx.applicationContext
        myId = prefs.getString("my_id", null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString("my_id", it).apply()
        }
        myName = prefs.getString("my_name", "") ?: ""
        lastPeer = prefs.getString("last_peer_id", null)?.let {
            Peer(
                id = it,
                name = prefs.getString("last_peer_name", "?") ?: "?",
                ip = prefs.getString("last_peer_ip", "") ?: "",
                mac = prefs.getString("last_peer_mac", "") ?: ""
            )
        }

        val node = MeshNode(ctx.applicationContext).apply {
            this.myId = this@AtomController.myId
            this.myName = this@AtomController.myName
            this.onHello = { info ->
                if (info.peerId != this@AtomController.myId) {
                    // B75#13: atomic update — параллельные HELLO не теряют пиров
                    peers.update { current ->
                        current.toMutableList().apply {
                            removeAll { it.id == info.peerId }
                            add(Peer(info.peerId, info.name, info.ip))
                        }
                    }
                }
            }
            this.onFileOffer = { offer ->
                FileReceiver.onOffer(offer, ctx.applicationContext)
            }
            this.onFileCancel = { tid ->
                FileReceiver.onCancel(ctx.applicationContext, tid)
            }
            this.onFilePause = { tid ->
                FileReceiver.onPause(ctx.applicationContext, tid)
            }
        }
        node.start()
        _meshNode = node

        val wd = WifiDirectManager(ctx.applicationContext)
        wd.init()
        // P2P: после подключения клиент шлёт HELLO на IP Group Owner
        wd.onConnected = ::defaultP2pConnectedHandler
        wifiDirect = wd

        // B11.2-fix: автосохранение MAC всех найденных/подключённых пиров.
        // Работает всегда: и когда мы инициируем, и когда к нам подключаются.
        wd.persistentOnPeersChanged = { p2pPeers ->
            try { this@AtomController.p2pPeers.value = p2pPeers.toList() } catch (_: Exception) {}
            try {
                p2pPeers.forEach { p ->
                    if (p.deviceAddress.isNotBlank()) {
                        saveKnownP2pPeer(p.deviceAddress, p.deviceName)
                    }
                }
            } catch (e: Exception) {
                InAppLogger.d("AtomController", "persistent peers save error: ${e.message}")
            }
        }

        // Подписываемся на lifecycle: пока Атом открыт — периодически
        // делаем себя видимым через Wi-Fi Direct
        try {
            androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : androidx.lifecycle.DefaultLifecycleObserver {
                    override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
                        InAppLogger.d("AtomController", "app foreground → start discover loop")
                        appForeground = true
                        try { AtomQSTile.requestUpdate(ctx.applicationContext) } catch (_: Exception) {}
                        startContinuousP2P()
                        startContinuousHello()
                    }
                    override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
                        InAppLogger.d("AtomController", "app background → stop discover loop")
                        appForeground = false
                        try { AtomQSTile.requestUpdate(ctx.applicationContext) } catch (_: Exception) {}
                        stopContinuousP2P()
                        stopContinuousHello()
                    }
                }
            )
        } catch (e: Exception) {
            InAppLogger.d("AtomController", "lifecycle observer error: ${e.message}")
        }


        InAppLogger.d("AtomController", "init, myId=$myId, myName=$myName")

        // B11: обновление виджета при каждом изменении transferState
        try {
            scope.launch {
                transferState.collect { st ->
                    try {
                        val label = when (st) {
                            is TransferState.Idle -> "IDLE"
                            is TransferState.Running -> "RUNNING " + st.fileIndex + "/" + st.fileCount + " " + st.bytesSent + "/" + st.bytesTotal
                            is TransferState.Paused -> "PAUSED " + st.fileIndex + "/" + st.fileCount
                            is TransferState.Success -> "SUCCESS files=" + st.fileCount
                            is TransferState.Failed -> "FAILED " + st.reason
                            is TransferState.UpdatePending -> "UPDATE " + st.versionCode
                            else -> "?"
                        }
                        com.mesh.core.InAppLogger.state(label)
                    } catch (_: Exception) {}
                    if (st is TransferState.Success && PlaylistManager.pendingClearOnSuccess) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            PlaylistManager.clear()
                        }
                    }
                    try { AtomWidgetCompactProvider.refresh(ctx.applicationContext) } catch (_: Exception) {}
                    try { AtomWidgetUltraProvider.refresh(ctx.applicationContext) } catch (_: Exception) {}
                    try { AtomQSTile.requestUpdate(ctx.applicationContext) } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            InAppLogger.d("AtomController", "widget watch error: ${e.message}")
        }
    }

    fun saveMyName(name: String) {
        myName = name
        prefs.edit().putString("my_name", name).apply()
        _meshNode?.myName = name
        InAppLogger.d("AtomController", "saveMyName: $name")
    }

    fun saveLastPeer(peer: Peer) {
        lastPeer = peer
        prefs.edit()
            .putString("last_peer_id", peer.id)
            .putString("last_peer_name", peer.name)
            .putString("last_peer_ip", peer.ip)
            .putString("last_peer_mac", peer.mac)
            .apply()
    }

    // B11.2: история известных P2P пиров (Quick Connect)
    data class KnownP2pPeer(
        val mac: String,
        val name: String,
        val lastConnectedMs: Long
    )

    private val knownP2pLock = Any()

    fun getKnownP2pPeers(): List<KnownP2pPeer> {
        synchronized(knownP2pLock) {
            val raw = prefs.getString("known_p2p_peers", null) ?: return emptyList()
            return try {
                val arr = org.json.JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val mac = o.optString("mac", "")
                    if (mac.isBlank()) return@mapNotNull null
                    KnownP2pPeer(
                        mac = mac,
                        name = o.optString("name", "?"),
                        lastConnectedMs = o.optLong("ts", 0L)
                    )
                }.sortedByDescending { it.lastConnectedMs }
            } catch (_: Exception) { emptyList() }
        }
    }

    fun saveKnownP2pPeer(mac: String, name: String) {
        if (mac.isBlank()) return
        synchronized(knownP2pLock) {
            val actualName = name.ifBlank { "Устройство ${mac.takeLast(5)}" }
            val current = getKnownP2pPeers().toMutableList()
            // B11.3 dedup: не спамить prefs если MAC тот же и прошло <5 мин
            val existing = current.find { it.mac == mac }
            val now = System.currentTimeMillis()
            if (existing != null && existing.name == actualName &&
                now - existing.lastConnectedMs < 5 * 60 * 1000L) {
                return
            }
            current.removeAll { it.mac == mac }
            current.add(0, KnownP2pPeer(mac, actualName, now))
            val top = current.take(10)
            val arr = org.json.JSONArray()
            top.forEach { p ->
                arr.put(org.json.JSONObject().apply {
                    put("mac", p.mac)
                    put("name", p.name)
                    put("ts", p.lastConnectedMs)
                })
            }
            prefs.edit().putString("known_p2p_peers", arr.toString()).apply()
            InAppLogger.d("AtomController", "known_peer saved: $actualName ($mac)")
            try { onKnownPeersUpdated?.invoke(top.take(3)) } catch (_: Exception) {}
        }
    }

    /** B108: удаление peer из known (Settings) */
    fun removeKnownP2pPeer(mac: String) {
        synchronized(knownP2pLock) {
            val current = getKnownP2pPeers().toMutableList()
            current.removeAll { it.mac == mac }
            val arr = org.json.JSONArray()
            current.forEach { p ->
                arr.put(org.json.JSONObject().apply {
                    put("mac", p.mac); put("name", p.name); put("ts", p.lastConnectedMs)
                })
            }
            prefs.edit().putString("known_p2p_peers", arr.toString()).apply()
            InAppLogger.d("AtomController", "B108: removed peer $mac")
            try { onKnownPeersUpdated?.invoke(current.take(3)) } catch (_: Exception) {}
        }
    }

    /** Удалить устройство как из списка живых UDP/LAN пиров, так и из истории P2P MAC. */
    fun forgetPeer(peer: Peer) {
        if (peer.mac.isNotBlank()) {
            removeKnownP2pPeer(peer.mac)
        }
        peers.update { list ->
            list.filterNot {
                (peer.id.isNotBlank() && it.id == peer.id) ||
                    (peer.ip.isNotBlank() && it.ip == peer.ip) ||
                    (peer.mac.isNotBlank() && it.mac == peer.mac)
            }
        }
        val lp = lastPeer
        if (lp != null && ((peer.id.isNotBlank() && lp.id == peer.id) || (peer.ip.isNotBlank() && lp.ip == peer.ip))) {
            lastPeer = null
        }
        InAppLogger.d("AtomController", "forgetPeer: ${peer.name} (${peer.ip})")
    }

    fun hasName(): Boolean = myName.isNotBlank()


    private fun startContinuousHello() {
        if (helloJob?.isActive == true) return
        helloJob = scope.launch {
            InAppLogger.d("AtomController", "B133: startContinuousHello RUN")
            kotlinx.coroutines.delay(500L)
            while (true) {
                try {
                    val activeIp = lastPeer?.ip ?: ""
                    if (transferActive && activeIp.isNotBlank()) {
                        // B226 axiom#400: во время transfer — unicast (broadcast → ENETUNREACH на p2p0)
                        _meshNode?.sendHello(activeIp)
                        InAppLogger.d("AtomController", "B133: HELLO → $activeIp (unicast during transfer)")
                    } else {
                        val bcast = subnetBroadcastIp()
                        if (bcast != null) {
                            _meshNode?.sendHello(bcast)
                            InAppLogger.d("AtomController", "B133: HELLO → $bcast")
                        }
                    }
                } catch (e: Exception) {
                    InAppLogger.d("AtomController", "B133: hello loop: ${e.message}")
                }
                kotlinx.coroutines.delay(10_000L)
            }
        }
    }

    private fun stopContinuousHello() {
        helloJob?.cancel()
        helloJob = null
        InAppLogger.d("AtomController", "B133: continuousHello stopped")
    }

    private fun subnetBroadcastIp(): String? {
        try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            if (ifaces != null) {
                while (ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    for (ia in nif.interfaceAddresses) {
                        val addr = ia.address
                        val bcast = ia.broadcast
                        if (addr is java.net.Inet4Address && bcast != null && !bcast.isAnyLocalAddress) {
                            val host = bcast.hostAddress
                            if (!host.isNullOrBlank()) return host
                        }
                    }
                }
            }
        } catch (e: Exception) {
            InAppLogger.d("AtomController", "nic broadcast fallback: ${e.message}")
        }
        return try {
            val wm = appCtx?.getSystemService(Context.WIFI_SERVICE)
                as? android.net.wifi.WifiManager ?: return null
            @Suppress("DEPRECATION")
            val dhcp = wm.dhcpInfo ?: return "255.255.255.255"
            val ip = dhcp.ipAddress
            val mask = dhcp.netmask
            if (ip == 0 || mask == 0) return "255.255.255.255"
            val bcast = (ip and mask) or mask.inv()
            String.format("%d.%d.%d.%d",
                bcast and 0xff,
                (bcast shr 8) and 0xff,
                (bcast shr 16) and 0xff,
                (bcast shr 24) and 0xff)
        } catch (e: Exception) {
            InAppLogger.d("AtomController", "subnetBroadcastIp: ${e.message}")
            null
        }
    }

    /** B194: resume continuousDiscover ТОЛЬКО если idle (axiom#225) */
    fun resumeContinuousIfIdle() {
        if (appForeground && !transferActive && !nfcFlowActive) {
            try {
                wifiDirect?.startContinuousDiscover()
                com.mesh.core.InAppLogger.nfc("AtomController", "B194: resume continuousDiscover (idle)")
            } catch (_: Exception) {}
        } else {
            com.mesh.core.InAppLogger.nfc("AtomController",
                "B194: skip resume (fg=$appForeground active=$transferActive nfc=$nfcFlowActive)")
        }
    }

    private fun startContinuousP2P() {
        if (transferActive) {
            com.mesh.core.InAppLogger.d("AtomController", "skip continuous — transfer active")
            return
        }
        if (nfcFlowActive) {
            com.mesh.core.InAppLogger.nfc("AtomController", "B188: skip continuousDiscover — NFC flow active")
            return
        }
        InAppLogger.d("AtomController", "app foreground → start continuous P2P discover")
        wifiDirect?.startContinuousDiscover()
    }

    private fun stopContinuousP2P() {
        InAppLogger.d("AtomController", "app background → stop continuous P2P discover")
        wifiDirect?.stopContinuousDiscover()
    }


    // B75#12: AtomicInteger counter — sender+receiver могут быть активны параллельно
    private val _transferActive = java.util.concurrent.atomic.AtomicInteger(0)
    val transferActive: Boolean get() = _transferActive.get() > 0

    fun setTransferActive(active: Boolean) {
        // B478 axiom#478: atomic decrement with clamp — no unconditional set(0) race
        if (active) _transferActive.incrementAndGet()
        else _transferActive.updateAndGet { if (it > 0) it - 1 else 0 }
        // B141: discoverPeers на HyperOS/MIUI рубит wlan0 на 5-10 сек → UDP ENETUNREACH → FILE_OFFER timeout.
        // Паузим background P2P discover пока идёт transfer (sender или receiver).
        try { wifiDirect?.suppressDiscover = _transferActive.get() > 0 } catch (_: Exception) {}
        com.mesh.core.InAppLogger.d("AtomController",
            "transferActive count=${_transferActive.get()} suppressDiscover=${_transferActive.get() > 0}")
    }

}

