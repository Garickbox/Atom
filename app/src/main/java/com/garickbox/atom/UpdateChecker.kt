package com.garickbox.atom

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.mesh.core.InAppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Координатор OTA-обновлений: состояние скачивания и UI-диалоги,
 * делегирующий GitHub API -> GitHubReleaseClient и проверку/установку APK -> ApkSignatureVerifier.
 */
object UpdateChecker {

    private const val NOTIF_ID = 2001

    data class Release(val buildNumber: Int, val tag: String, val apkUrl: String, val apkName: String)
    data class DownloadedApk(val uri: Uri, val name: String, val dateAdded: Long)

    sealed class CheckResult {
        data class Available(val release: Release) : CheckResult()
        object UpToDate : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    private var pendingRelease: Release? = null
    private val autoUpdateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoUpdateMutex = AtomicBoolean(false)
    private val downloadMutex = AtomicBoolean(false)

    @Volatile var isDownloading: Boolean = false
        private set
    @Volatile var currentRelease: Release? = null
        private set
    @Volatile var currentDownloaded: Long = 0L
        private set
    @Volatile var currentTotal: Long = 0L
        private set
    @Volatile private var forceReinstall: Boolean = false

    private val progressListeners = CopyOnWriteArrayList<(Long, Long) -> Unit>()
    private val finishListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    fun addProgressListener(l: (Long, Long) -> Unit) {
        if (!progressListeners.contains(l)) progressListeners.add(l)
    }

    fun removeProgressListener(l: (Long, Long) -> Unit) {
        progressListeners.remove(l)
    }

    fun addFinishListener(l: (Boolean) -> Unit) {
        if (!finishListeners.contains(l)) finishListeners.add(l)
    }

    fun removeFinishListener(l: (Boolean) -> Unit) {
        finishListeners.remove(l)
    }

    fun setForceReinstall(v: Boolean) {
        forceReinstall = v
    }

    suspend fun checkForUpdateDetailed(context: Context): CheckResult =
        GitHubReleaseClient.fetchLatestDetailed(context, useCache = true)

    suspend fun checkForUpdate(context: Context): Release? {
        return when (val r = GitHubReleaseClient.fetchLatestDetailed(context, useCache = false)) {
            is CheckResult.Available -> r.release
            else -> null
        }
    }

    fun promptAndInstall(activity: Activity, release: Release) {
        val cur = ApkSignatureVerifier.currentVersionCode(activity)
        AlertDialog.Builder(activity)
            .setTitle("Доступно обновление")
            .setMessage("Новая: ${release.tag}\nТекущая: build-$cur\n\nПосле скачивания откроется системный установщик.")
            .setPositiveButton("Обновить") { _, _ -> startOrRequest(activity, release) }
            .setNegativeButton("Позже", null)
            .show()
    }

    fun startOrRequest(activity: Activity, release: Release) {
        if (Build.VERSION.SDK_INT >= 26 && !canInstall(activity)) {
            pendingRelease = release
            ApkSignatureVerifier.requestInstallPermission(activity)
            return
        }
        pendingRelease = null
        downloadAndInstall(activity, release)
    }

    fun checkPending(activity: Activity) {
        val pending = pendingRelease ?: return
        if (Build.VERSION.SDK_INT >= 26 && !canInstall(activity)) return
        pendingRelease = null
        downloadAndInstall(activity, pending)
    }

    fun canInstall(ctx: Context): Boolean = ApkSignatureVerifier.canInstall(ctx)

    internal fun findDownloadedApk(ctx: Context): DownloadedApk? =
        ApkSignatureVerifier.findDownloadedApk(ctx, forceReinstall)

    fun installApkFromUriPublic(ctx: Context, apkUri: Uri) {
        ApkSignatureVerifier.installApkFromUri(ctx, apkUri)
    }

    internal fun saveApkToDownloads(ctx: Context, apk: File, tag: String): Uri? =
        ApkSignatureVerifier.saveApkToDownloads(ctx, apk, tag)

    internal fun downloadAndInstall(
        activity: Activity,
        release: Release,
        onProgress: ((Long, Long) -> Unit)? = null,
        onFinish: ((Boolean) -> Unit)? = null
    ) {
        if (!downloadMutex.compareAndSet(false, true)) {
            try { onFinish?.invoke(false) } catch (_: Exception) {}
            return
        }
        try {
            isDownloading = true
            currentRelease = release
            currentDownloaded = 0L
            currentTotal = 0L
            val useNotification = onProgress == null && progressListeners.isEmpty()
            if (useNotification) {
                Toast.makeText(activity, "Скачиваю ${release.tag}…", Toast.LENGTH_SHORT).show()
                showNotification(activity, release, 0, 0, true)
            }

            val existingApk = findDownloadedApk(activity)
            if (existingApk != null) {
                isDownloading = false
                currentRelease = null
                if (useNotification) hideNotification(activity)
                ApkSignatureVerifier.installApkFromUri(activity, existingApk.uri)
                finishListeners.forEach { l -> try { l(true) } catch (_: Exception) {} }
                if (onFinish != null) activity.runOnUiThread { onFinish.invoke(true) }
                return
            }

            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    activity.contentResolver.delete(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${android.provider.MediaStore.Downloads.DISPLAY_NAME} LIKE ? AND ${android.provider.MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                        arrayOf("Atom%.apk", "Download/Atom/Documents%")
                    )
                } catch (_: Exception) {}
            }

            Thread {
                try {
                    val dir = File(activity.cacheDir, "apk").apply { mkdirs() }
                    val out = File(dir, "atom-${release.tag}.apk")
                    if (out.exists()) out.delete()
                    val client = OkHttpClient.Builder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS)
                        .build()
                    val ok = GitHubReleaseClient.downloadWithRanges(client, release.apkUrl, out) { d, t ->
                        currentDownloaded = d
                        currentTotal = t
                        progressListeners.forEach { l -> try { l(d, t) } catch (_: Exception) {} }
                        if (onProgress != null) {
                            activity.runOnUiThread { onProgress.invoke(d, t) }
                        } else if (useNotification) {
                            showNotification(activity, release, d, t, false)
                        }
                    }
                    if (!ok) throw IllegalStateException("download failed")
                    try { saveApkToDownloads(activity, out, release.tag) } catch (_: Exception) {}
                    if (useNotification) hideNotification(activity)
                    activity.runOnUiThread {
                        finishListeners.forEach { l -> try { l(true) } catch (_: Exception) {} }
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        if (onFinish != null) {
                            onFinish.invoke(true)
                        } else if (!useNotification) {
                            Toast.makeText(activity, "Скачано. Открываю установщик…", Toast.LENGTH_SHORT).show()
                        }
                        ApkSignatureVerifier.installApk(activity, out)
                    }
                } catch (e: Exception) {
                    InAppLogger.d("UpdateChecker", "download error: ${e.message}")
                    if (useNotification) hideNotification(activity)
                    activity.runOnUiThread {
                        finishListeners.forEach { l -> try { l(false) } catch (_: Exception) {} }
                        if (onFinish != null) {
                            onFinish.invoke(false)
                        } else if (!useNotification) {
                            Toast.makeText(activity, "Ошибка загрузки: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                } finally {
                    isDownloading = false
                    currentRelease = null
                }
            }.start()
        } finally {
            downloadMutex.set(false)
        }
    }

    fun startAutoUpdate(ctx: Context): String {
        val app = ctx.applicationContext
        if (isDownloading) return "DOWNLOADING ${currentRelease?.tag ?: "?"}"
        if (!autoUpdateMutex.compareAndSet(false, true)) return "ALREADY_SCHEDULED"
        autoUpdateScope.launch {
            try { startAutoUpdateBlocking(app) } catch (e: Exception) {
                InAppLogger.err("UpdateChecker", "autoUpdate: ${e.message}")
            } finally {
                autoUpdateMutex.set(false)
            }
        }
        return "SCHEDULED"
    }

    private fun startAutoUpdateBlocking(app: Context): String {
        val release = try {
            kotlinx.coroutines.runBlocking { checkForUpdate(app) }
        } catch (e: Exception) {
            return "CHECK_ERROR ${e.message ?: "?"}"
        } ?: return "ALREADY_LATEST build=${ApkSignatureVerifier.currentVersionCode(app)}"
        if (Build.VERSION.SDK_INT >= 26 && !canInstall(app)) {
            return "MISSING_PERMISSION REQUEST_INSTALL_PACKAGES"
        }
        if (isDownloading) return "DOWNLOADING ${currentRelease?.tag ?: "?"}"
        isDownloading = true
        currentRelease = release
        currentDownloaded = 0L
        currentTotal = 0L
        Thread {
            try {
                val dir = File(app.cacheDir, "apk").apply { mkdirs() }
                val out = File(dir, "atom-${release.tag}.apk")
                if (out.exists()) out.delete()
                val client = OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build()
                val ok = GitHubReleaseClient.downloadWithRanges(client, release.apkUrl, out) { d, t ->
                    currentDownloaded = d
                    currentTotal = t
                }
                if (!ok) throw IllegalStateException("download failed")
                try { saveApkToDownloads(app, out, release.tag) } catch (_: Exception) {}
                ApkSignatureVerifier.installApk(app, out)
            } catch (e: Exception) {
                InAppLogger.err("UpdateChecker", "auto-OTA: ${e.message ?: "?"}")
            } finally {
                isDownloading = false
                currentRelease = null
            }
        }.start()
        return "DOWNLOADING ${release.tag} build=${release.buildNumber}"
    }

    private fun showNotification(
        activity: Activity,
        release: Release,
        downloaded: Long,
        total: Long,
        indeterminate: Boolean
    ) {
        val pct = if (total > 0) ((downloaded * 100) / total).toInt() else 0
        val text = if (total > 0) "${formatBytes(downloaded)} / ${formatBytes(total)}" else formatBytes(downloaded)
        val notif = NotificationCompat.Builder(activity, NotificationHelper.CHANNEL_TRANSFER)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Скачиваю обновление ${release.tag}")
            .setContentText(text)
            .setProgress(100, pct, indeterminate || total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
        try {
            NotificationManagerCompat.from(activity).notify(NOTIF_ID, notif)
        } catch (_: SecurityException) {}
    }

    private fun hideNotification(activity: Activity) {
        try {
            NotificationManagerCompat.from(activity).cancel(NOTIF_ID)
        } catch (_: Exception) {}
    }

    private fun formatBytes(b: Long): String {
        if (b < 1024) return "$b Б"
        if (b < 1024 * 1024) return "%.1f КБ".format(b / 1024.0)
        if (b < 1024 * 1024 * 1024) return "%.1f МБ".format(b / 1024.0 / 1024.0)
        return "%.1f ГБ".format(b / 1024.0 / 1024.0 / 1024.0)
    }
}
