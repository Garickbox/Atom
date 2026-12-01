package com.garickbox.atom

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.mesh.core.InAppLogger
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Единый модуль подключения по Wi-Fi (API 29+ WifiNetworkSpecifier + legacy fallback),
 * определения реального шлюза через LinkProperties.routes (API 21+) / DHCP и сброса привязки.
 */
object WifiNetworkConnector {

    data class QrWifiCredentials(
        val ssid: String,
        val passphrase: String,
        val ip: String
    )

    @Volatile var boundCm: ConnectivityManager? = null
    @Volatile var boundNetwork: Network? = null
    @Volatile private var activeCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var activeCm: ConnectivityManager? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private fun escapeQrField(value: String): String =
        value.replace("\\", "\\\\")
            .replace(";", "\\;")
            .replace(":", "\\:")
            .replace(",", "\\,")

    private fun unescapeQrField(value: String): String {
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                val next = value[i + 1]
                if (next == '\\' || next == ';' || next == ':' || next == ',') {
                    sb.append(next)
                    i += 2
                    continue
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun splitQrTokens(body: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < body.length) {
            val ch = body[i]
            if (ch == '\\' && i + 1 < body.length) {
                cur.append(ch).append(body[i + 1])
                i += 2
            } else if (ch == ';') {
                if (cur.isNotEmpty()) {
                    out.add(cur.toString())
                    cur.setLength(0)
                }
                i++
            } else {
                cur.append(ch)
                i++
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    fun formatQrWifi(ssid: String, passphrase: String, ip: String): String =
        "WIFI:T:WPA;S:${escapeQrField(ssid)};P:${escapeQrField(passphrase)};IP:${escapeQrField(ip)};;"

    fun parseQrWifi(raw: String): QrWifiCredentials? {
        val trimmed = raw.trim()
        val body = if (trimmed.startsWith("WIFI:", ignoreCase = true)) {
            trimmed.substring(5)
        } else {
            trimmed
        }
        val parts = splitQrTokens(body).mapNotNull { token ->
            val idx = token.indexOf(':')
            if (idx <= 0) null
            else token.substring(0, idx).uppercase() to unescapeQrField(token.substring(idx + 1))
        }.toMap()
        val ssid = parts["S"] ?: ""
        val pass = parts["P"] ?: ""
        val ip = parts["IP"] ?: ""
        if (ssid.isBlank() || ip.isBlank()) return null
        return QrWifiCredentials(ssid = ssid, passphrase = pass, ip = ip)
    }

    fun hasActiveBindingOrCallback(): Boolean =
        boundCm != null || activeCb != null

    fun unregisterPendingCallback() {
        val prevCb = activeCb
        val prevCm = activeCm
        activeCb = null
        activeCm = null
        if (prevCb != null && prevCm != null) {
            try {
                prevCm.unregisterNetworkCallback(prevCb)
            } catch (_: Exception) {}
        }
    }

    fun unbind(recreateUdp: Boolean = true) {
        unregisterPendingCallback()
        try {
            boundCm?.bindProcessToNetwork(null)
        } catch (_: Exception) {}
        boundCm = null
        boundNetwork = null
        if (recreateUdp) {
            try {
                AtomController.meshNode?.recreateUdpSocket()
            } catch (_: Exception) {}
        }
    }

    fun connectWifi(
        ctx: Context,
        ssid: String,
        passphrase: String,
        fallbackIpHint: String,
        maxWnsAttempts: Int = 3,
        retryDelayMs: (Int) -> Long = { attempt -> 2000L * attempt },
        timeoutMs: Int = 20_000,
        logTag: String = "WifiNet",
        legacySupported: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onStatus: (String) -> Unit = {},
        onConnected: () -> Unit,
        onUnavailableFinal: () -> Unit
    ) {
        val appCtx = ctx.applicationContext
        if (Build.VERSION.SDK_INT < 29) {
            if (!legacySupported) {
                onUnavailableFinal()
                return
            }
            connectLegacy(
                appCtx = appCtx,
                ssid = ssid,
                passphrase = passphrase,
                logTag = logTag,
                isCancelled = isCancelled,
                onStatus = onStatus,
                onConnected = onConnected,
                onFailed = onUnavailableFinal
            )
            return
        }

        var attempt = 0
        fun tryWns() {
            if (isCancelled()) return
            attempt++
            try {
                unregisterPendingCallback()
                val specBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
                if (passphrase.isNotEmpty()) {
                    specBuilder.setWpa2Passphrase(passphrase)
                }
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .setNetworkSpecifier(specBuilder.build())
                    .build()
                val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val settled = AtomicBoolean(false)
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (!settled.compareAndSet(false, true)) return
                        InAppLogger.d(logTag, "WNS onAvailable $network (attempt $attempt, hint=$fallbackIpHint)")
                        try {
                            cm.bindProcessToNetwork(network)
                            boundCm = cm
                            boundNetwork = network
                            if (!AtomController.transferActive) {
                                AtomController.meshNode?.recreateUdpSocket()
                            }
                        } catch (e: Exception) {
                            InAppLogger.err(logTag, "bindProcessToNetwork: ${e.message}")
                        }
                        mainHandler.post {
                            if (!isCancelled()) onConnected()
                        }
                    }

                    override fun onUnavailable() {
                        if (!settled.compareAndSet(false, true)) return
                        mainHandler.post {
                            if (isCancelled()) return@post
                            if (attempt < maxWnsAttempts) {
                                val delay = retryDelayMs(attempt)
                                InAppLogger.nfc(logTag, "WNS onUnavailable ($attempt/$maxWnsAttempts), retry in ${delay}ms")
                                onStatus("Повтор Wi-Fi ($attempt/$maxWnsAttempts)…")
                                mainHandler.postDelayed({ tryWns() }, delay)
                            } else {
                                InAppLogger.err(logTag, "WNS failed after $maxWnsAttempts attempts")
                                onUnavailableFinal()
                            }
                        }
                    }
                }
                activeCb = cb
                activeCm = cm
                cm.requestNetwork(req, cb, timeoutMs)
            } catch (e: Exception) {
                InAppLogger.err(logTag, "WNS setup error: ${e.message}")
                mainHandler.post {
                    if (!isCancelled()) {
                        onStatus("Ошибка Wi-Fi: ${e.message}")
                        onUnavailableFinal()
                    }
                }
            }
        }
        tryWns()
    }

    @Suppress("DEPRECATION")
    private fun connectLegacy(
        appCtx: Context,
        ssid: String,
        passphrase: String,
        logTag: String,
        isCancelled: () -> Boolean,
        onStatus: (String) -> Unit,
        onConnected: () -> Unit,
        onFailed: () -> Unit
    ) {
        try {
            val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val conf = WifiConfiguration().apply {
                SSID = "\"$ssid\""
                preSharedKey = "\"$passphrase\""
            }
            val netId = wm.addNetwork(conf)
            if (netId < 0) {
                onStatus("Не удалось добавить сеть Wi-Fi")
                onFailed()
                return
            }
            wm.disconnect()
            wm.enableNetwork(netId, true)
            wm.reconnect()
            mainHandler.postDelayed({
                if (!isCancelled()) onConnected()
            }, 4000L)
        } catch (e: Exception) {
            InAppLogger.err(logTag, "legacy Wi-Fi connect error: ${e.message}")
            onStatus("Ошибка Wi-Fi: ${e.message}")
            onFailed()
        }
    }

    /**
     * Реальный IP шлюза текущей Wi-Fi/WNS-сети:
     * 1) ConnectivityManager.getLinkProperties(network).routes (не deprecated, API 21+)
     * 2) Fallback на WifiManager.dhcpInfo / subnet .1 для OEM hotspot-профилей
     */
    fun resolveGatewayIp(ctx: Context): String? {
        val appCtx = ctx.applicationContext
        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = boundNetwork ?: cm?.activeNetwork
            val lp = if (net != null) cm?.getLinkProperties(net) else null
            if (lp != null) {
                val defaultGw = lp.routes
                    .firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                    ?.gateway?.hostAddress
                if (!defaultGw.isNullOrBlank() && defaultGw != "0.0.0.0") {
                    return defaultGw
                }
                val anyV4Gw = lp.routes
                    .firstOrNull {
                        val gw = it.gateway
                        gw is Inet4Address && !gw.isAnyLocalAddress && !gw.isLoopbackAddress
                    }
                    ?.gateway?.hostAddress
                if (!anyV4Gw.isNullOrBlank() && anyV4Gw != "0.0.0.0") {
                    return anyV4Gw
                }
            }
        } catch (e: Exception) {
            InAppLogger.d("WifiNet", "LinkProperties gateway fallback: ${e.message}")
        }

        return try {
            val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
            @Suppress("DEPRECATION")
            val dhcp = wm.dhcpInfo
            if (dhcp != null && dhcp.gateway != 0) {
                val g = dhcp.gateway
                val ip = "${g and 0xff}.${(g shr 8) and 0xff}.${(g shr 16) and 0xff}.${(g shr 24) and 0xff}"
                if (ip != "0.0.0.0") return ip
            }
            @Suppress("DEPRECATION")
            val myIp = wm.connectionInfo?.ipAddress ?: 0
            if (myIp != 0) {
                val a = myIp and 0xff
                val b = (myIp shr 8) and 0xff
                val c = (myIp shr 16) and 0xff
                return "$a.$b.$c.1"
            }
            null
        } catch (e: Exception) {
            InAppLogger.d("WifiNet", "dhcp fallback error: ${e.message}")
            null
        }
    }
}
