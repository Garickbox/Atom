package com.garickbox.atom

import android.content.Context
import android.net.Uri
import com.mesh.core.InAppLogger
import com.mesh.core.MeshNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Транспортный модуль отправки диапазонов файла через 1–4 параллельных TCP-сокета.
 */
object TcpChunkSender {

    data class SendResult(
        val totalSent: Long,
        val elapsedMs: Long,
        val avgMbps: Double,
        val skipped: Boolean
    )

    suspend fun sendMultiThread(
        ctx: Context,
        node: MeshNode,
        peerIp: String,
        uri: Uri,
        name: String,
        size: Long,
        transferId: String,
        peerName: String,
        contentHash: String,
        threadCount: Int,
        notifId: Int,
        speedTracker: SpeedTracker,
        currentProgressBytes: AtomicLong,
        isSkipRequested: () -> Boolean,
        clearSkipRequested: () -> Unit,
        fileIndex: Int = 0,
        fileCount: Int = 0,
        resumeOffset: Long = 0L
    ): SendResult = coroutineScope {
        speedTracker.reset()
        val progress = AtomicLong(0L)
        val failed = AtomicBoolean(false)
        val sockets = CopyOnWriteArrayList<Socket>()
        val lastNotif = AtomicLong(0L)
        val startTime = System.currentTimeMillis()
        val remaining = size - resumeOffset
        val chunkSize = (remaining + threadCount - 1) / threadCount

        val jobs = (0 until threadCount).map { i ->
            val start = resumeOffset + i * chunkSize
            val end = minOf(start + chunkSize, size)
            if (start >= end) return@map null
            async(Dispatchers.IO) {
                if (failed.get()) return@async
                var socket: Socket? = null
                try {
                    var lastConnectErr: Exception? = null
                    val tcpStart = System.currentTimeMillis()
                    for (retry in 1..5) {
                        try {
                            socket = node.openTcpTo(peerIp, 5000).apply {
                                sendBufferSize = 8 * 1024 * 1024
                                receiveBufferSize = 8 * 1024 * 1024
                                tcpNoDelay = true
                                keepAlive = true
                            }
                            val tcpMs = System.currentTimeMillis() - tcpStart
                            InAppLogger.d("TcpChunkSender", "tcp OK (thr=$i try=$retry ${tcpMs}ms)")
                            break
                        } catch (ce: Exception) {
                            lastConnectErr = ce
                            InAppLogger.d("TcpChunkSender", "tcp fail (thr=$i $retry/5): ${ce.javaClass.simpleName}")
                            if (retry < 5) delay(1000L)
                        }
                    }
                    val activeSocket = socket ?: throw (lastConnectErr ?: Exception("tcp connect failed"))
                    sockets.add(activeSocket)

                    val dos = DataOutputStream(activeSocket.getOutputStream())
                    val tidB = transferId.toByteArray(Charsets.UTF_8)
                    val hashB = contentHash.toByteArray(Charsets.UTF_8)
                    val nameB = name.toByteArray(Charsets.UTF_8)
                    dos.writeInt(tidB.size); dos.write(tidB)
                    dos.writeInt(hashB.size); dos.write(hashB)
                    dos.writeInt(nameB.size); dos.write(nameB)
                    dos.writeLong(size)
                    dos.writeLong(start)
                    dos.writeLong(end)
                    dos.writeInt(i)
                    dos.writeInt(threadCount)
                    dos.flush()

                    var pos = start
                    UriFileHelper.useSeekableStream(ctx, uri) { ins ->
                        ins.channel.position(start)
                        val buf = ByteArray(512 * 1024)
                        while (pos < end && currentCoroutineContext().isActive) {
                            if (failed.get() || isSkipRequested()) break
                            val toRead = minOf(buf.size.toLong(), end - pos).toInt()
                            val read = ins.read(buf, 0, toRead)
                            if (read < 0) break
                            dos.write(buf, 0, read)
                            pos += read
                            val total = progress.addAndGet(read.toLong())
                            val displayTotal = resumeOffset + total
                            currentProgressBytes.set(displayTotal)

                            val now = System.currentTimeMillis()
                            val prev = lastNotif.get()
                            if (now - prev > 500L && lastNotif.compareAndSet(prev, now)) {
                                dos.flush()
                                speedTracker.onProgress(total)
                                val bps = speedTracker.bytesPerSecond()
                                TransferNotification.updateIfChanged(
                                    ctx, notifId,
                                    TransferNotification.buildRunning(
                                        ctx, transferId, peerName,
                                        name, displayTotal, size, bps, fileIndex, fileCount
                                    )
                                )
                                val curF1 = AtomController.transferState.value
                                if (curF1 !is TransferState.Paused || curF1.transferId != transferId) {
                                    AtomController.transferState.value = TransferState.Running(
                                        transferId, peerName, name, displayTotal, size,
                                        bytesPerSecond = bps, isReceiver = false,
                                        fileIndex = fileIndex, fileCount = fileCount
                                    )
                                }
                            }
                        }
                        dos.flush()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    InAppLogger.d("TcpChunkSender", "thr $i err: ${e.javaClass.simpleName}: ${e.message}")
                    failed.set(true)
                    throw e
                } finally {
                    try { socket?.close() } catch (_: Exception) {}
                }
            }
        }.filterNotNull()

        try {
            jobs.forEach {
                try { it.await() } catch (_: Exception) {}
            }
        } finally {
            if (failed.get()) {
                sockets.forEach { try { it.close() } catch (_: Exception) {} }
            }
        }

        val elapsed = System.currentTimeMillis() - startTime
        val sentThisCall = progress.get()
        val totalSent = resumeOffset + sentThisCall
        val avgMbps = if (elapsed > 0) sentThisCall / 1024.0 / 1024.0 / (elapsed / 1000.0) else 0.0
        InAppLogger.d("TcpChunkSender", "done: $totalSent/$size in ${elapsed}ms (${"%.1f".format(avgMbps)} MB/s, thr=$threadCount)")

        if (isSkipRequested()) {
            clearSkipRequested()
            return@coroutineScope SendResult(totalSent = -2L, elapsedMs = elapsed, avgMbps = avgMbps, skipped = true)
        }
        if (failed.get() || sentThisCall < remaining) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("transfer cancelled by pause/user: $totalSent/$size")
            }
            throw Exception("Transfer failed: $totalSent/$size")
        }
        SendResult(totalSent = totalSent, elapsedMs = elapsed, avgMbps = avgMbps, skipped = false)
    }
}
