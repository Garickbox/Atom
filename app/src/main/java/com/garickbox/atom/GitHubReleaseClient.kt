package com.garickbox.atom

import android.content.Context
import com.mesh.core.InAppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Сетевой клиент GitHub Releases API (с TTL-кешем и общим парсером)
 * и загрузчик APK с поддержкой параллельных HTTP Range-потоков.
 */
object GitHubReleaseClient {

    private const val REPO = "Garickbox/Atom"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val CHECK_TTL_MS = 5 * 60 * 1000L

    private val checkMutex = AtomicBoolean(false)
    @Volatile private var lastCheckAt: Long = 0L
    @Volatile private var lastRelease: UpdateChecker.Release? = null

    suspend fun fetchLatestDetailed(
        context: Context,
        useCache: Boolean = true
    ): UpdateChecker.CheckResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (useCache && now - lastCheckAt < CHECK_TTL_MS) {
            val cached = lastRelease
            return@withContext if (cached != null) UpdateChecker.CheckResult.Available(cached)
            else UpdateChecker.CheckResult.UpToDate
        }
        if (!checkMutex.compareAndSet(false, true)) {
            InAppLogger.d("GitHubReleaseClient", "check in progress — skip")
            return@withContext UpdateChecker.CheckResult.Error("check in progress")
        }
        try {
            val client = OkHttpClient()
            val req = Request.Builder()
                .url(API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "Atom-Android")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    InAppLogger.d("GitHubReleaseClient", "http ${resp.code}")
                    return@withContext UpdateChecker.CheckResult.Error("HTTP ${resp.code}")
                }
                val body = resp.body?.string()
                    ?: return@withContext UpdateChecker.CheckResult.Error("empty body")
                val json = JSONObject(body)
                val tag = json.getString("tag_name")
                val buildNum = tag.removePrefix("build-").toIntOrNull()
                    ?: return@withContext UpdateChecker.CheckResult.Error("bad tag: $tag")
                val current = ApkSignatureVerifier.currentVersionCodeLong(context)
                if (buildNum.toLong() <= current) {
                    lastCheckAt = now
                    lastRelease = null
                    return@withContext UpdateChecker.CheckResult.UpToDate
                }
                val assets = json.getJSONArray("assets")
                if (assets.length() == 0) {
                    return@withContext UpdateChecker.CheckResult.Error("no assets")
                }
                val asset = assets.getJSONObject(0)
                val rel = UpdateChecker.Release(
                    buildNumber = buildNum,
                    tag = tag,
                    apkUrl = asset.getString("browser_download_url"),
                    apkName = asset.getString("name")
                )
                lastCheckAt = now
                lastRelease = rel
                UpdateChecker.CheckResult.Available(rel)
            }
        } catch (e: Exception) {
            InAppLogger.d("GitHubReleaseClient", "check error: ${e.message}")
            UpdateChecker.CheckResult.Error(e.message ?: "network error")
        } finally {
            checkMutex.set(false)
        }
    }

    fun downloadWithRanges(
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
                InAppLogger.d("GitHubReleaseClient", "HEAD: size=$totalSize ranges=$acceptsRanges")
            }
        } catch (e: Exception) {
            InAppLogger.d("GitHubReleaseClient", "HEAD error: ${e.message}")
            return downloadSingle(client, url, outFile, onProgress)
        }

        if (totalSize < 2_000_000L || !acceptsRanges) {
            return downloadSingle(client, url, outFile, onProgress)
        }

        val threads = 4
        val chunkSize = (totalSize + threads - 1) / threads
        val downloaded = AtomicLong(0L)
        val lastNotif = AtomicLong(0L)
        val okRef = AtomicBoolean(true)
        try {
            RandomAccessFile(outFile, "rw").use { it.setLength(totalSize) }
        } catch (_: Exception) {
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
                        RandomAccessFile(outFile, "rw").use { raf ->
                            raf.seek(threadStart)
                            val input = BufferedInputStream(body.byteStream(), 256 * 1024)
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
                    InAppLogger.d("GitHubReleaseClient", "thread $i error: ${e.message}")
                    okRef.set(false)
                }
            }.apply { isDaemon = true; start() }
        }
        jobs.forEach { it?.join() }

        val elapsed = (System.currentTimeMillis() - startTime) / 1000.0
        val speed = if (elapsed > 0) totalSize / 1024.0 / 1024.0 / elapsed else 0.0
        InAppLogger.d("GitHubReleaseClient", "parallel done in ${"%.1f".format(elapsed)}s = ${"%.1f".format(speed)} MB/s")
        if (!okRef.get() || downloaded.get() != totalSize) {
            outFile.delete()
            return downloadSingle(client, url, outFile, onProgress)
        }
        onProgress(totalSize, totalSize)
        return true
    }

    fun downloadSingle(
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
            BufferedOutputStream(FileOutputStream(outFile), 256 * 1024).use { out ->
                val input = BufferedInputStream(body.byteStream(), 256 * 1024)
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
}
