package com.garickbox.atom

import android.content.Intent
import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.mesh.core.InAppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Экран NFC-чтения HCE APDU handover: читает NDEF в Dispatchers.IO,
 * делегирует WNS/LinkProperties -> WifiNetworkConnector, папки -> SafTreeCollector, UI -> HandoverPickerSheet.
 */
class NfcReaderActivity : AppCompatActivity() {

    companion object {
        @Volatile var pendingUris: List<Uri> = emptyList()
        @Volatile var pendingPaths: List<String?> = emptyList()

        fun clearPendingFiles() {
            pendingUris = emptyList()
            pendingPaths = emptyList()
        }
    }

    private lateinit var statusText: TextView
    private var nfcAdapter: NfcAdapter? = null
    private val handler = Handler(Looper.getMainLooper())
    private var currentPeer: Peer? = null
    private var currentHandover: NfcHandover? = null
    @Volatile private var sheetShown = false
    @Volatile private var afterConnectedCalled = false
    @Volatile private var transferStarted = false

    private val mediaPicker = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris -> if (uris.isNotEmpty()) sendPickedUris(uris) }

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK || result.data == null) return@registerForActivityResult
        val uris = mutableListOf<Uri>()
        result.data?.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
        result.data?.data?.let { uris.add(it) }
        if (uris.isNotEmpty()) sendPickedUris(uris)
    }

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri == null) return@registerForActivityResult
        try { contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        lifecycleScope.launch {
            statusText.text = "Сканирую папку…"
            val files = SafTreeCollector.collect(this@NfcReaderActivity, treeUri)
            if (files.isNotEmpty()) sendPickedUrisWithPaths(files)
            else {
                Toast.makeText(this@NfcReaderActivity, "Папка пуста", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_nfc_reader)
        statusText = findViewById(R.id.nfcStatus)
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        if (nfcAdapter == null) { statusText.text = "NFC не поддерживается"; return }
        if (!nfcAdapter!!.isEnabled) { statusText.text = "Включи NFC в настройках"; return }
        try { AtomController.nfcFlowActive = false } catch (_: Exception) {}
        NfcHceService.clear()
        handler.removeCallbacksAndMessages(null)
    }

    override fun onResume() {
        super.onResume()
        val opts = Bundle().apply { putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250) }
        try {
            nfcAdapter?.enableReaderMode(
                this,
                { tag -> onTag(tag) },
                NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
                opts
            )
        } catch (e: Exception) {
            InAppLogger.err("NfcReader", "enableReaderMode: ${e.message}")
        }
    }

    override fun onPause() {
        super.onPause()
        try { nfcAdapter?.disableReaderMode(this) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        try { nfcAdapter?.disableReaderMode(this) } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        if (!afterConnectedCalled && !AtomController.transferActive) {
            WifiNetworkConnector.unregisterPendingCallback()
        }
        if (!transferStarted) {
            clearPendingFiles()
        }
    }

    private fun onTag(tag: Tag) {
        runOnUiThread { statusText.text = "Метка: ${tag.techList.size} tech" }
        lifecycleScope.launch(Dispatchers.IO) { processTag(tag) }
    }

    private fun processTag(tag: Tag) {
        try {
            val isoDep = IsoDep.get(tag)
            if (isoDep == null) {
                runOnUiThread { statusText.text = "Не IsoDep: ${tag.techList.joinToString()}" }
                return
            }
            isoDep.connect()
            isoDep.timeout = 5000
            val selectAid = byteArrayOf(
                0x00, 0xA4.toByte(), 0x04, 0x00, 0x05,
                0xF0.toByte(), 0x41, 0x54, 0x4F, 0x4D, 0x00
            )
            val r1 = isoDep.transceive(selectAid)
            val sw1 = if (r1.size >= 2) String.format("%02X%02X", r1[r1.size - 2], r1[r1.size - 1]) else "short"
            if (sw1 != "9000") {
                try { isoDep.close() } catch (_: Exception) {}
                runOnUiThread { statusText.text = "AID: $sw1" }
                return
            }
            isoDep.transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x03))
            isoDep.transceive(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x0F))
            isoDep.transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x04))
            val nlenResp = isoDep.transceive(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x02))
            if (nlenResp.size < 2) {
                try { isoDep.close() } catch (_: Exception) {}
                runOnUiThread { statusText.text = "NLEN не прочитан" }
                return
            }
            val nlen = ((nlenResp[0].toInt() and 0xFF) shl 8) or (nlenResp[1].toInt() and 0xFF)
            if (nlen <= 0 || nlen > 900) {
                try { isoDep.close() } catch (_: Exception) {}
                runOnUiThread { statusText.text = "NLEN=$nlen (пусто)" }
                return
            }
            val ndefBuf = ByteArray(nlen)
            var off = 0
            while (off < nlen) {
                val chunk = minOf(50, nlen - off)
                val cmd = byteArrayOf(
                    0x00, 0xB0.toByte(),
                    (((off + 2) shr 8) and 0xFF).toByte(),
                    ((off + 2) and 0xFF).toByte(),
                    chunk.toByte()
                )
                val resp = isoDep.transceive(cmd)
                if (resp.size < chunk + 2 || resp[resp.size - 2] != 0x90.toByte() || resp[resp.size - 1] != 0x00.toByte()) {
                    try { isoDep.close() } catch (_: Exception) {}
                    runOnUiThread { statusText.text = "read off=$off resp=${resp.size}" }
                    return
                }
                System.arraycopy(resp, 0, ndefBuf, off, chunk)
                off += chunk
            }
            try { isoDep.close() } catch (_: Exception) {}

            val msg = NdefMessage(ndefBuf)
            val uri = msg.records.firstOrNull()?.toUri()
            val data = uri?.let { NfcHandover.parse(it.toString()) }
            if (data == null) {
                runOnUiThread { statusText.text = "Не Atom NDEF" }
                return
            }
            runOnUiThread { statusText.text = "→ ${data.ssid}..." }
            handler.post { connectWifi(data) }
        } catch (e: Exception) {
            InAppLogger.nfc("NfcReader:ERR", "processTag: ${e.message}")
            runOnUiThread { statusText.text = "Ошибка: ${e.message}" }
        }
    }

    private fun connectWifi(data: NfcHandover) {
        InAppLogger.nfc("NfcReader", "WNS connect ssid=${data.ssid} ip=${data.ip}")
        statusText.text = "Подключаюсь к Wi-Fi…"
        WifiNetworkConnector.connectWifi(
            ctx = this,
            ssid = data.ssid,
            passphrase = data.passphrase,
            fallbackIpHint = data.ip,
            maxWnsAttempts = 5,
            retryDelayMs = { attempt -> 500L * attempt },
            logTag = "NfcReader",
            legacySupported = false,
            isCancelled = { isFinishing || isDestroyed },
            onStatus = { statusText.text = it },
            onConnected = { afterConnected(data) },
            onUnavailableFinal = {
                if (!isFinishing && !isDestroyed) fallbackWifiConnect(data)
            }
        )
    }

    private fun fallbackWifiConnect(data: NfcHandover) {
        val wd = AtomController.wifiDirect ?: run { finish(); return }
        var done = false
        fun finishOnce(err: String?) {
            if (done) return
            done = true
            AtomController.resetWifiDirectCallbacks()
            if (err != null) {
                InAppLogger.nfc("NfcReader:ERR", err)
                try { finish() } catch (_: Exception) {}
            }
        }

        val deviceNameFromSsid = data.ssid.removePrefix("DIRECT-").substringAfter("-", "").trim()
        var connectInFlight = false
        var connectAttempts = 0
        var targetMac: String? = null
        fun tryConnect() {
            val mac = targetMac ?: return
            if (done) return
            if (connectAttempts >= 8) { finishOnce("connect attempts=8"); return }
            connectAttempts++
            connectInFlight = true
            try { wd.connectAsClient(mac) } catch (e: Exception) {
                connectInFlight = false
                finishOnce("connect throw: ${e.message}")
            }
        }

        wd.onPeersChanged = peers@{ peers ->
            if (done || connectInFlight || targetMac != null) return@peers
            val exact = peers.firstOrNull {
                it.deviceName.equals(deviceNameFromSsid, ignoreCase = true) && it.deviceAddress.isNotBlank()
            }
            val fallback = peers.firstOrNull {
                it.deviceAddress.isNotBlank() && it.status == WifiP2pDevice.AVAILABLE
            }
            val target = exact ?: fallback
            if (target != null) {
                targetMac = target.deviceAddress
                handler.post { tryConnect() }
            }
        }

        var inversionCount = 0
        wd.onConnected = con@{ conn ->
            if (done) return@con
            if (conn.isGroupOwner) {
                if (inversionCount < 3) {
                    inversionCount++
                    connectInFlight = false
                    targetMac = null
                    try {
                        wd.forgetAllGroupsAndThen {
                            handler.postDelayed({ try { wd.discoverPeers() } catch (_: Exception) {} }, 500L)
                        }
                    } catch (_: Exception) {
                        handler.postDelayed({ try { wd.discoverPeers() } catch (_: Exception) {} }, 1500L)
                    }
                    return@con
                }
                finishOnce("role inversion x3")
                return@con
            }
            done = true
            connectInFlight = false
            AtomController.resetWifiDirectCallbacks()
            try {
                WifiNetworkConnector.boundCm?.bindProcessToNetwork(null)
                if (!AtomController.transferActive) {
                    AtomController.meshNode?.recreateUdpSocket()
                    AtomController.meshNode?.recreateTcpServer()
                }
            } catch (_: Exception) {}

            handler.postDelayed({
                if (conn.groupOwnerAddress.isNotBlank()) {
                    try { AtomController.meshNode?.sendHello(conn.groupOwnerAddress) } catch (_: Exception) {}
                }
                handler.postDelayed({ afterConnected(data) }, 1500L)
            }, 500L)
        }

        wd.onError = err@{ err ->
            if (done) return@err
            connectInFlight = false
            val isBusy = err.contains("BUSY", ignoreCase = true) || err.contains("код 2")
            if (isBusy) {
                try { wd.cancelPendingConnect() } catch (_: Exception) {}
                if (connectAttempts < 8) {
                    val backoff = if (connectAttempts <= 2) 1500L else 2500L
                    handler.postDelayed({ tryConnect() }, backoff)
                } else {
                    finishOnce("BUSY max attempts 8")
                }
            } else if (connectAttempts < 5) {
                handler.postDelayed({ tryConnect() }, 1500L)
            } else {
                finishOnce("max attempts 5")
            }
        }

        handler.postDelayed({ finishOnce("P2P timeout 25s") }, 25000L)
        try {
            wd.stopContinuousDiscover()
            wd.discoverPeers()
        } catch (e: Exception) {
            finishOnce("discover: ${e.message}")
        }
    }

    private fun afterConnected(data: NfcHandover) {
        afterConnectedCalled = true
        val node = AtomController.meshNode ?: run { finish(); return }
        val gateway = WifiNetworkConnector.resolveGatewayIp(this)
        val targetIp = gateway ?: data.ip
        node.sendHello(targetIp)
        currentHandover = data
        lifecycleScope.launch {
            delay(2500L)
            if (isFinishing || isDestroyed) return@launch
            val peer = AtomController.peers.value.firstOrNull { it.ip == targetIp }
                ?: Peer(id = "nfc", name = "NFC", ip = targetIp)
            currentPeer = peer
            val urisSnap = pendingUris
            val pathsSnap = pendingPaths
            if (urisSnap.isNotEmpty()) {
                transferStarted = true
                clearPendingFiles()
                FileSenderService.startTransfer(this@NfcReaderActivity, peer, urisSnap, pathsSnap)
                MainActivity.returnToMain(this@NfcReaderActivity)
                finish()
            } else {
                showPostConnectActionSheet()
            }
        }
    }

    private fun showPostConnectActionSheet() {
        if (sheetShown) return
        sheetShown = true
        HandoverPickerSheet.show(
            activity = this,
            peerName = currentPeer?.name ?: "пира",
            onPickImages = { mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            onPickVideos = { mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) },
            onPickFiles = {
                filePicker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                })
            },
            onPickFolder = { folderPicker.launch(null) },
            onCancel = { if (!isFinishing) finish() }
        )
    }

    private fun sendPickedUris(uris: List<Uri>) {
        val peer = currentPeer ?: run { finish(); return }
        transferStarted = true
        clearPendingFiles()
        try { FileSenderService.startTransfer(this, peer, uris, emptyList()) } catch (e: Exception) {
            InAppLogger.nfc("NfcReader:ERR", "send: ${e.message}")
        }
        MainActivity.returnToMain(this)
        finish()
    }

    private fun sendPickedUrisWithPaths(files: List<Pair<Uri, String>>) {
        val peer = currentPeer ?: run { finish(); return }
        transferStarted = true
        clearPendingFiles()
        try {
            FileSenderService.startTransfer(this, peer, files.map { it.first }, files.map { it.second })
        } catch (e: Exception) {
            InAppLogger.nfc("NfcReader:ERR", "send folder: ${e.message}")
        }
        MainActivity.returnToMain(this)
        finish()
    }
}
