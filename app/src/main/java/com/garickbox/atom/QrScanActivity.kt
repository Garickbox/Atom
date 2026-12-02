package com.garickbox.atom

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.mesh.core.InAppLogger
import kotlinx.coroutines.launch

/**
 * Экран сканирования QR: распознаёт WIFI-строку, делегирует подключение WifiNetworkConnector,
 * сбор папок в SafTreeCollector (IO) и диалог выбора в HandoverPickerSheet.
 */
class QrScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PENDING_ACTION_SHEET = "pending_action_sheet"
        fun unbind() = WifiNetworkConnector.unbind(recreateUdp = true)
    }

    private lateinit var statusText: TextView
    private var pendingUris: List<Uri> = emptyList()
    private var pendingActionSheet: Boolean = false
    private var currentConnectedPeer: Peer? = null
    private var pendingRelativePaths: List<String?> = emptyList()
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var transferStarted: Boolean = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchScanner()
        else {
            statusText.text = "Нужно разрешение на камеру"
            Toast.makeText(this, "Разреши камеру в настройках", Toast.LENGTH_LONG).show()
        }
    }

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
            val files = SafTreeCollector.collect(this@QrScanActivity, treeUri)
            if (files.isNotEmpty()) sendPickedUrisWithPaths(files)
            else {
                Toast.makeText(this@QrScanActivity, "Папка пуста", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents.isNullOrBlank()) {
            statusText.text = "Отменено"
            finish()
            return@registerForActivityResult
        }
        handleQrResult(result.contents)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!TvHelper.isTv(this)) {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        setContentView(R.layout.activity_qr_scan)
        statusText = findViewById(R.id.statusText)

        pendingUris = collectUris(intent)
        pendingRelativePaths = intent?.getStringArrayListExtra("atom_relative_paths")
            ?.map { it.ifBlank { null } } ?: emptyList()
        pendingActionSheet = intent?.getBooleanExtra(EXTRA_PENDING_ACTION_SHEET, false) ?: false

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchScanner()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchScanner() {
        val opts = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Наведите на QR на другом телефоне")
            setBeepEnabled(false)
            setOrientationLocked(!TvHelper.isTv(this@QrScanActivity))
        }
        scanLauncher.launch(opts)
    }

    private fun collectUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val list = mutableListOf<Uri>()
        if (intent.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { list.add(it) }
        }
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { list.addAll(it) }
        }
        if (list.isEmpty()) {
            intent.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { list.add(it) }
            }
        }
        return list
    }

    private fun handleQrResult(text: String) {
        val creds = WifiNetworkConnector.parseQrWifi(text)
        if (creds == null) {
            statusText.text = "Неверный QR"
            handler.postDelayed({ finish() }, 1500L)
            return
        }
        InAppLogger.d("QrScan", "parsed ssid=${creds.ssid} ip=${creds.ip}")
        statusText.text = "Подключаюсь к ${creds.ssid}…"
        WifiNetworkConnector.connectWifi(
            ctx = this,
            ssid = creds.ssid,
            passphrase = creds.passphrase,
            fallbackIpHint = creds.ip,
            maxWnsAttempts = 3,
            retryDelayMs = { attempt -> 2000L * attempt },
            logTag = "QrScan",
            legacySupported = true,
            isCancelled = { isFinishing || isDestroyed },
            onStatus = { statusText.text = it },
            onConnected = { afterConnected(creds.ip) },
            onUnavailableFinal = {
                statusText.text = "Wi-Fi не подключился"
                handler.postDelayed({ finish() }, 2000L)
            }
        )
    }

    private fun showPostConnectActionSheet() {
        HandoverPickerSheet.show(
            activity = this,
            peerName = currentConnectedPeer?.name ?: "пира",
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
        val peer = currentConnectedPeer ?: run { finish(); return }
        transferStarted = true
        try { FileSenderService.startTransfer(this, peer, uris, emptyList()) } catch (e: Exception) {
            InAppLogger.err("QrScan", "send: ${e.message}")
        }
        MainActivity.returnToMain(this)
        finish()
    }

    private fun sendPickedUrisWithPaths(files: List<Pair<Uri, String>>) {
        val peer = currentConnectedPeer ?: run { finish(); return }
        transferStarted = true
        try {
            FileSenderService.startTransfer(this, peer, files.map { it.first }, files.map { it.second })
        } catch (e: Exception) {
            InAppLogger.err("QrScan", "send folder: ${e.message}")
        }
        MainActivity.returnToMain(this)
        finish()
    }

    private fun afterConnected(qrIp: String) {
        statusText.text = "Подключено, отправляю…"
        val node = AtomController.meshNode ?: run {
            statusText.text = "Mesh не готов"
            return
        }
        val gateway = WifiNetworkConnector.resolveGatewayIp(this)
        val targetIp = gateway ?: qrIp
        InAppLogger.d("QrScan", "target IP: gateway=$gateway qr=$qrIp -> $targetIp")
        node.sendHello(targetIp)
        handler.postDelayed({
            val peer = AtomController.peers.value.firstOrNull { it.ip == targetIp }
                ?: Peer(id = "qr", name = "QR", ip = targetIp)
            currentConnectedPeer = peer
            if (pendingUris.isNotEmpty()) {
                transferStarted = true
                FileSenderService.startTransfer(this, peer, pendingUris, pendingRelativePaths)
                MainActivity.returnToMain(this)
                finish()
            } else if (pendingActionSheet) {
                showPostConnectActionSheet()
            } else {
                Toast.makeText(this, "QR отсканирован, но файлы не выбраны", Toast.LENGTH_LONG).show()
                finish()
            }
        }, 2500L)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (!transferStarted && !AtomController.transferActive && WifiNetworkConnector.hasActiveBindingOrCallback()) {
            WifiNetworkConnector.unbind(recreateUdp = true)
        }
        super.onDestroy()
    }
}
