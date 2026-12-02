package com.garickbox.atom

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mesh.core.InAppLogger
import com.mesh.core.PowerLocks

class FileReceiverService : Service() {

    companion object {
        private const val NOTIF_ID = 2002

        const val ACTION_CANCEL_RECEIVE = "com.garickbox.atom.CANCEL_RECEIVE"

        fun start(ctx: Context, fileName: String, totalSize: Long,
                  peerName: String = "?", transferId: String = "",
                  fileIndex: Int = 0, fileCount: Int = 0) {
            val i = Intent(ctx, FileReceiverService::class.java).apply {
                action = "START"
                putExtra("fileName", fileName)
                putExtra("totalSize", totalSize)
                putExtra("peerName", peerName)
                putExtra("transferId", transferId)
                putExtra("fileIndex", fileIndex)
                putExtra("fileCount", fileCount)
            }
            try {
                ContextCompat.startForegroundService(ctx, i)
            } catch (e: Exception) {
                InAppLogger.d("FileReceiverService", "start error: ${e.message}")
            }
        }

        fun updateProgress(ctx: Context, fileName: String, written: Long, total: Long) {
            receiverSpeedTracker.onProgress(written)
            val bps = receiverSpeedTracker.bytesPerSecond()
            val cur = AtomController.transferState.value
            // B234 axiom#444: fallback на атомарные счётчики сессии (cur может быть Idle после finalize)
            val fi = (cur as? TransferState.Running)?.fileIndex?.takeIf { it > 0 } ?: currentFileIndex
            val fc = (cur as? TransferState.Running)?.fileCount?.takeIf { it > 0 } ?: currentFileCount
            instance?.updateNotif(fileName, written, total, bps, fi, fc)
            // B75#11 + B117: TCP может прийти до onStartCommand → currentTransferId пуст.
            // Fallback: берём tid из текущего Running state (сохранён FileReceiver.onOffer).
            val activeTid = currentTransferId.ifBlank {
                (AtomController.transferState.value as? TransferState.Running)?.transferId ?: ""
            }
            if (activeTid.isNotBlank()) {
                // B238 axiom#472: throttle Running — 4 thread давали 60+/sec → UI lag
                val now = System.currentTimeMillis()
                if (now - lastStateAt > 500L) {
                    lastStateAt = now
                    AtomController.transferState.value = TransferState.Running(
                        transferId = activeTid,
                        peerName = currentPeerName,
                        fileName = fileName,
                        bytesSent = written,
                        bytesTotal = total,
                        bytesPerSecond = bps,
                        isReceiver = true,
                        fileIndex = fi,
                        fileCount = fc
                    )
                }
            }
        }

        fun setPeerInfo(peerName: String, transferId: String, fileIndex: Int = 0, fileCount: Int = 0) {
            currentPeerName = peerName
            currentTransferId = transferId
            currentFileIndex = fileIndex
            currentFileCount = fileCount
            receiverSpeedTracker.reset()
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, FileReceiverService::class.java))
            } catch (_: Exception) {}
        }

        @Volatile
        private var instance: FileReceiverService? = null
        private val activeFinalizes = java.util.concurrent.atomic.AtomicInteger(0)
        fun isFinalizing(): Boolean = activeFinalizes.get() > 0  // B523 axiom#523

        fun finalizeStart() { activeFinalizes.incrementAndGet() }
        fun finalizeEnd(ctx: Context) {
            val remaining = activeFinalizes.decrementAndGet()
            if (remaining <= 0) {
                activeFinalizes.set(0)
                // Не убивать сервис если есть активные приёмы
                if (FileReceiver.isBusy) {
                    InAppLogger.d("FileReceiverService",
                        "finalizeEnd: busy=true — keep service alive")
                } else {
                    stop(ctx)
                }
            }
        }
        private val receiverSpeedTracker = SpeedTracker()
        private var currentPeerName: String = "?"
        private var currentTransferId: String = ""
        @Volatile private var currentFileIndex: Int = 0
        @Volatile private var currentFileCount: Int = 0
        @Volatile private var lastStateAt: Long = 0L
    }

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        try { AtomController.setTransferActive(true) } catch (_: Exception) {}
        instance = this
        // B114: startForeground try/catch — revocation POST_NOTIFICATIONS → SecurityException
        try {
            startForeground(NOTIF_ID, buildNotif("Подготовка", 0, 0, 0L))
        } catch (e: Exception) {
            InAppLogger.err("FileReceiverService", "B114: startForeground fail: ${e.message}")
            try { AtomController.setTransferActive(false) } catch (_: Exception) {}
            instance = null
            stopSelf()
            return
        }
        wifiLock = PowerLocks.acquireWifi(this, "atom-recv-wifi")
        wakeLock = PowerLocks.acquireWake(this, "atom-recv-wake")
        InAppLogger.d("FileReceiverService", "onCreate, locks acquired")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_RECEIVE) {
            InAppLogger.d("FileReceiverService", "cancel receive action")
            FileReceiver.cancelActiveReceive(this)
            return START_NOT_STICKY
        }
        val fileName = intent?.getStringExtra("fileName") ?: "файл"
        val total = intent?.getLongExtra("totalSize", 0L) ?: 0L
        val peerName = intent?.getStringExtra("peerName") ?: "?"
        val transferId = intent?.getStringExtra("transferId") ?: ""
        // null (после ребута системы) — не держим lock'и
        if (intent?.action == null && fileName == "файл") {
            InAppLogger.d("FileReceiverService", "onStartCommand null — stopSelf")
            stopSelf()
            return START_NOT_STICKY
        }
        val fIdx = intent?.getIntExtra("fileIndex", 0) ?: 0
        val fCnt = intent?.getIntExtra("fileCount", 0) ?: 0
        setPeerInfo(peerName, transferId, fIdx, fCnt)
        InAppLogger.d("FileReceiverService", "start: $fileName ($total b) file $fIdx/$fCnt")
        updateNotif(fileName, 0, total)
        return START_STICKY
    }

    @Volatile private var lastNotifAt: Long = 0L
    private var lastNotifKey: String = ""

    @Synchronized
    private fun updateNotif(
        fileName: String, written: Long, total: Long, bps: Long = 0L,
        fileIndex: Int = 0, fileCount: Int = 0
    ) {
        try {
            val now = System.currentTimeMillis()
            if (now - lastNotifAt < 500L) return
            val notif = buildNotif(fileName, written, total, bps, fileIndex, fileCount)
            val title = notif.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() ?: ""
            val text  = notif.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString() ?: ""
            val key = title + "|" + text
            if (key == lastNotifKey) { lastNotifAt = now; return }
            lastNotifKey = key
            lastNotifAt = now
            val nm = androidx.core.app.NotificationManagerCompat.from(this)
            nm.notify(NOTIF_ID, notif)
        } catch (_: SecurityException) {}
    }

    private fun buildNotif(
        fileName: String, written: Long, total: Long, bps: Long,
        fileIndex: Int = 0, fileCount: Int = 0
    ): Notification {
        val pct = if (total > 0) ((written * 100) / total).toInt() else 0
        val text = buildString {
            if (total > 0) append("${formatBytes(written)} / ${formatBytes(total)}")
            else append(formatBytes(written))
            if (bps > 0) append("  ·  ${formatSpeed(bps)}")
        }
        // Кнопка "Отменить" — PendingIntent на этот же сервис
        val cancelIntent = Intent(this, FileReceiverService::class.java).apply {
            action = ACTION_CANCEL_RECEIVE
        }
        val cancelFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            android.app.PendingIntent.FLAG_IMMUTABLE
        val cancelPi = if (android.os.Build.VERSION.SDK_INT >= 26) {
            android.app.PendingIntent.getForegroundService(this, 3001, cancelIntent, cancelFlags)
        } else {
            android.app.PendingIntent.getService(this, 3001, cancelIntent, cancelFlags)
        }

        return NotificationCompat.Builder(this, NotificationHelper.CHANNEL_TRANSFER)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(
                "📥 Приём: $fileName" +
                if (fileCount > 0) " · файл $fileIndex/$fileCount" else ""
            )
            .setContentText(text)
            .setProgress(100, pct, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            // B88: явная Cancel action (была, но проверяем что не потеряна)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Отменить", cancelPi)
            .setDeleteIntent(cancelPi)
            .build()
    }

    private fun formatSpeed(bps: Long): String {
        val mbps = bps / 1024.0 / 1024.0
        return "%.1f МБ/с".format(mbps)
    }

    override fun onDestroy() {
        lastNotifKey = ""
        lastNotifAt = 0L
        try { AtomController.setTransferActive(false) } catch (_: Exception) {}
        if (!AtomController.nfcFlowActive && !AtomController.transferActive && !FileReceiver.isBusy) {
            try { AtomController.closeHotspot() } catch (_: Exception) {}
            try { AtomController.closeQrP2pChannel() } catch (_: Exception) {}
        }
        // B233 axiom#442: НЕТ P2P cleanup тут! FileReceiverService = FGS per file.
        // onDestroy вызывается после КАЖДОГО файла → forgetAllGroups убьёт P2P
        // → file 2+ ENETUNREACH. P2P cleanup ТОЛЬКО в FileSenderService.onDestroy
        // (после серии) и QrShareActivity.onDestroy (host закрыт).
        // B194: resume continuousDiscover после приёма (axiom#225)
        try { AtomController.resumeContinuousIfIdle() } catch (_: Exception) {}
        instance = null
        PowerLocks.releaseWifi(wifiLock)
        PowerLocks.release(wakeLock)
        InAppLogger.d("FileReceiverService", "onDestroy, locks released")
        super.onDestroy()
    }

    override fun onTimeout(startId: Int) {
        InAppLogger.err("FileReceiverService", "FGS timeout startId=$startId -> cancel & stopSelf")
        try { FileReceiver.cancelActiveReceive(this) } catch (_: Exception) {}
        stopSelf(startId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun formatBytes(b: Long): String {
        if (b < 1024) return "$b Б"
        if (b < 1024 * 1024) return "%.1f КБ".format(b / 1024.0)
        if (b < 1024 * 1024 * 1024) return "%.1f МБ".format(b / 1024.0 / 1024.0)
        return "%.1f ГБ".format(b / 1024.0 / 1024.0 / 1024.0)
    }
}

