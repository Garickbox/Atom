package com.garickbox.atom

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import com.mesh.core.InAppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

object UpdateChecker {

    private const val REPO = "Garickbox/Atom"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val NOTIF_ID = 2001

    data class Release(val buildNumber: Int, val tag: String, val apkUrl: String, val apkName: String)

    /** Ожидание разрешения на установку — если пользователь ушёл в Settings. */
    private var pendingRelease: Release? = null

    private val checkMutex = java.util.concurrent.atomic.AtomicBoolean(false)
    // B119: TTL-кеш checkForUpdate (5 мин) — GitHub 60 req/hour для unauth
    @Volatile private var lastCheckAt: Long = 0L
    @Volatile private var lastRelease: Release? = null
    private val CHECK_TTL_MS = 5 * 60 * 1000L
    // B113: долгоживущий scope с SupervisorJob — без утечки на каждый вызов
    private val autoUpdateScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val autoUpdateMutex = java.util.concurrent.atomic.AtomicBoolean(false)
    // B119: mutex для downloadAndInstall — не даёт 2 параллельным download'ам
    private val downloadMutex = java.util.concurrent.atomic.AtomicBoolean(false)

    // B10d: shared state для OTA-загрузки (выживает сворачивание Activity)
    @Volatile var isDownloading: Boolean = false
        private set
    @Volatile var currentDownloaded: Long = 0L
        private set
    @Volatile var currentTotal: Long = 0L
        private set
    @Volatile var currentRelease: Release? = null
        private set

    private val progressListeners = java.util.concurrent.CopyOnWriteArrayList<(Long, Long) -> Unit>()
    private val finishListeners = java.util.concurrent.CopyOnWriteArrayList<(Boolean) -> Unit>()

    // B112: dedup — повторный add тех же listener'ов не плодит дубликаты
    fun addProgressListener(l: (Long, Long) -> Unit) {
        if (!progressListeners.contains(l)) progressListeners.add(l)
    }
    fun removeProgressListener(l: (Long, Long) -> Unit) { progressListeners.remove(l) }
    fun addFinishListener(l: (Boolean) -> Unit) {
        if (!finishListeners.contains(l)) finishListeners.add(l)
    }
    fun removeFinishListener(l: (Boolean) -> Unit) { finishListeners.remove(l) }

    /** B119: детальный результат — отличаем «нет обновления» от «ошибка сети». */
    sealed class CheckResult {
        data class Available(val release: Release) : CheckResult()
        object UpToDate : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    suspend fun checkForUpdateDetailed(context: Context): CheckResult = withContext(Dispatchers.IO) {
        // B119: TTL-кеш — не спамим GitHub (60 req/hour unauth)
        val now = System.currentTimeMillis()
        if (now - lastCheckAt < CHECK_TTL_MS) {
            val cached = lastRelease
            return@withContext if (cached != null) CheckResult.Available(cached)
                else CheckResult.UpToDate
        }
        try {
            val client = OkHttpClient()
            val req = Request.Builder()
                .url(API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "Atom-Android")
                .build()
            val resp = client.newCall(req).execute()
            if (!resp.isSuccessful) {
                InAppLogger.d("UpdateChecker", "B119: http ${resp.code}")
                return@withContext CheckResult.Error("HTTP ${resp.code}")
            }
            val body = resp.body?.string()
            if (body == null) {
                return@withContext CheckResult.Error("empty body")
            }
            val json = JSONObject(body)
            val tag = json.getString("tag_name")
            val buildNum = tag.removePrefix("build-").toIntOrNull()
                ?: return@withContext CheckResult.Error("bad tag: $tag")
            val current = currentVersionCode(context)
            if (buildNum <= current) {
                lastCheckAt = now
                lastRelease = null
                return@withContext CheckResult.UpToDate
            }
            val assets = json.getJSONArray("assets")
            if (assets.length() == 0) return@withContext CheckResult.Error("no assets")
            val asset = assets.getJSONObject(0)
            val rel = Release(buildNum, tag,
                asset.getString("browser_download_url"),
                asset.getString("name"))
            lastCheckAt = now
            lastRelease = rel
            CheckResult.Available(rel)
        } catch (e: Exception) {
            InAppLogger.d("UpdateChecker", "B119: check error: ${e.message}")
            // НЕ обновляем lastCheckAt при error — следующий вызов попробует снова
            CheckResult.Error(e.message ?: "network error")
        }
    }

    suspend fun checkForUpdate(context: Context): Release? = withContext(Dispatchers.IO) {
        if (!checkMutex.compareAndSet(false, true)) {
            InAppLogger.d("UpdateChecker", "check in progress — skip")
            return@withContext null
        }
        try {
            val client = OkHttpClient()
            val req = Request.Builder()
                .url(API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "Atom-Android")
                .build()
            val resp = client.newCall(req).execute()
            if (!resp.isSuccessful) {
                InAppLogger.d("UpdateChecker", "api http ${resp.code}")
                return@withContext null
            }
            val body = resp.body?.string() ?: return@withContext null
            val json = JSONObject(body)
            val tag = json.getString("tag_name")
            val buildNum = tag.removePrefix("build-").toIntOrNull() ?: return@withContext null
            val current = currentVersionCode(context)
            if (buildNum <= current) return@withContext null
            val assets = json.getJSONArray("assets")
            if (assets.length() == 0) return@withContext null
            val asset = assets.getJSONObject(0)
            val url = asset.getString("browser_download_url")
            val name = asset.getString("name")
            Release(buildNum, tag, url, name)
        } catch (e: Exception) {
            InAppLogger.d("UpdateChecker", "check error: ${e.message}")
            null
        } finally {
            checkMutex.set(false)
        }
    }

    fun promptAndInstall(activity: Activity, release: Release) {
        val cur = currentVersionCode(activity)
        AlertDialog.Builder(activity)
            .setTitle("Доступно обновление")
            .setMessage("Новая: ${release.tag}\nТекущая: build-$cur\n\nПосле скачивания откроется системный установщик.")
            .setPositiveButton("Обновить") { _, _ ->
                startOrRequest(activity, release)
            }
            .setNegativeButton("Позже", null)
            .show()
    }

    /**
     * Старт скачивания. Если нет разрешения — запоминаем release и уходим в Settings,
     * после возврата onResume вызовет checkPending() и продолжит.
     */
    fun startOrRequest(activity: Activity, release: Release) {
        if (Build.VERSION.SDK_INT >= 26 && !canInstall(activity)) {
            pendingRelease = release
            InAppLogger.d("UpdateChecker", "no install permission, opening settings")
            requestInstallPermission(activity)
            return
        }
        pendingRelease = null
        downloadAndInstall(activity, release)
    }

    /**
     * Вызывать из MainActivity.onResume — если ожидали разрешение и оно выдано, стартуем.
     */
    fun checkPending(activity: Activity) {
        val pending = pendingRelease ?: return
        if (Build.VERSION.SDK_INT >= 26 && !canInstall(activity)) {
            return // разрешение ещё не выдано
        }
        pendingRelease = null
        InAppLogger.d("UpdateChecker", "pending release resumed: ${pending.tag}")
        downloadAndInstall(activity, pending)
    }

    internal fun downloadAndInstall(
        activity: Activity,
        release: Release,
        onProgress: ((Long, Long) -> Unit)? = null,
        onFinish: ((Boolean) -> Unit)? = null
    ) {
        // B119: mutex — 2 параллельных download'а (manual + TestApi) не должны пересекаться
        if (!downloadMutex.compareAndSet(false, true)) {
            InAppLogger.d("UpdateChecker", "B119: download already in progress — skip")
            try { onFinish?.invoke(false) } catch (_: Exception) {}
            return
        }
        try {
        InAppLogger.d("UpdateChecker", "download start: ${release.apkUrl}")
        isDownloading = true
        currentRelease = release
        currentDownloaded = 0L
        currentTotal = 0L
        // notification-flow только если нет callbacks И нет listeners
        val useNotification = onProgress == null && progressListeners.isEmpty()
        if (useNotification) {
            Toast.makeText(activity, "Скачиваю ${release.tag}…", Toast.LENGTH_SHORT).show()
            showNotification(activity, release, 0, 0, true)
        }

        // B78: если готовый APK уже скачан — НЕ пере-скачивать, НЕ удалять,
        // сразу installer. axiom#45: файл не должен пропадать при возврате в Атом.
        val existingApk = findDownloadedApk(activity)
        if (existingApk != null) {
            InAppLogger.d("UpdateChecker",
                "B78: reuse downloaded APK " + existingApk.name + " → installer")
            isDownloading = false
            currentRelease = null
            if (useNotification) hideNotification(activity)
            try {
                installApkFromUri(activity, existingApk.uri)
            } catch (e: Exception) {
                InAppLogger.err("UpdateChecker", "B78 reuse install: " + e.message)
                Toast.makeText(activity,
                    "Не удалось открыть установщик: " + e.message, Toast.LENGTH_LONG).show()
            }
            finishListeners.forEach { l -> try { l(true) } catch (_: Exception) {} }
            if (onFinish != null) activity.runOnUiThread { onFinish.invoke(true) }
            return
        }

        // B10d.1: удалить старые Atom*.apk ДО начала скачивания (не после).
        // B78: сюда доходит только если findDownloadedApk вернул null — файла нет, чистим остатки.
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                val deleted = activity.contentResolver.delete(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${android.provider.MediaStore.Downloads.DISPLAY_NAME} LIKE ? AND ${android.provider.MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                    arrayOf("Atom%.apk", "Download/Atom/Documents%")
                )
                InAppLogger.d("UpdateChecker", "pre-download delete Atom*.apk: $deleted")
            } catch (e: Exception) {
                InAppLogger.d("UpdateChecker", "pre-download delete error: ${e.message}")
            }
        }

        Thread {
            try {
                // B78: external files — HyperOS не чистит cacheDir/apk между сессиями
                val dir = (activity.getExternalFilesDir(null)?.let { File(it, "apk") }
                    ?: File(activity.cacheDir, "apk")).apply { mkdirs() }
                val out = File(dir, "atom-${release.tag}.apk")
                if (out.exists()) out.delete()
                val client = OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build()
                val ok = downloadWithRanges(client, release.apkUrl, out) { d, t ->
                    currentDownloaded = d
                    currentTotal = t
                    // listeners (без runOnUiThread — вызывающий сам разберётся)
                    progressListeners.forEach { l -> try { l(d, t) } catch (_: Exception) {} }
                    if (onProgress != null) {
                        activity.runOnUiThread { onProgress.invoke(d, t) }
                    } else if (useNotification) {
                        showNotification(activity, release, d, t, false)
                    }
                }
                if (!ok) throw IllegalStateException("download failed")
                InAppLogger.d("UpdateChecker",
                    "download done: ${out.length()} bytes")
                try { saveApkToDownloads(activity, out, release.tag) } catch (_: Exception) {}
                if (useNotification) hideNotification(activity)
                activity.runOnUiThread {
                    // B113: listeners вызываем ДО isFinishing — диалог должен закрыться
                    finishListeners.forEach { l -> try { l(true) } catch (_: Exception) {} }
                    if (activity.isFinishing || activity.isDestroyed) {
                        InAppLogger.d("UpdateChecker",
                            "B113: skip installer (destroyed), APK в ${out.absolutePath}")
                        return@runOnUiThread
                    }
                    if (onFinish != null) {
                        onFinish.invoke(true)
                    } else if (!useNotification) {
                        Toast.makeText(activity,
                            "Скачано. Открываю установщик…",
                            Toast.LENGTH_SHORT).show()
                    }
                    installApk(activity, out)
                }
            } catch (e: Exception) {
                InAppLogger.d("UpdateChecker", "download error: ${e.message}")
                if (useNotification) hideNotification(activity)
                activity.runOnUiThread {
                    finishListeners.forEach { l -> try { l(false) } catch (_: Exception) {} }
                    if (onFinish != null) {
                        onFinish.invoke(false)
                    } else if (!useNotification) {
                        Toast.makeText(activity,
                            "Ошибка загрузки: ${e.message}",
                            Toast.LENGTH_LONG).show()
                    }
                }
            }
            finally {
                isDownloading = false
                currentRelease = null
            }
        }.start()
        } finally {
            // B119: release после того как Thread запущен (или упал)
            // Фактический download идёт в Thread, поэтому mutex держим ТОЛЬКО для spawn
            downloadMutex.set(false)
        }
    }

    private fun downloadWithRanges(
        client: OkHttpClient,
        url: String,
        outFile: File,
        onProgress: (Long, Long) -> Unit
    ): Boolean {
        val headReq = Request.Builder().url(url).head().header("User-Agent", "Atom-Android").build()
        var totalSize = 0L
        var acceptsRanges = false
        try {
            client.newCall(headReq).execute().use { resp ->
                if (!resp.isSuccessful) return downloadSingle(client, url, outFile, onProgress)
                totalSize = resp.header("Content-Length")?.toLongOrNull() ?: 0L
                acceptsRanges = resp.header("Accept-Ranges") == "bytes"
                InAppLogger.d("UpdateChecker", "HEAD: size=$totalSize ranges=$acceptsRanges")
            }
        } catch (e: Exception) {
            InAppLogger.d("UpdateChecker", "HEAD error: ${e.message}")
            return downloadSingle(client, url, outFile, onProgress)
        }

        if (totalSize < 2_000_000L || !acceptsRanges) {
            InAppLogger.d("UpdateChecker", "fallback single (small/no ranges)")
            return downloadSingle(client, url, outFile, onProgress)
        }

        val threads = 4
        val chunkSize = (totalSize + threads - 1) / threads
        val downloaded = java.util.concurrent.atomic.AtomicLong(0L)
        val lastNotif = java.util.concurrent.atomic.AtomicLong(0L)
        val okRef = java.util.concurrent.atomic.AtomicBoolean(true)

        try {
            java.io.RandomAccessFile(outFile, "rw").use { it.setLength(totalSize) }
        } catch (e: Exception) {
            return downloadSingle(client, url, outFile, onProgress)
        }

        val startTime = System.currentTimeMillis()
        val jobs = (0 until threads).map { i ->
            val threadStart = i * chunkSize
            val threadEnd = minOf(threadStart + chunkSize, totalSize) - 1
            if (threadStart > threadEnd) return@map null
            Thread {
                try {
                    val req = Request.Builder().url(url)
                        .header("Range", "bytes=$threadStart-$threadEnd")
                        .header("User-Agent", "Atom-Android")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.code != 206) throw IllegalStateException("HTTP ${resp.code}")
                        val body = resp.body ?: throw IllegalStateException("null body")
                        java.io.RandomAccessFile(outFile, "rw").use { raf ->
                            raf.seek(threadStart)
                            val input = java.io.BufferedInputStream(body.byteStream(), 256 * 1024)
                            val buf = ByteArray(256 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                raf.write(buf, 0, read)
                                val total = downloaded.addAndGet(read.toLong())
                                val now = System.currentTimeMillis()
                                val prev = lastNotif.get()
                                if (now - prev > 400 && lastNotif.compareAndSet(prev, now)) {
                                    onProgress(total, totalSize)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    InAppLogger.d("UpdateChecker", "thread $i error: ${e.message}")
                    okRef.set(false)
                }
            }.apply { isDaemon = true; start() }
        }
        jobs.forEach { it?.join() }

        val elapsed = (System.currentTimeMillis() - startTime) / 1000.0
        val speed = if (elapsed > 0) totalSize / 1024.0 / 1024.0 / elapsed else 0.0
        InAppLogger.d("UpdateChecker",
            "parallel done in ${"%.1f".format(elapsed)}s = ${"%.1f".format(speed)} MB/s")

        if (!okRef.get() || downloaded.get() != totalSize) {
            outFile.delete()
            return downloadSingle(client, url, outFile, onProgress)
        }
        onProgress(totalSize, totalSize)
        return true
    }

    private fun downloadSingle(
        client: OkHttpClient,
        url: String,
        outFile: File,
        onProgress: (Long, Long) -> Unit
    ): Boolean {
        val req = Request.Builder().url(url).header("User-Agent", "Atom-Android").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("empty body")
            val total = body.contentLength()
            var downloaded = 0L
            var last = 0L
            java.io.BufferedOutputStream(java.io.FileOutputStream(outFile), 256 * 1024).use { out ->
                val input = java.io.BufferedInputStream(body.byteStream(), 256 * 1024)
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    out.write(buf, 0, read)
                    downloaded += read
                    val now = System.currentTimeMillis()
                    if (now - last > 400) {
                        last = now
                        onProgress(downloaded, total)
                    }
                }
            }
            if (total > 0 && downloaded < total) {
                throw IllegalStateException("truncated: $downloaded/$total")
            }
            onProgress(downloaded, total)
        }
        return true
    }

    private fun showNotification(
        activity: Activity,
        release: Release,
        downloaded: Long,
        total: Long,
        indeterminate: Boolean
    ) {
        val pct = if (total > 0) ((downloaded * 100) / total).toInt() else 0
        val text = if (total > 0) "${formatBytes(downloaded)} / ${formatBytes(total)}"
                   else formatBytes(downloaded)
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
        } catch (e: SecurityException) {
            InAppLogger.d("UpdateChecker", "notif denied: ${e.message}")
        }
    }

    private fun hideNotification(activity: Activity) {
        try {
            NotificationManagerCompat.from(activity).cancel(NOTIF_ID)
        } catch (_: Exception) {}
    }

    fun canInstall(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= 26) {
            ctx.packageManager.canRequestPackageInstalls()
        } else true
    }

    private fun requestInstallPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 26) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}"))
            activity.startActivity(intent)
            Toast.makeText(activity,
                "Разрешите установку — скачивание начнётся автоматически при возврате",
                Toast.LENGTH_LONG).show()
        }
    }

    private fun verifyApkSignature(ctx: Context, apk: File): Boolean {
        return try {
            val pm = ctx.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) {
                android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                android.content.pm.PackageManager.GET_SIGNATURES
            }
            val pkgInfo = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
            if (pkgInfo.packageName != ctx.packageName) {
                InAppLogger.err("UpdateChecker", "APK pkg mismatch: ${pkgInfo.packageName}")
                return false
            }
            val curInfo = if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(ctx.packageName, flags)
            }
            fun sigHashes(pi: android.content.pm.PackageInfo): Set<String> {
                val md = java.security.MessageDigest.getInstance("SHA-256")
                val sigs: Array<android.content.pm.Signature>? = if (Build.VERSION.SDK_INT >= 28) {
                    pi.signingInfo?.apkContentsSigners
                } else {
                    @Suppress("DEPRECATION")
                    pi.signatures
                }
                return sigs?.map { s ->
                    md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
                }?.toSet() ?: emptySet()
            }
            val a = sigHashes(pkgInfo)
            val b = sigHashes(curInfo)
            val ok = a.isNotEmpty() && b.isNotEmpty() && a.any { it in b }
            if (!ok) InAppLogger.err("UpdateChecker", "APK signing certificate mismatch")
            ok
        } catch (e: Exception) {
            InAppLogger.err("UpdateChecker", "verifyApkSignature error: ${e.message}")
            false
        }
    }

    private fun installApk(ctx: Context, apk: File) {
        try {
            if (!verifyApkSignature(ctx, apk)) {
                Toast.makeText(ctx, "Ошибка проверки подписи APK", Toast.LENGTH_LONG).show()
                return
            }
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            InAppLogger.d("UpdateChecker", "installer started")
        } catch (e: Exception) {
            InAppLogger.err("UpdateChecker", "B96 install error: ${e.message}")
            Toast.makeText(ctx, "Не удалось открыть установщик: ${e.message}",
                Toast.LENGTH_LONG).show()
        }
    }

    internal fun installApkFromUri(ctx: Context, apkUri: android.net.Uri) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            InAppLogger.d("UpdateChecker", "installer started from uri: $apkUri")
        } catch (e: Exception) {
            InAppLogger.err("UpdateChecker", "B96 installApkFromUri error: ${e.message}")
            Toast.makeText(ctx, "Не удалось открыть установщик: ${e.message}",
                Toast.LENGTH_LONG).show()
        }
    }

    /** B78: скачанный APK в Downloads — переиспользовать вместо пере-скачивания. */
    data class DownloadedApk(val uri: android.net.Uri, val name: String, val dateAdded: Long)

    // B94: forceReinstall — Settings → «Проверить обновления» игнорирует
    // axiom#85 check (savedVc<=currentVc → skip). Force = переустановка.
    @Volatile private var forceReinstall: Boolean = false
    fun setForceReinstall(v: Boolean) { forceReinstall = v }

    internal fun findDownloadedApk(ctx: Context): DownloadedApk? {
        if (android.os.Build.VERSION.SDK_INT < 29) return null
        // B80 axiom#85: APK готов к установке только если versionCode > текущего.
        // Иначе после OTA "Готово, установить" бесконечно повторяется (уже установлено).
        val savedVc = ctx.getSharedPreferences("atom", Context.MODE_PRIVATE)
            .getInt("last_downloaded_apk_vc", 0)
        if (savedVc > 0 && savedVc <= BuildConfig.VERSION_CODE && !forceReinstall) {
            InAppLogger.d("UpdateChecker",
                "B80 findDownloadedApk: savedVc=" + savedVc +
                " <= currentVc=" + BuildConfig.VERSION_CODE + " → skip (уже установлено)")
            return null
        }
        return try {
            val cursor = ctx.contentResolver.query(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(
                    android.provider.MediaStore.Downloads._ID,
                    android.provider.MediaStore.Downloads.DISPLAY_NAME,
                    android.provider.MediaStore.Downloads.DATE_ADDED
                ),
                android.provider.MediaStore.Downloads.DISPLAY_NAME + " LIKE ? AND " +
                    android.provider.MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                arrayOf("Atom%.apk", "Download/Atom/Documents%"),
                android.provider.MediaStore.Downloads.DATE_ADDED + " DESC")
            cursor?.use { c ->
                if (c.moveToFirst()) {
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: "Atom.apk"
                    val date = c.getLong(2)
                    val uri = android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                    InAppLogger.d("UpdateChecker",
                        "findDownloadedApk: " + name + " date=" + date)
                    return DownloadedApk(uri, name, date)
                }
            }
            null
        } catch (e: Exception) {
            InAppLogger.d("UpdateChecker", "findDownloadedApk error: " + e.message)
            null
        }
    }

    /** B78: публичный installer для MainActivity диалога. */
    fun installApkFromUriPublic(ctx: Context, apkUri: android.net.Uri) {
        installApkFromUri(ctx, apkUri)
    }

    internal fun saveApkToDownloads(ctx: Context, apk: File, tag: String): android.net.Uri? {
        // B96: удалить старый Atom*.apk перед сохранением (не копить (1), (2), (3))
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                val deleted = ctx.contentResolver.delete(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    android.provider.MediaStore.Downloads.DISPLAY_NAME + " LIKE ? AND " +
                        android.provider.MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                    arrayOf("Atom%.apk", "Download/Atom/Documents%"))
                if (deleted > 0) {
                    InAppLogger.d("UpdateChecker",
                        "B96: delete old Atom*.apk=$deleted before save")
                }
            } catch (_: Exception) {}
        }
        return try {
            val result = com.garickbox.atom.MediaStoreSaver.save(
                ctx, apk, "Atom.apk", "application/vnd.android.package-archive"
            )
            // B80 axiom#85: сохраняем versionCode в prefs — findDownloadedApk проверит
            val vc = tag.removePrefix("build-").toIntOrNull() ?: 0
            if (vc > 0) {
                ctx.getSharedPreferences("atom", Context.MODE_PRIVATE)
                    .edit().putInt("last_downloaded_apk_vc", vc).apply()
                InAppLogger.d("UpdateChecker",
                    "B80 saveApkToDownloads: vc=" + vc + " saved")
            }
            InAppLogger.d("UpdateChecker",
                "apk saved to downloads: ${result.displayPath}, uri=${result.uri}")
            result.uri
        } catch (e: Exception) {
            InAppLogger.d("UpdateChecker", "saveApkToDownloads error: ${e.message}")
            null
        }
    }

    /** B71 axiom#58: auto-OTA из TestApi. Download + system installer.
     *  B112: если вызвано с main thread (broadcast/UI) — не блокируем, работаем в IO. */
    fun startAutoUpdate(ctx: Context): String {
        val app = ctx.applicationContext
        if (isDownloading) return "DOWNLOADING " + (currentRelease?.tag ?: "?")
        // B113: единый scope + mutex (без утечки на каждый broadcast)
        if (!autoUpdateMutex.compareAndSet(false, true)) {
            return "ALREADY_SCHEDULED"
        }
        autoUpdateScope.launch {
            try { startAutoUpdateBlocking(app) } catch (e: Exception) {
                InAppLogger.err("UpdateChecker", "B113 autoUpdate: ${e.message}")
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
            InAppLogger.err("UpdateChecker", "B71 check: " + (e.message ?: "?"))
            return "CHECK_ERROR " + (e.message ?: "?")
        } ?: return "ALREADY_LATEST build=" + currentVersionCode(app)
        if (Build.VERSION.SDK_INT >= 26 && !canInstall(app)) {
            return "MISSING_PERMISSION REQUEST_INSTALL_PACKAGES"
        }
        // B119: guard — manual downloadAndInstall может уже идти
        if (isDownloading) {
            InAppLogger.d("UpdateChecker", "B119: auto-update skipped — manual in progress")
            return "DOWNLOADING " + (currentRelease?.tag ?: "?")
        }
        isDownloading = true
        currentRelease = release
        currentDownloaded = 0L
        currentTotal = 0L
        Thread {
            try {
                val dir = File(app.cacheDir, "apk").apply { mkdirs() }
                val out = File(dir, "atom-" + release.tag + ".apk")
                if (out.exists()) out.delete()
                val client = OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build()
                val ok = downloadWithRanges(client, release.apkUrl, out) { d, t ->
                    currentDownloaded = d
                    currentTotal = t
                }
                if (!ok) throw IllegalStateException("download failed")
                InAppLogger.d("UpdateChecker", "B71 auto-OTA done: " + out.length() + "B")
                try { saveApkToDownloads(app, out, release.tag) } catch (_: Exception) {}
                installApk(app, out)
            } catch (e: Exception) {
                InAppLogger.err("UpdateChecker", "B71 auto-OTA: " + (e.message ?: "?"))
            } finally {
                isDownloading = false
                currentRelease = null
            }
        }.start()
        return "DOWNLOADING " + release.tag + " build=" + release.buildNumber
    }

    private fun currentVersionCode(ctx: Context): Int {
        return try {
            val pkg = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) {
                // B75#19: return Int для API совместимости, но compare через Long в checkForUpdate
                pkg.longVersionCode.toInt()
            } else pkg.versionCode
        } catch (_: Exception) { 0 }
    }

    private fun formatBytes(b: Long): String {
        if (b < 1024) return "$b Б"
        if (b < 1024 * 1024) return "%.1f КБ".format(b / 1024.0)
        if (b < 1024 * 1024 * 1024) return "%.1f МБ".format(b / 1024.0 / 1024.0)
        return "%.1f ГБ".format(b / 1024.0 / 1024.0 / 1024.0)
    }
}

