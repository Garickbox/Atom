package com.mesh.core
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat

class WifiDirectManager(private val ctx: Context) {

    data class P2PConnection(
        val isGroupOwner: Boolean,
        val groupOwnerAddress: String,
        val groupFormed: Boolean,
        val frequencyHz: Int = 0  // B121: 0 = unknown (API<29 или до connect), иначе 2412/5180 MHz
    )

    var onPeersChanged: ((List<WifiP2pDevice>) -> Unit)? = null
    // B11.2-fix: постоянный слушатель — работает даже когда Activity не открыт
    var persistentOnPeersChanged: ((List<WifiP2pDevice>) -> Unit)? = null
    @Volatile var suppressDiscover: Boolean = false  // B141: skip background discover при transfer
    @Volatile private var lastGroupValid: Boolean = false
    @Volatile private var lastGroupAt: Long = 0L

    /**
     * B173a: real check — requestGroupInfo + NetworkInterface sanity.
     * Старый time-based heuristic давал false-positive → fast-reinvoke на мёртвую группу → BUSY (axiom#161).
     */
    @Deprecated("B173a: use checkGroupAlive(callback)")
    fun hasActiveGroup(): Boolean = lastGroupValid && (System.currentTimeMillis() - lastGroupAt) < 60_000L

    fun checkGroupAlive(onResult: (Boolean) -> Unit) {
        val ch = channel
        if (ch == null) { onResult(false); return }
        // 1. sync NetworkInterface sanity (HyperOS p2p0 UP без IP после teardown)
        val p2pUp = try {
            java.net.NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.name.startsWith("p2p") && it.isUp }
                .any { ni -> ni.inetAddresses.asSequence().any { !it.isLoopbackAddress } }
        } catch (_: Exception) { false }
        if (!p2pUp) {
            InAppLogger.nfc("WifiDirect", "B173a: p2p iface DOWN → dead")
            onResult(false); return
        }
        // 2. requestGroupInfo — source of truth (свежее чем requestConnectionInfo cache)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        scope.launch {
            kotlinx.coroutines.delay(2000L)
            if (done.compareAndSet(false, true)) {
                InAppLogger.nfc("WifiDirect", "B173a: requestGroupInfo timeout 2s → dead")
                onResult(false)
            }
        }
        try {
            manager?.requestGroupInfo(ch) { group ->
                if (done.compareAndSet(false, true)) {
                    val alive = group != null
                    InAppLogger.nfc("WifiDirect", "B173a: requestGroupInfo → ${if (alive) "ALIVE" else "DEAD"}")
                    onResult(alive)
                }
            } ?: onResult(false)
        } catch (e: Exception) {
            if (done.compareAndSet(false, true)) {
                InAppLogger.nfc("WifiDirect:ERR", "B173a: requestGroupInfo ${e.message}")
                onResult(false)
            }
        }
    }
    var onConnected: ((P2PConnection) -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onP2pStateChanged: ((Boolean) -> Unit)? = null

    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var initialized = false
    private var continuousJob: Job? = null
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO
    )

    fun isP2pEnabled(): Boolean {
        return try {
            val m = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            m != null
        } catch (_: Exception) { false }
    }

    @SuppressLint("MissingPermission")
    fun init() {
        if (initialized) return
        try {
            manager = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            if (manager == null) {
                InAppLogger.nfc("WifiDirect", "no WifiP2pManager")
                onError?.invoke("Wi-Fi Direct не поддерживается")
                return
            }
            channel = manager!!.initialize(ctx, Looper.getMainLooper()) {
                InAppLogger.nfc("WifiDirect", "channel disconnected")
            }
            if (channel == null) {
                InAppLogger.nfc("WifiDirect", "channel null")
                onError?.invoke("Не удалось инициализировать channel")
                return
            }

            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
            }
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) = handleIntent(intent)
            }
            receiver = r
            if (Build.VERSION.SDK_INT >= 33) {
                // EXPORTED: системные broadcast'ы WifiP2pManager могут
                // не доставляться NOT_EXPORTED на некоторых OEM
                ctx.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(r, filter)
            }
            initialized = true
            InAppLogger.nfc("WifiDirect", "initialized")
        } catch (e: Exception) {
            InAppLogger.nfc("WifiDirect", "init error: ${e.message}")
            onError?.invoke("Ошибка P2P: ${e.message}")
        }
    }

    private fun handleIntent(intent: Intent) {
        when (intent.action) {
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                val enabled = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                InAppLogger.nfc("WifiDirect", "state changed: enabled=$enabled")
                onP2pStateChanged?.invoke(enabled)
            }
            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                InAppLogger.nfc("WifiDirect", "peers changed")
                try { requestPeers() } catch (e: Exception) {
                    InAppLogger.nfc("WifiDirect", "B110: requestPeers после dead channel: ${e.javaClass.simpleName}")
                }
            }
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                InAppLogger.nfc("WifiDirect", "connection changed")
                requestConnectionInfo()
            }
            WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                val d = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE,
                        WifiP2pDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
                }
                InAppLogger.nfc("WifiDirect", "this device: ${d?.deviceName ?: "?"} mac=${d?.deviceAddress ?: "?"}")
            }
        }
    }

    @Volatile private var lastPeerKey: String = ""

    @SuppressLint("MissingPermission")
    private fun requestPeers() {
        try {
            manager?.requestPeers(channel) { list ->
                val peers = list?.deviceList?.toList() ?: emptyList()
                // B22-log: логировать ВСЕГДА (не только при смене) — иначе "0" невидим
                InAppLogger.nfc("WifiDirect",
                    "requestPeers → ${peers.size}: ${peers.map { "${it.deviceName}/${it.deviceAddress}/${it.status}" }}")
                if (peers.isNotEmpty()) {
                    onPeersChanged?.invoke(peers)
                    persistentOnPeersChanged?.invoke(peers)
                }
            }
        } catch (e: Exception) {
            InAppLogger.nfc("WifiDirect",
                "requestPeers error: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestConnectionInfo() {
        try {
            manager?.requestConnectionInfo(channel) { info: WifiP2pInfo? ->
                if (info == null || !info.groupFormed) {
                    InAppLogger.nfc("WifiDirect", "group not formed")
                    lastGroupValid = false
                    onDisconnected?.invoke()
                    return@requestConnectionInfo
                }
                val ip = info.groupOwnerAddress?.hostAddress ?: ""
                val isGO = info.isGroupOwner
                // B121fix2: WifiP2pInfo НЕ содержит frequency.
                // Реальная частота — WifiP2pGroup.frequency (API 29+).
                if (Build.VERSION.SDK_INT >= 29) {
                    try {
                        manager?.requestGroupInfo(channel) { group ->
                            val hz = group?.frequency ?: 0
                            val bandStr = when {
                                hz >= 5000 -> "5 GHz (${hz} MHz)"
                                hz >= 2400 -> "2.4 GHz (${hz} MHz)"
                                hz > 0 -> "${hz} MHz"
                                else -> "unknown"
                            }
                            InAppLogger.nfc("WifiDirect",
                                "connected: isGO=$isGO goIp=$ip band=$bandStr")
                            lastGroupValid = true
                            lastGroupAt = System.currentTimeMillis()
                            onConnected?.invoke(P2PConnection(
                                isGroupOwner = isGO,
                                groupOwnerAddress = ip,
                                groupFormed = true,
                                frequencyHz = hz
                            ))
                        }
                    } catch (e: Exception) {
                        InAppLogger.nfc("WifiDirect",
                            "requestGroupInfo error: ${e.message}, freq=0 fallback")
                        lastGroupValid = true
                        lastGroupAt = System.currentTimeMillis()
                        onConnected?.invoke(P2PConnection(isGO, ip, true, 0))
                    }
                } else {
                    InAppLogger.nfc("WifiDirect",
                        "connected: isGO=$isGO goIp=$ip (API<29, freq unknown)")
                    onConnected?.invoke(P2PConnection(isGO, ip, true, 0))
                }
            }
        } catch (e: Exception) {
            InAppLogger.nfc("WifiDirect", "requestConnectionInfo error: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        if (manager == null || channel == null) {
            onError?.invoke("Wi-Fi Direct не инициализирован")
            return
        }
        try {
            // B16: НЕ вызываем removeGroup перед discover — иначе стирается
            // persistent group profile и framework не может сделать reinvoke
            // (fast reconnect ~1-2s вместо полного цикла 5-15s с GO Negotiation).
            InAppLogger.nfc("WifiDirect", "discoverPeers: skip removeGroup (keep persistent)")
            startDiscover()
        } catch (e: Exception) {
            InAppLogger.nfc("WifiDirect", "discoverPeers error: ${e.message}")
            onError?.invoke("Ошибка поиска: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startDiscover() {
        try {
            manager!!.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    InAppLogger.nfc("WifiDirect", "discover started → requestPeers now")
                    requestPeers()  // B22-log2: сразу, не ждать 12s tick
                }
                override fun onFailure(reason: Int) {
                    InAppLogger.nfc("WifiDirect", "discover failed: $reason → requestPeers anyway")
                    requestPeers()  // B22-log2: даже fail — что-то есть?
                    onError?.invoke("Поиск не начался (код $reason)")
                }
            })
        } catch (e: Exception) {
            InAppLogger.nfc("WifiDirect", "startDiscover error: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Пассивный discover — делает устройство видимым для других. */
    fun passiveDiscover() {
        if (manager == null || channel == null) return
        InAppLogger.nfc("WifiDirect", "passive discover starting")
        try {
            manager!!.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    InAppLogger.nfc("WifiDirect", "passive discover started (we are visible)")
                }
                override fun onFailure(reason: Int) {
                    InAppLogger.nfc("WifiDirect", "passive discover failed: $reason")
                }
            })
        } catch (e: Exception) {
            InAppLogger.nfc("WifiDirect", "passiveDiscover error: ${e.javaClass.simpleName}")
        }
    }

    @SuppressLint("MissingPermission")
    fun connectAsClient(mac: String) {
        // B172: Redmi всегда client — skip GO Negotiation (~3-5s)
        try {
            val ch = channel
            if (ch == null) { onError?.invoke("channel null"); return }
            val config = if (Build.VERSION.SDK_INT >= 29) {
                val c = android.net.wifi.p2p.WifiP2pConfig.Builder()
                    .setDeviceAddress(android.net.MacAddress.fromString(mac))
                    .setGroupOperatingBand(android.net.wifi.p2p.WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    .build()
                // B172fix: groupOwnerIntent — public field на WifiP2pConfig, не Builder
                @Suppress("DEPRECATION")
                c.groupOwnerIntent = 0
                c
            } else {
                @Suppress("DEPRECATION")
                android.net.wifi.p2p.WifiP2pConfig().apply {
                    deviceAddress = mac
                    groupOwnerIntent = 0
                }
            }
            InAppLogger.nfc("WifiDirect", "B172: connectAsClient $mac (intent=0, 5GHz)")
            manager!!.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { InAppLogger.nfc("WifiDirect", "B172: connectAsClient initiated") }
                override fun onFailure(reason: Int) {
                    InAppLogger.nfc("WifiDirect", "B172: connectAsClient failed $reason")
                    onError?.invoke("Connect failed (код $reason)")
                }
            })
        } catch (e: Exception) {
            InAppLogger.nfc("WifiDirect:ERR", "B172 connectAsClient: ${e.message}")
            onError?.invoke("Connect error: ${e.message}")
        }
    }

@SuppressLint("MissingPermission")
    fun connect(mac: String) {
        if (manager == null || channel == null) {
            onError?.invoke("Wi-Fi Direct не инициализирован")
            return
        }
        try {
            // B121: prefer 5 GHz (API 29+). Framework может игнорировать, если 5 GHz занят
            val config = if (Build.VERSION.SDK_INT >= 29) {
                // B121fix2: Builder.setDeviceAddress ожидает MacAddress, не String
                android.net.wifi.p2p.WifiP2pConfig.Builder()
                    .setDeviceAddress(android.net.MacAddress.fromString(mac))
                    .setGroupOperatingBand(android.net.wifi.p2p.WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                android.net.wifi.p2p.WifiP2pConfig().apply {
                    deviceAddress = mac
                }
            }
            InAppLogger.nfc("WifiDirect", "connect to $mac (B121: prefer 5GHz on API29+)")
            manager!!.connect(channel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    InAppLogger.nfc("WifiDirect", "connect initiated (system decides fresh vs reinvoke)")
                }
                override fun onFailure(reason: Int) {
                    InAppLogger.nfc("WifiDirect", "connect failed: $reason")
                    onError?.invoke("Connect failed (код $reason)")
                }
            })
        } catch (e: Exception) {
            InAppLogger.nfc("WifiDirect", "connect error: ${e.message}")
            onError?.invoke("Ошибка connect: ${e.message}")
        }
    }

    /**
     * Пробует выставить 5 GHz в WifiP2pConfig через reflection.
     * 3 стратегии: getMethod (public) → getDeclaredMethod (hidden) → Builder (API 30+).
     */
    /**
     * B16: явное «забыть группу» — стирает persistent profile.
     * Вызывать только из кнопки «Отключиться / Забыть устройство», НЕ из flow.
     */
    // ═══ B174b: dump P2P state для /p2p-* endpoints ═══
    @SuppressLint("MissingPermission")
    fun dumpGroupInfo(timeoutMs: Long = 2000L): String {
        val ch = channel ?: return "no channel"
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = StringBuilder()
        try {
            manager?.requestGroupInfo(ch) { group ->
                if (group == null) {
                    result.append("group=null")
                } else {
                    val pwdMask = if (group.passphrase.isNullOrBlank()) "" else "***"
                    val clients = group.clientList?.joinToString(",") { it.deviceAddress + "/" + it.deviceName } ?: ""
                    result.append("networkName=" + group.networkName +
                        " passphrase=" + pwdMask +
                        " isGO=" + group.isGroupOwner +
                        " freq=" + group.frequency +
                        " iface=" + (try { group.getInterface() ?: "?" } catch (_: Throwable) { "?" }) +
                        " clients=" + clients)
                }
                latch.countDown()
            } ?: result.append("manager null")
        } catch (e: Exception) {
            result.append("err: ${e.message}")
        }
        latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        return result.toString().ifBlank { "timeout (${timeoutMs}ms)" }
    }

    @SuppressLint("MissingPermission")
    fun dumpPeers(timeoutMs: Long = 2000L): String {
        val ch = channel ?: return "no channel"
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = StringBuilder()
        try {
            manager?.requestPeers(ch) { peerList ->
                val peers = peerList?.deviceList?.toList() ?: emptyList()
                if (peers.isEmpty()) result.append("peers=[]")
                else {
                    result.append("peers=" + peers.size + ": ")
                    result.append(peers.joinToString(" | ") { p ->
                        val nm = p.deviceName ?: "?"
                        val mac = p.deviceAddress ?: "?"
                        val st = p.status.toString()
                        val pt = try { p.primaryDeviceType ?: "?" } catch (_: Exception) { "?" }
                        nm + "/" + mac + "/status=" + st + "/primary=" + pt
                    })
                }
                latch.countDown()
            } ?: result.append("manager null")
        } catch (e: Exception) {
            result.append("err: ${e.message}")
        }
        latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        return result.toString().ifBlank { "timeout (${timeoutMs}ms)" }
    }

    @SuppressLint("MissingPermission")
    fun dumpConnection(timeoutMs: Long = 2000L): String {
        val ch = channel ?: return "no channel"
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = StringBuilder()
        try {
            manager?.requestConnectionInfo(ch) { info ->
                if (info == null) result.append("info=null")
                else result.append("groupFormed=${info.groupFormed} isGO=${info.isGroupOwner} " +
                    "goIp=${info.groupOwnerAddress?.hostAddress}")
                latch.countDown()
            } ?: result.append("manager null")
        } catch (e: Exception) {
            result.append("err: ${e.message}")
        }
        latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        return result.toString().ifBlank { "timeout (${timeoutMs}ms)" }
    }

    @SuppressLint("MissingPermission")
    fun forgetAllGroups() {
        lastGroupValid = false
        // B166a: fire-and-forget (для Settings «забыть»)
        try {
            channel?.let { ch ->
                manager?.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { InAppLogger.nfc("WifiDirect", "B166a: removeGroup OK") }
                    override fun onFailure(reason: Int) { InAppLogger.nfc("WifiDirect", "B166a: removeGroup fail $reason") }
                })
            }
        } catch (_: Exception) {}
    }

    /**
     * B168: async removeGroup + callback + 3s timeout fallback.
     * HyperOS needs 2-3s to actually tear down — fixed delay(500) insufficient.
     */
    @SuppressLint("MissingPermission")
    fun forgetAllGroupsAndThen(onDone: () -> Unit) {
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        var attempt = 0
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                InAppLogger.nfc("WifiDirect", "B170: forgetAll done → continue")
                onDone()
            }
        }
        fun tryRemove() {
            if (finished.get()) return
            attempt++
            if (attempt > 3) {
                InAppLogger.nfc("WifiDirect", "B170: removeGroup max 3 → continue")
                finishOnce(); return
            }
            try {
                val ch = channel
                if (ch == null) { finishOnce(); return }
                manager?.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        InAppLogger.nfc("WifiDirect", "B170: removeGroup OK (attempt $attempt)")
                        finishOnce()
                    }
                    override fun onFailure(reason: Int) {
                        if (reason == 2 && attempt < 3) {
                            InAppLogger.nfc("WifiDirect", "B170: removeGroup BUSY → retry 1s (attempt $attempt/3)")
                            scope.launch {
                                kotlinx.coroutines.delay(1000L)
                                tryRemove()
                            }
                        } else {
                            InAppLogger.nfc("WifiDirect", "B170: removeGroup fail $reason (attempt $attempt) → continue")
                            finishOnce()
                        }
                    }
                })
            } catch (e: Exception) {
                InAppLogger.nfc("WifiDirect:ERR", "B170 forgetAll: ${e.message}")
                finishOnce()
            }
        }
        tryRemove()
        scope.launch {
            kotlinx.coroutines.delay(8000L)
            if (!finished.get()) {
                InAppLogger.nfc("WifiDirect", "B170: forgetAll hard timeout 8s → continue")
                finishOnce()
            }
        }
    }

    /** B168: cancel any pending connect before retry */
    @SuppressLint("MissingPermission")
    fun cancelPendingConnect() {
        try {
            manager?.cancelConnect(channel, null)
            InAppLogger.nfc("WifiDirect", "B168: cancelConnect sent")
        } catch (_: Exception) {}
    }

    fun disconnect() {
        try {
            manager?.removeGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { InAppLogger.nfc("WifiDirect", "group removed (forget)") }
                override fun onFailure(reason: Int) {
                    InAppLogger.nfc("WifiDirect", "removeGroup failed: $reason")
                }
            })
        } catch (_: Exception) {}
    }

    /** Alias для явного «забыть устройство». Сейчас = disconnect(). */
    fun forgetGroup() = disconnect()

    /**
     * Постоянный discovery: каждые 12 сек вызываем discoverPeers + requestPeers.
     * Нужно потому что WIFI_P2P_PEERS_CHANGED_ACTION приходит ТОЛЬКО при
     * изменении списка — если peers=0 всегда, broadcast не приходит вообще.
     * Принудительный requestPeers решает проблему.
     */
    /**
     * B18.1: принудительный fresh connect — removeGroup + reconnect.
     * Вызывается когда reinvoke persistent group не сработал за 3 сек
     * (framework висит в status=INVITED, но соединение не формируется).
     */
    fun forceFreshConnect(mac: String) {
        if (manager == null || channel == null) return
        InAppLogger.nfc("WifiDirect", "forceFreshConnect: removeGroup + reconnect $mac")
        try {
            manager?.removeGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    InAppLogger.nfc("WifiDirect", "forceFresh: removeGroup OK, reconnect in 500ms")
                    scope.launch {
                        kotlinx.coroutines.delay(500L)
                        connect(mac)
                    }
                }
                override fun onFailure(reason: Int) {
                    InAppLogger.nfc("WifiDirect", "forceFresh: removeGroup failed $reason, reconnect anyway")
                    scope.launch {
                        kotlinx.coroutines.delay(500L)
                        connect(mac)
                    }
                }
            })
        } catch (e: Exception) {
            InAppLogger.nfc("WifiDirect", "forceFreshConnect error: ${e.message}")
        }
    }

    fun startContinuousDiscover() {
        if (continuousJob?.isActive == true) return
        continuousJob = scope.launch {
            InAppLogger.nfc("WifiDirect", "continuousDiscover RUN (doDiscoverTick every 12s)")
            InAppLogger.nfc("WifiDirect", "continuousDiscover started")
            delay(500)
            while (true) {
                try {
                    doDiscoverTick()
                } catch (e: Exception) {
                    InAppLogger.nfc("WifiDirect", "tick error: ${e.javaClass.simpleName}: ${e.message}")
                }
                delay(12_000)
            }
        }
    }

    fun stopContinuousDiscover() {
        continuousJob?.cancel()
        continuousJob = null
        InAppLogger.nfc("WifiDirect", "continuousDiscover stopped")
    }

    @SuppressLint("MissingPermission")
    private fun doDiscoverTick() {
        if (suppressDiscover) {
            InAppLogger.nfc("WifiDirect", "B141: skip discover — transfer active")
            return
        }
        try {
            manager?.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    // ВАЖНО: сразу запрашиваем peers — requestPeers сам залогирует изменения
                    requestPeers()
                }
                override fun onFailure(reason: Int) {
                    InAppLogger.nfc("WifiDirect", "discover tick fail: $reason → requestPeers anyway")
                    requestPeers()
                }
            })
        } catch (e: Exception) {
            InAppLogger.nfc("WifiDirect", "doDiscoverTick error: ${e.message}")
        }
    }

    fun cleanup() {
        try {
            receiver?.let { ctx.unregisterReceiver(it) }
        } catch (_: Exception) {}
        receiver = null
        initialized = false
        InAppLogger.nfc("WifiDirect", "cleanup")
    }
}

