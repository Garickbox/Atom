package com.garickbox.atom

import android.app.Notification
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.mesh.core.CompactLog
import com.mesh.core.InAppLogger
import com.mesh.core.MeshPacket
import com.mesh.core.PacketType
import com.mesh.core.PowerLocks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Оркестратор отправки файлов в Foreground Service:
 * управляет очередью файлов, паузой/продолжением/отменой/пропуском,
 * делегируя работу с URI -> UriFileHelper, согласование -> SenderHandshake, TCP -> TcpChunkSender.
 */
class FileSenderService : Service() {

    companion object {
        const val ACTION_START = "com.garickbox.atom.START_TRANSFER"
        const val EXTRA_PEER_IP = "peer_ip"
        const val EXTRA_PEER_ID = "peer_id"
        const val EXTRA_PEER_NAME = "peer_name"
        const val EXTRA_URIS = "uris"
        const val EXTRA_RELATIVE_PATHS = "atom_relative_paths"
        private const val NOTIF_ID = 1001

        fun startTransfer(
            ctx: Context,
            peer: Peer,
            uris: List<Uri>,
            relativePaths: List<String?> = emptyList()
        ) {
            val intent = Intent(ctx, FileSenderService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PEER_IP, peer.ip)
                putExtra(EXTRA_PEER_ID, peer.id)
                putExtra(EXTRA_PEER_NAME, peer.name)
                putStringArrayListExtra(EXTRA_URIS, ArrayList(uris.map { it.toString() }))
                if (relativePaths.isNotEmpty()) {
                    putStringArrayListExtra(EXTRA_RELATIVE_PATHS, ArrayList(relativePaths.map { it ?: "" }))
                }
                if (uris.isNotEmpty()) {
                    val clip = ClipData.newRawUri("", uris.first())
                    for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
                    clipData = clip
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            ContextCompat.startForegroundService(ctx, intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var skipRequested = false
    private val senderSpeedTracker = SpeedTracker()
    private val currentProgressBytes = AtomicLong(0L)

    private var lastPeerIp: String = ""
    private var lastPeerId: String = ""
    private var lastPeerName: String = ""
    private var lastUris: List<String> = emptyList()
    private var lastRelativePaths: List<String?> = emptyList()
    private var lastUriIndex: Int = 0

    private var stAcceptMs: Long = 0L
    private var stBusyCnt: Int = 0
    private var stHashMs: Long = 0L
    private var stTransMs: Long = 0L
    private var stSpeedMbps: Double = 0.0
    private var lastFailReason: String = "fail"

    private var pausedOffset: Long = 0L
    private var pausedTid: String? = null
    private var pausedName: String? = null
    private var pausedPeerIp: String = ""
    private var pausedPeerId: String = ""
    private var pausedPeerName: String = ""
    private var pausedFileIndex: Int = 0
    private var pausedFileCount: Int = 0
    private var pausedRemainingUris: List<String> = emptyList()
    private var pausedRemainingRelativePaths: List<String?> = emptyList()

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var currentJob: Job? = null
    private var keepAliveJob: Job? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val delayedStopRunnable = Runnable {
        stopSelf()
        InAppLogger.d("FileSenderService", "B86 delayed stopSelf after cancel (800ms)")
    }

    override fun onCreate() {
        super.onCreate()
        try { AtomController.setTransferActive(true) } catch (_: Exception) {}
        try {
            startForeground(NOTIF_ID, buildInitialFgsNotif())
        } catch (e: Exception) {
            InAppLogger.err("FileSenderService", "B113: startForeground fail: ${e.message}")
            try { AtomController.setTransferActive(false) } catch (_: Exception) {}
            stopSelf()
            return
        }
        wifiLock = PowerLocks.acquireWifi(this, "atom-send-wifi")
        wakeLock = PowerLocks.acquireWake(this, "atom-send-wake")
        SenderHandshake.attachToNode(AtomController.meshNode)
        InAppLogger.d("FileSenderService", "onCreate, locks acquired")
    }

    private fun buildInitialFgsNotif(): Notification {
        return try {
            when (val cur = AtomController.transferState.value) {
                is TransferState.Running -> TransferNotification.buildRunning(
                    this, cur.transferId, cur.peerName, cur.fileName,
                    cur.bytesSent, cur.bytesTotal, cur.bytesPerSecond,
                    cur.fileIndex, cur.fileCount
                )
                is TransferState.Paused -> TransferNotification.buildPaused(
                    this, cur.transferId, cur.peerName, cur.fileName,
                    cur.bytesSent, cur.bytesTotal, cur.fileIndex, cur.fileCount
                )
                else -> TransferNotification.buildIdlePlaceholder(this)
            }
        } catch (_: Exception) {
            TransferNotification.buildIdlePlaceholder(this)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                mainHandler.removeCallbacks(delayedStopRunnable)
                val curState = AtomController.transferState.value
                if (curState is TransferState.Running && currentJob?.isActive == true) {
                    InAppLogger.d("FileSenderService", "B522: skip new tap — transfer running (${curState.fileName})")
                    return START_NOT_STICKY
                }
                val peerIp = intent.getStringExtra(EXTRA_PEER_IP) ?: return START_NOT_STICKY
                val peerId = intent.getStringExtra(EXTRA_PEER_ID) ?: ""
                val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: "?"
                val uris = intent.getStringArrayListExtra(EXTRA_URIS)?.map { Uri.parse(it) } ?: emptyList()
                if (uris.isEmpty()) {
                    try { TransferNotification.cancel(this, NOTIF_ID) } catch (_: Exception) {}
                    stopSelf()
                    return START_NOT_STICKY
                }
                try {
                    TransferNotification.update(
                        this, NOTIF_ID,
                        TransferNotification.buildRunning(this, "prep", peerName, "Подготовка", 0, 0)
                    )
                } catch (_: Exception) {}

                val pathsRaw = intent.getStringArrayListExtra(EXTRA_RELATIVE_PATHS) ?: arrayListOf()
                val paths = pathsRaw.map { if (it.isBlank()) null else it }
                lastPeerIp = peerIp
                lastPeerId = peerId
                lastPeerName = peerName
                lastUris = uris.map { it.toString() }
                lastRelativePaths = paths
                lastUriIndex = 0
                currentProgressBytes.set(0L)
                runTransfer(peerIp, peerId, peerName, uris, relativePaths = paths)
            }

            TransferNotification.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(delayedStopRunnable)
                val curStateBefore = AtomController.transferState.value
                try { InAppLogger.send("CANCEL by_user") } catch (_: Exception) {}
                try {
                    if (curStateBefore is TransferState.Running) CompactLog.cancel(curStateBefore.fileIndex)
                } catch (_: Exception) {}
                try {
                    val okCount = if (curStateBefore is TransferState.Running) maxOf(0, curStateBefore.fileIndex - 1) else 0
                    CompactLog.sessionEnd(okCount, 1, 0, 0.0)
                } catch (_: Exception) {}

                keepAliveJob?.cancel()
                keepAliveJob = null
                currentJob?.cancel()

                if (curStateBefore is TransferState.Running) {
                    val ip = lastPeerIp.ifBlank { AtomController.lastPeer?.ip ?: "" }
                    val node = AtomController.meshNode
                    val tidToCancel = curStateBefore.transferId
                    if (ip.isNotBlank() && node != null) {
                        scope.launch {
                            try {
                                val cancelJson = JSONObject().apply { put("tid", tidToCancel) }
                                node.sendPacketBlocking(ip, MeshPacket(PacketType.FILE_CANCEL, cancelJson), 700L)
                            } catch (e: Exception) {
                                InAppLogger.d("FileSenderService", "cancel packet error: ${e.message}")
                            }
                        }
                    }
                }
                try { TransferNotification.cancel(this, NOTIF_ID) } catch (_: Exception) {}
                AtomController.transferState.value = TransferState.Idle
                mainHandler.postDelayed(delayedStopRunnable, 800L)
            }

            TransferNotification.ACTION_PAUSE -> {
                val cur = AtomController.transferState.value
                if (cur !is TransferState.Running) {
                    try { TransferNotification.cancel(this, NOTIF_ID) } catch (_: Exception) {}
                    stopSelf()
                    return START_NOT_STICKY
                }
                pausedOffset = currentProgressBytes.get()
                pausedTid = cur.transferId
                pausedName = cur.fileName
                pausedPeerIp = lastPeerIp
                pausedPeerId = lastPeerId
                pausedPeerName = lastPeerName
                pausedFileIndex = cur.fileIndex
                pausedFileCount = cur.fileCount
                pausedRemainingUris = lastUris.drop(lastUriIndex)
                pausedRemainingRelativePaths = lastRelativePaths.drop(lastUriIndex)
                AtomController.transferState.value = TransferState.Paused(
                    cur.transferId, cur.peerName, cur.fileName,
                    pausedOffset, cur.bytesTotal, cur.fileIndex, cur.fileCount
                )
                val pauseIp = lastPeerIp.ifBlank { AtomController.lastPeer?.ip ?: "" }
                val pauseTid = cur.transferId
                scope.launch {
                    try {
                        val pauseJson = JSONObject().apply { put("tid", pauseTid) }
                        AtomController.meshNode?.sendPacketBlocking(
                            pauseIp, MeshPacket(PacketType.FILE_PAUSE, pauseJson), 800L
                        )
                    } catch (_: Exception) {}
                }
                try { CompactLog.pause(cur.fileIndex) } catch (_: Exception) {}
                currentJob?.cancel()
                keepAliveJob?.cancel()
                keepAliveJob = null
                PowerLocks.releaseWifi(wifiLock); wifiLock = null
                PowerLocks.release(wakeLock); wakeLock = null
                TransferNotification.update(
                    this, NOTIF_ID,
                    TransferNotification.buildPaused(
                        this, cur.transferId, cur.peerName, cur.fileName,
                        pausedOffset, cur.bytesTotal, cur.fileIndex, cur.fileCount
                    )
                )
            }

            TransferNotification.ACTION_RESUME -> {
                mainHandler.removeCallbacks(delayedStopRunnable)
                if (wifiLock == null) wifiLock = PowerLocks.acquireWifi(this, "atom-send-wifi")
                if (wakeLock == null) wakeLock = PowerLocks.acquireWake(this, "atom-send-wake")
                if (pausedRemainingUris.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val uris = pausedRemainingUris.map { Uri.parse(it) }
                val off = pausedOffset
                val tid = pausedTid
                val ip = pausedPeerIp
                val id = pausedPeerId
                val name = pausedPeerName
                val fi = pausedFileIndex
                val fc = pausedFileCount
                val resumePaths = pausedRemainingRelativePaths

                pausedOffset = 0L; pausedTid = null; pausedName = null
                pausedPeerIp = ""; pausedPeerId = ""; pausedPeerName = ""
                pausedFileIndex = 0; pausedFileCount = 0
                pausedRemainingUris = emptyList()
                pausedRemainingRelativePaths = emptyList()

                lastPeerIp = ip; lastPeerId = id; lastPeerName = name
                lastUris = uris.map { it.toString() }
                lastUriIndex = 0
                currentProgressBytes.set(off)
                runTransfer(
                    ip, id, name, uris,
                    resumeFirstOffset = off,
                    resumeFirstTid = tid,
                    fileIndexOffset = fi - 1,
                    totalFileCount = fc,
                    relativePaths = resumePaths
                )
            }

            TransferNotification.ACTION_SKIP -> {
                InAppLogger.d("FileSenderService", "B202: skip requested")
                skipRequested = true
                try {
                    val cur = AtomController.transferState.value
                    if (cur is TransferState.Running) CompactLog.file(cur.fileIndex, 0L, 0L, 0, 0, 0, 0.0, "skip")
                } catch (_: Exception) {}
            }

            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    private fun runTransfer(
        peerIp: String,
        peerId: String,
        peerName: String,
        uris: List<Uri>,
        resumeFirstOffset: Long = 0L,
        resumeFirstTid: String? = null,
        fileIndexOffset: Int = 0,
        totalFileCount: Int = -1,
        relativePaths: List<String?> = emptyList()
    ) {
        currentJob?.cancel()
        currentJob = scope.launch {
            skipRequested = false
            val node = AtomController.meshNode
            if (node == null || node.onFileAccept == null) {
                finishWithError(peerName, "Сеть не инициализирована")
                return@launch
            }
            try { InAppLogger.send("START files=${uris.size} peer=$peerName@$peerIp") } catch (_: Exception) {}

            var alive = false
            for ((i, t) in listOf(1000L, 2000L, 4000L).withIndex()) {
                if (node.probePeer(peerIp, t)) { alive = true; break }
                if (i < 2) delay(500L)
            }
            if (!alive) {
                InAppLogger.err("FileSenderService", "B201: probe FAIL $peerIp - abort")
                AtomController.transferState.value = TransferState.Failed(
                    "prep", peerName, "—", "Peer unreachable — проверь Wi-Fi Direct", peerIp, ""
                )
                finishWithError(peerName, "Peer unreachable")
                return@launch
            }

            AtomController.saveLastPeer(Peer(peerId, peerName, peerIp))
            CompactLog.sessionStart(uris.size, resumeFirstOffset > 0)
            val startedAt = System.currentTimeMillis()
            var totalSent = 0L
            var filesOk = 0

            keepAliveJob?.cancel()
            keepAliveJob = scope.launch {
                while (true) {
                    delay(10_000L)
                    try { node.sendHello(peerIp) } catch (_: Exception) {}
                }
            }

            val finalFileCount = if (totalFileCount > 0) totalFileCount else uris.size
            for ((idx, uri) in uris.withIndex()) {
                if (!isActive) break
                val name = UriFileHelper.displayName(this@FileSenderService, uri) ?: "file_$idx"
                val size = UriFileHelper.fileSize(this@FileSenderService, uri)
                if (size <= 0L) {
                    InAppLogger.err("FileSenderService", "SKIP size=0 (uri unreachable): $name uri=$uri")
                    try {
                        TransferHistory.add(
                            this@FileSenderService,
                            TransferHistory.Record(
                                id = "skip-${System.currentTimeMillis()}",
                                peerName = peerName, fileName = name,
                                bytes = size, durationMs = 0L, status = "skipped",
                                timestamp = System.currentTimeMillis(), savedPath = ""
                            )
                        )
                    } catch (_: Exception) {}
                    continue
                }

                val resumeOffset = if (idx == 0) resumeFirstOffset else 0L
                val transferId = if (idx == 0 && resumeFirstTid != null) resumeFirstTid else UUID.randomUUID().toString()
                val realIdx = idx + fileIndexOffset + 1
                lastUriIndex = idx
                currentProgressBytes.set(resumeOffset)

                AtomController.transferState.value = TransferState.Running(
                    transferId, peerName, name, resumeOffset, size,
                    fileIndex = realIdx, fileCount = finalFileCount
                )
                TransferNotification.update(
                    this@FileSenderService, NOTIF_ID,
                    TransferNotification.buildRunning(
                        this@FileSenderService, transferId, peerName, name, resumeOffset, size,
                        fileIndex = realIdx, fileCount = finalFileCount
                    )
                )

                val sent = sendOneFile(
                    node = node, peerIp = peerIp, uri = uri, name = name, size = size,
                    transferId = transferId, peerName = peerName,
                    fileIndex = realIdx, fileCount = finalFileCount,
                    resumeOffset = resumeOffset, relativePath = relativePaths.getOrNull(idx)
                )
                if (!isActive) return@launch

                if (sent == -2L) {
                    CompactLog.file(realIdx, size / 1024, stAcceptMs, stBusyCnt, 0, stHashMs, 0.0, "skip")
                    TransferHistory.add(
                        this@FileSenderService,
                        TransferHistory.Record(
                            id = transferId, peerName = peerName, fileName = name,
                            bytes = 0L, durationMs = 0L, status = "skipped",
                            timestamp = System.currentTimeMillis(), savedPath = ""
                        )
                    )
                    continue
                }
                if (sent < 0L) {
                    CompactLog.file(realIdx, size / 1024, stAcceptMs, stBusyCnt, 0, stHashMs, 0.0, lastFailReason)
                    TransferHistory.add(
                        this@FileSenderService,
                        TransferHistory.Record(
                            id = transferId, peerName = peerName, fileName = name,
                            bytes = 0L, durationMs = 0L, status = "failed",
                            timestamp = System.currentTimeMillis(), savedPath = ""
                        )
                    )
                    continue
                }

                CompactLog.file(realIdx, size / 1024, stAcceptMs, stBusyCnt, stTransMs, stHashMs, stSpeedMbps, null)
                totalSent += sent
                filesOk++
                TransferHistory.add(
                    this@FileSenderService,
                    TransferHistory.Record(
                        id = transferId, peerName = peerName, fileName = name,
                        bytes = sent, durationMs = System.currentTimeMillis() - startedAt, status = "success",
                        timestamp = System.currentTimeMillis(), savedPath = ""
                    )
                )
            }

            keepAliveJob?.cancel()
            if (!isActive) return@launch

            val duration = System.currentTimeMillis() - startedAt
            val finalNotif = if (filesOk == 0 && uris.isNotEmpty()) {
                AtomController.transferState.value = TransferState.Failed(
                    "no-file", peerName, "—", "Не удалось отправить ни один файл", "", ""
                )
                TransferNotification.buildFailed(
                    this@FileSenderService, "no-file", peerName, "—", "Не удалось отправить ни один файл"
                )
            } else {
                try { InAppLogger.send("DONE ok=$filesOk total=$totalSent dur=${duration}ms") } catch (_: Exception) {}
                AtomController.transferState.value = TransferState.Success(peerName, filesOk, totalSent, duration)
                TransferNotification.buildSuccess(this@FileSenderService, peerName, filesOk, totalSent, duration)
            }
            TransferNotification.update(this@FileSenderService, NOTIF_ID, finalNotif)
            val avgMbps = if (duration > 0) totalSent / 1024.0 / 1024.0 / (duration / 1000.0) else 0.0
            CompactLog.sessionEnd(filesOk, uris.size - filesOk, duration, avgMbps)

            mainHandler.postDelayed({
                if (AtomController.transferState.value is TransferState.Success) {
                    AtomController.transferState.value = TransferState.Idle
                    try { AtomQSTile.requestUpdate(applicationContext) } catch (_: Exception) {}
                    try { AtomWidgetCompactProvider.refresh(applicationContext, force = true) } catch (_: Exception) {}
                    try { AtomWidgetUltraProvider.refresh(applicationContext, force = true) } catch (_: Exception) {}
                }
            }, 3500L)
            delay(10_000L)
            stopSelf()
        }
    }

    private suspend fun sendOneFile(
        node: com.mesh.core.MeshNode,
        peerIp: String,
        uri: Uri,
        name: String,
        size: Long,
        transferId: String,
        peerName: String,
        fileIndex: Int,
        fileCount: Int,
        resumeOffset: Long,
        relativePath: String?
    ): Long {
        TransferNotification.update(
            this, NOTIF_ID,
            TransferNotification.buildRunning(
                this, transferId, peerName, "$name (хэш…)", 0, size,
                fileIndex = fileIndex, fileCount = fileCount
            )
        )
        val hashStart = System.currentTimeMillis()
        val contentHash = UriFileHelper.computeSha256(this, uri) ?: return -1L
        stHashMs = System.currentTimeMillis() - hashStart
        if (size <= 0L) return -1L

        val offerJson = SenderHandshake.buildOfferJson(
            transferId, contentHash, name, size, resumeOffset, relativePath, fileIndex, fileCount
        )
        val acceptRes = SenderHandshake.requestAccept(node, peerIp, transferId, offerJson)
        if (acceptRes.isFailure) {
            val rawReason = (acceptRes.exceptionOrNull() as? DeclineException)?.reason ?: "declined"
            lastFailReason = if (rawReason == "timeout") "offer_to" else "declined:$rawReason"
            val humanReason = SenderHandshake.humanDeclineReason(rawReason)
            val curF = AtomController.transferState.value
            val skipF = when (curF) {
                is TransferState.Running -> curF.transferId != transferId
                is TransferState.Idle, is TransferState.Paused,
                is TransferState.Success, is TransferState.UpdatePending -> true
                else -> false
            }
            if (!skipF) {
                AtomController.transferState.value = TransferState.Failed(
                    transferId, peerName, name, humanReason, peerIp, contentHash
                )
            }
            TransferNotification.update(
                this, NOTIF_ID, TransferNotification.buildFailed(this, transferId, peerName, name, humanReason)
            )
            return -1L
        }

        val accepted = acceptRes.getOrThrow()
        stAcceptMs = accepted.acceptMs
        stBusyCnt = accepted.busyCount
        val threadCount = if (size >= 4L * 1024 * 1024) 4 else 1

        var finalTid = transferId
        var currentResumeOffset = accepted.acceptedOffset
        var lastErr: String? = null
        for (sendAttempt in 1..3) {
            try {
                val res = TcpChunkSender.sendMultiThread(
                    ctx = this,
                    node = node,
                    peerIp = peerIp,
                    uri = uri,
                    name = name,
                    size = size,
                    transferId = finalTid,
                    peerName = peerName,
                    contentHash = contentHash,
                    threadCount = threadCount,
                    notifId = NOTIF_ID,
                    speedTracker = senderSpeedTracker,
                    currentProgressBytes = currentProgressBytes,
                    isSkipRequested = { skipRequested },
                    clearSkipRequested = { skipRequested = false },
                    fileIndex = fileIndex,
                    fileCount = fileCount,
                    resumeOffset = currentResumeOffset
                )
                stTransMs = res.elapsedMs
                stSpeedMbps = res.avgMbps
                return if (res.skipped) -2L else res.totalSent
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("cancelled: ${e.message}")
                }
                val errClass = e.javaClass.simpleName
                lastErr = e.message ?: errClass
                lastFailReason = "conn:${errClass.take(10)}"
                val isConnErr = e is SocketException || e is IOException
                if (!isConnErr || sendAttempt >= 3) break

                delay(300L)
                finalTid = UUID.randomUUID().toString()
                val retryOffer = SenderHandshake.buildOfferJson(
                    finalTid, contentHash, name, size, currentResumeOffset, relativePath, fileIndex, fileCount
                )
                val newOff = SenderHandshake.retryOffer(node, peerIp, finalTid, retryOffer)
                    ?: break
                currentResumeOffset = newOff
            }
        }

        val curF2 = AtomController.transferState.value
        val skipF2 = when (curF2) {
            is TransferState.Running -> curF2.transferId != transferId
            is TransferState.Idle, is TransferState.Paused,
            is TransferState.Success, is TransferState.UpdatePending -> true
            else -> false
        }
        if (!skipF2) {
            AtomController.transferState.value = TransferState.Failed(
                transferId, peerName, name, lastErr ?: "ошибка", peerIp, contentHash
            )
        }
        TransferNotification.update(
            this, NOTIF_ID, TransferNotification.buildFailed(this, transferId, peerName, name, lastErr ?: "соединение")
        )
        return -1L
    }

    private fun finishWithError(peerName: String, reason: String) {
        TransferNotification.update(
            this, NOTIF_ID, TransferNotification.buildFailed(this, "prep", peerName, "—", reason)
        )
        stopSelf()
    }

    override fun onTimeout(startId: Int) {
        InAppLogger.err("FileSenderService", "FGS timeout startId=$startId -> stopSelf")
        keepAliveJob?.cancel()
        keepAliveJob = null
        currentJob?.cancel()
        if (AtomController.transferState.value is TransferState.Running) {
            AtomController.transferState.value = TransferState.Failed(
                "timeout", lastPeerName, pausedName ?: "—", "Истекло время работы сервиса", lastPeerIp, ""
            )
        }
        stopSelf(startId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        try { TransferNotification.cancel(this, NOTIF_ID) } catch (_: Exception) {}
        try { AtomController.setTransferActive(false) } catch (_: Exception) {}
        if (!AtomController.transferActive && !FileReceiver.isBusy) {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.bindProcessToNetwork(null)
            } catch (_: Exception) {}
            try { WifiNetworkConnector.unbind(recreateUdp = true) } catch (_: Exception) {}
            try { AtomController.wifiDirect?.forgetAllGroups() } catch (_: Exception) {}
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                wm?.reconnect()
            } catch (_: Exception) {}
            InAppLogger.d("FileSenderService", "B112: network/P2P cleanup (idle)")
        } else {
            InAppLogger.d("FileSenderService", "B112: skip network cleanup (other transfer active)")
        }
        try { AtomController.resumeContinuousIfIdle() } catch (_: Exception) {}
        SenderHandshake.detachFromNode(AtomController.meshNode)
        SenderHandshake.clearPending()
        TransferNotification.resetCache(NOTIF_ID)
        PowerLocks.releaseWifi(wifiLock)
        PowerLocks.release(wakeLock)
        scope.cancel()
        InAppLogger.d("FileSenderService", "onDestroy, locks released")
        super.onDestroy()
    }
}
