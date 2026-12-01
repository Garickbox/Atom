package com.garickbox.atom

import android.content.Context
import com.mesh.core.InAppLogger
import com.mesh.core.MeshNode
import com.mesh.core.MeshPacket
import com.mesh.core.PacketType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Координатор приёма файлов по TCP:
 * валидация FILE_OFFER, защита busy/resume, приём чанков, watchdog и delegating в ReceiverFinalizer.
 */
object FileReceiver {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeSessions = ConcurrentHashMap<String, ReceiveSession>()
    private val _isBusy = AtomicBoolean(false)
    val isBusy: Boolean get() = _isBusy.get()

    fun onOffer(offer: MeshNode.FileOffer, ctx: Context) {
        try { InAppLogger.recv("OFFER ${offer.name} ${offer.size}b peer=${offer.peerName}") } catch (_: Exception) {}
        InAppLogger.d("FileReceiver", "offer: ${offer.name} (${offer.size} b) busy=$isBusy sessions=${activeSessions.size}")

        if (offer.resumeOffset > 0) {
            val existing = activeSessions[offer.transferId]
            if (existing != null && offer.peerId.isNotBlank() &&
                existing.peerId.isNotBlank() && offer.peerId != existing.peerId
            ) {
                sendDecline(ctx, offer, "tid_conflict")
                return
            }
            if (existing != null && existing.peerId.isBlank() && offer.peerName != existing.peerName) {
                sendDecline(ctx, offer, "tid_conflict")
                return
            }
            if (existing != null) {
                val otherActive = activeSessions.values.count { s ->
                    s.tid != existing.tid && !s.failed.get() && !s.paused.get() && s.finished.get() < s.threadCount
                }
                if (otherActive > 0 || !_isBusy.compareAndSet(false, true)) {
                    sendDecline(ctx, offer, "busy")
                    return
                }
                val actualReceived = existing.received.get()
                val actualOffset = if (actualReceived > 0 && actualReceived <= offer.size) actualReceived else 0L
                existing.generation.incrementAndGet()
                existing.sockets.forEach { try { it.close() } catch (_: Exception) {} }
                existing.sockets.clear()
                existing.finished.set(0)
                existing.failed.set(false)
                existing.paused.set(false)
                existing.lastProgressAt = System.currentTimeMillis()
                sendAccept(ctx, offer, actualOffset)
                return
            }
        }

        val activeCount = activeSessions.values.count { s ->
            !s.failed.get() && !s.paused.get() && s.finished.get() < s.threadCount
        }
        if (_isBusy.get() && activeCount == 0) {
            _isBusy.set(false)
            activeSessions.values
                .filter { it.failed.get() || it.finished.get() >= it.threadCount }
                .forEach { activeSessions.remove(it.tid) }
        }

        if (!_isBusy.compareAndSet(false, true)) {
            sendDecline(ctx, offer, "busy")
            return
        }

        var accepted = false
        try {
            if (offer.size !in 0..100L * 1024 * 1024 * 1024) {
                sendDecline(ctx, offer, "bad_size")
                return
            }
            val required = offer.size + 5 * 1024 * 1024
            val free = ctx.getExternalFilesDir(null)?.usableSpace ?: 0L
            if (free < required) {
                sendDecline(ctx, offer, "no_space")
                return
            }
            val node = AtomController.meshNode ?: run {
                sendDecline(ctx, offer, "declined")
                return
            }

            node.onIncomingTcp = { socket -> handleIncomingSocket(socket, ctx, offer) }
            FileReceiverService.start(
                ctx, offer.name, offer.size, offer.peerName, offer.transferId,
                offer.fileIndex, offer.fileCount
            )
            accepted = true
            sendAccept(ctx, offer, 0L)

            val wdTid = offer.transferId
            scope.launch {
                delay(30_000L)
                val sess = activeSessions[wdTid]
                if (sess == null || sess.sockets.isEmpty()) {
                    InAppLogger.err("FileReceiver", "B201: TCP timeout 30s tid=${wdTid.take(8)} - release busy")
                    activeSessions.remove(wdTid)
                    _isBusy.set(false)
                    val cur = AtomController.transferState.value
                    if (cur is TransferState.Running && cur.transferId == wdTid) {
                        AtomController.transferState.value = TransferState.Failed(
                            wdTid, offer.peerName, offer.name,
                            "TCP timeout 30s - peer не подключился", offer.fromIp, offer.hash
                        )
                    }
                    FileReceiverService.stop(ctx)
                }
            }
        } finally {
            if (!accepted) _isBusy.set(false)
        }
    }

    private fun sendAccept(ctx: Context, offer: MeshNode.FileOffer, offset: Long) {
        try {
            val node = AtomController.meshNode ?: return
            val json = JSONObject().apply {
                put("tid", offer.transferId)
                put("offset", offset)
            }
            node.sendPacket(offer.fromIp, MeshPacket(PacketType.FILE_ACCEPT, json))
            InAppLogger.d("FileReceiver", "FILE_ACCEPT sent (offset=$offset)")
        } catch (e: Exception) {
            InAppLogger.d("FileReceiver", "sendAccept error: ${e.message}")
        }
    }

    private fun sendDecline(ctx: Context, offer: MeshNode.FileOffer, reason: String) {
        try {
            val node = AtomController.meshNode ?: return
            val json = JSONObject().apply {
                put("tid", offer.transferId)
                put("reason", reason)
            }
            node.sendPacket(offer.fromIp, MeshPacket(PacketType.FILE_DECLINE, json))
            InAppLogger.d("FileReceiver", "FILE_DECLINE: $reason")
        } catch (e: Exception) {
            InAppLogger.d("FileReceiver", "sendDecline error: ${e.message}")
        }
    }

    private fun handleIncomingSocket(
        socket: Socket,
        ctx: Context,
        offer: MeshNode.FileOffer
    ) {
        var registered = false
        var staleTcp = false
        var tidForLog = "?"
        try {
            socket.receiveBufferSize = 8 * 1024 * 1024
            socket.sendBufferSize = 8 * 1024 * 1024
            socket.tcpNoDelay = true

            val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 512 * 1024))
            val tidLen = dis.readInt()
            if (tidLen !in 1..256) throw IllegalArgumentException("bad tid len=$tidLen")
            val tid = String(readN(dis, tidLen), Charsets.UTF_8)
            if (!tid.matches(Regex("^[A-Za-z0-9._-]{1,128}$")) || tid.contains("..")) {
                throw IllegalArgumentException("bad tid format")
            }
            tidForLog = tid
            if (tid != offer.transferId) {
                staleTcp = true
                throw IllegalArgumentException("stale TCP (tid mismatch)")
            }

            val hashLen = dis.readInt()
            if (hashLen !in 1..128) throw IllegalArgumentException("bad hash len=$hashLen")
            val senderHash = String(readN(dis, hashLen), Charsets.UTF_8)

            val nameLen = dis.readInt()
            if (nameLen !in 1..512) throw IllegalArgumentException("bad name len=$nameLen")
            val name = String(readN(dis, nameLen), Charsets.UTF_8)

            val totalSize = dis.readLong()
            val offset = dis.readLong()
            val end = dis.readLong()
            val threadIdx = dis.readInt()
            val threadCount = dis.readInt()

            if (totalSize !in 0L..100L * 1024 * 1024 * 1024) {
                throw IllegalArgumentException("reject totalSize=$totalSize")
            }
            if (offer.size >= 0L && totalSize != offer.size) {
                throw IllegalArgumentException("size mismatch header=$totalSize offer=${offer.size}")
            }
            if (offset < 0L || end < offset || end > totalSize) {
                throw IllegalArgumentException("bad range $offset..$end / $totalSize")
            }
            if (threadCount !in 1..8) {
                throw IllegalArgumentException("reject threadCount=$threadCount")
            }
            if (threadIdx !in 0 until threadCount) {
                throw IllegalArgumentException("bad threadIdx=$threadIdx/$threadCount")
            }

            val session = activeSessions.computeIfAbsent(tid) {
                var directTarget: File? = null
                var writeRaf: RandomAccessFile? = null
                var writeFile: File? = null
                if (android.os.Build.VERSION.SDK_INT < 29) {
                    val dirPart = offer.relativePath?.substringBeforeLast('/', "")?.ifBlank { null }
                    val t = MediaStoreSaver.resolveTargetFile(ctx, name, dirPart)
                    if (t != null) {
                        try {
                            val r = RandomAccessFile(t, "rw")
                            r.setLength(totalSize)
                            directTarget = t
                            writeRaf = r
                            writeFile = t
                        } catch (_: Exception) {
                            writeRaf = null; writeFile = null; directTarget = null
                        }
                    }
                }
                if (writeFile == null || writeRaf == null) {
                    val partDir = File(ctx.getExternalFilesDir(null), "received").apply { mkdirs() }
                    val pf = File(partDir, "$tid.part")
                    val r = RandomAccessFile(pf, "rw")
                    r.setLength(totalSize)
                    writeRaf = r; writeFile = pf; directTarget = null
                }
                ReceiveSession(
                    tid = tid, hash = senderHash, name = name,
                    totalSize = totalSize, threadCount = threadCount,
                    peerName = offer.peerName, relativePath = offer.relativePath,
                    peerId = offer.peerId, targetFile = directTarget,
                    partFile = writeFile!!, raf = writeRaf!!, channel = writeRaf!!.channel
                )
            }

            registered = true
            session.sockets.add(socket)
            startWatchdogOnce(session, ctx)
            val myGen = session.generation.get()

            scope.launch {
                var pos = offset
                try {
                    val buf = ByteArray(512 * 1024)
                    while (pos < end) {
                        if (session.failed.get() || session.paused.get()) break
                        val toRead = minOf(buf.size.toLong(), end - pos).toInt()
                        val read = dis.read(buf, 0, toRead)
                        if (read < 0) {
                            if (pos < end && !session.paused.get()) {
                                InAppLogger.err("FileReceiver", "thread $threadIdx EOF early: pos=$pos expected=$end")
                                if (myGen == session.generation.get()) session.failed.set(true)
                            }
                            break
                        }
                        val bb = ByteBuffer.wrap(buf, 0, read)
                        var written = 0
                        while (written < read) {
                            val w = session.channel.write(bb, pos + written)
                            if (w <= 0) {
                                throw IOException("FileChannel.write=$w (would lose ${read - written}B)")
                            }
                            written += w
                        }
                        pos += written
                        val total = session.received.addAndGet(written.toLong())
                        if (total > session.totalSize) {
                            session.failed.set(true)
                            break
                        }
                        session.lastProgressAt = System.currentTimeMillis()
                        FileReceiverService.updateProgress(ctx, name, total, totalSize)
                    }
                } catch (e: Exception) {
                    InAppLogger.d("FileReceiver", "thread $threadIdx err: ${e.javaClass.simpleName}: ${e.message}")
                    if (myGen == session.generation.get()) session.failed.set(true)
                } finally {
                    session.sockets.remove(socket)
                    if (myGen != session.generation.get()) {
                        InAppLogger.d("FileReceiver", "thread $threadIdx old gen=$myGen — skip counters")
                    } else if (session.paused.get() && !session.failed.get()) {
                        _isBusy.set(false)
                    } else {
                        val done = session.finished.incrementAndGet()
                        if (done >= session.threadCount) {
                            FileReceiverService.finalizeStart()
                            scope.launch {
                                try {
                                    ReceiverFinalizer.finalizeSession(session, ctx, activeSessions)
                                } finally {
                                    _isBusy.set(false)
                                    FileReceiverService.finalizeEnd(ctx)
                                }
                            }
                        }
                    }
                    try { socket.close() } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            val phase = if (tidForLog == "?") "before header" else "after header tid=${tidForLog.take(8)}"
            InAppLogger.d("FileReceiver", "handleIncomingSocket ($phase): ${e.javaClass.simpleName}: ${e.message}")
            try { socket.close() } catch (_: Exception) {}
            if (!registered) {
                val hasActiveOther = activeSessions.values.any { s ->
                    !s.failed.get() && !s.paused.get() && s.finished.get() < s.threadCount
                }
                if (!staleTcp && !hasActiveOther && activeSessions[offer.transferId] == null) {
                    _isBusy.set(false)
                }
            } else {
                val cur = activeSessions[tidForLog]
                if (cur != null && cur.generation.get() == 1) {
                    if (cur.sockets.size > 1) {
                        cur.failed.set(true)
                    } else {
                        activeSessions.remove(tidForLog)
                        cur.failed.set(true)
                        cur.closeQuietly()
                        cur.deleteBackingFiles()
                        _isBusy.set(false)
                    }
                }
            }
        }
    }

    private fun readN(dis: DataInputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        dis.readFully(b)
        return b
    }

    private fun startWatchdogOnce(session: ReceiveSession, ctx: Context) {
        if (!session.watchdogStarted.compareAndSet(false, true)) return
        scope.launch {
            while (true) {
                delay(30_000L)
                if (session.finished.get() >= session.threadCount) return@launch
                if (activeSessions[session.tid] == null) return@launch
                val idleSec = (System.currentTimeMillis() - session.lastProgressAt) / 1000L
                if (session.paused.get()) {
                    session.lastProgressAt = System.currentTimeMillis()
                    continue
                }
                if (idleSec > 60L) {
                    InAppLogger.d("FileReceiver", "watchdog: ${session.tid.take(8)} idle=${idleSec}s -> abort")
                    session.failed.set(true)
                    session.closeQuietly()
                    session.deleteBackingFiles()
                    activeSessions.remove(session.tid)
                    _isBusy.set(false)
                    AtomController.transferState.value = TransferState.Idle
                    FileReceiverService.stop(ctx)
                    return@launch
                }
            }
        }
    }

    fun cancelActiveReceive(ctx: Context) {
        InAppLogger.d("FileReceiver", "cancelActiveReceive")
        activeSessions.values.forEach { s ->
            s.failed.set(true)
            s.closeQuietly()
            s.deleteBackingFiles()
        }
        activeSessions.clear()
        _isBusy.set(false)
        AtomController.transferState.value = TransferState.Idle
        FileReceiverService.stop(ctx)
    }

    fun onPause(ctx: Context, transferId: String) {
        val session = activeSessions[transferId] ?: return
        session.paused.set(true)
        session.lastProgressAt = System.currentTimeMillis()
        val cur = AtomController.transferState.value
        if (cur is TransferState.Running && cur.transferId == transferId) {
            AtomController.transferState.value = TransferState.Paused(
                cur.transferId, cur.peerName, cur.fileName,
                cur.bytesSent, cur.bytesTotal, cur.fileIndex, cur.fileCount
            )
        }
    }

    fun onCancel(ctx: Context, transferId: String) {
        try { InAppLogger.recv("CANCEL tid=${transferId.take(8)}") } catch (_: Exception) {}
        val session = activeSessions.remove(transferId)
        if (session != null) {
            session.failed.set(true)
            session.closeQuietly()
            session.deleteBackingFiles()
            Thread {
                Thread.sleep(300L)
                _isBusy.set(false)
            }.apply { isDaemon = true }.start()
        } else {
            _isBusy.set(false)
        }
        AtomController.transferState.value = TransferState.Idle
        FileReceiverService.stop(ctx)
    }
}
