package com.garickbox.atom

import android.content.Context
import com.mesh.core.InAppLogger
import com.mesh.core.MeshNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object FileReceiver {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeSessions = ConcurrentHashMap<String, ReceiveSession>()
    private val _isBusy = AtomicBoolean(false)

    val isBusy: Boolean get() = _isBusy.get()

    data class ReceiveSession(
        val tid: String,
        val hash: String,
        val name: String,
        val totalSize: Long,
        val threadCount: Int,
        val peerName: String,
        val partFile: File,
        val targetFile: File? = null,   // B101j: API 28 — прямое место (null = staging)
        val raf: RandomAccessFile,
        val channel: FileChannel,
        val received: AtomicLong = AtomicLong(0),
        val finished: AtomicInteger = AtomicInteger(0),
        val failed: AtomicBoolean = AtomicBoolean(false),
        val paused: AtomicBoolean = AtomicBoolean(false),
        val sockets: CopyOnWriteArrayList<Socket> = CopyOnWriteArrayList(),
        @Volatile var lastProgressAt: Long = System.currentTimeMillis(),
        val watchdogStarted: AtomicBoolean = AtomicBoolean(false),
        val relativePath: String? = null,  // B15
        val generation: AtomicInteger = AtomicInteger(1),  // B112: resume race guard
        val peerId: String = ""  // B113: hijack по peerId (peerName не уникален)
    )

    fun onOffer(offer: MeshNode.FileOffer, ctx: Context) {
        try { com.mesh.core.InAppLogger.recv("OFFER " + offer.name + " " + offer.size + "b peer=" + offer.peerName) } catch (_: Exception) {}
        InAppLogger.d("FileReceiver",
            "offer: ${offer.name} (${offer.size} b) from ${offer.peerName}, busy=$isBusy, sessions=${activeSessions.size}")

        // B6b: resume-путь — если есть активная сессия для этого tid и offer.resumeOffset > 0,
        // отвечаем ACCEPT с фактическим offset из .part (без проверки busy).
        if (offer.resumeOffset > 0) {
            val existing = activeSessions[offer.transferId]
            // B76#9 + B113: hijack по peerId (уникален), fallback на peerName для legacy
            if (existing != null && (
                (existing.peerId.isNotBlank() && offer.peerId.isNotBlank() && existing.peerId != offer.peerId) ||
                (existing.peerId.isBlank() || offer.peerId.isBlank()) && existing.peerName != offer.peerName
            )) {
                InAppLogger.d("FileReceiver",
                    "B113: reject tid hijack: existing peerId=${existing.peerId.take(8)} offer peerId=${offer.peerId.take(8)}")
                sendDecline(ctx, offer, "tid_conflict")
                return
            }
            if (existing != null) {
                // B116: resume восстанавливает _isBusy, но только если не занят ДРУГОЙ сессией
                val otherActive = activeSessions.values.count { s ->
                    s.tid != existing.tid && !s.failed.get() && !s.paused.get() &&
                        s.finished.get() < s.threadCount
                }
                if (otherActive > 0) {
                    InAppLogger.d("FileReceiver",
                        "B116: resume declined — other active session exists ($otherActive)")
                    sendDecline(ctx, offer, "busy")
                    return
                }
                // B117: CAS — не отнимаем busy у параллельного fresh offer
                if (!_isBusy.compareAndSet(false, true)) {
                    InAppLogger.d("FileReceiver",
                        "B117: resume busy CAS failed — parallel offer won")
                    sendDecline(ctx, offer, "busy")
                    return
                }
                // B10a: partFile.length() = totalSize всегда (raf.setLength() создаёт файл сразу).
                // Используем received.get() — реальное число полученных байт.
                val actualReceived = existing.received.get()
                val actualOffset = if (actualReceived > 0 && actualReceived <= offer.size) actualReceived else 0L
                InAppLogger.d("FileReceiver",
                    "resume: tid=${offer.transferId.take(8)} offer=${offer.resumeOffset} received=$actualReceived → ACK $actualOffset")
                // B112: increment generation BEFORE reset counters — старые threads увидят mismatch в finally
                existing.generation.incrementAndGet()
                existing.sockets.forEach { try { it.close() } catch (_: Exception) {} }
                existing.sockets.clear()
                existing.finished.set(0)
                existing.failed.set(false)
                existing.paused.set(false)
                existing.lastProgressAt = System.currentTimeMillis()
                InAppLogger.d("FileReceiver",
                    "B112: resume tid=${offer.transferId.take(8)} gen=${existing.generation.get()}")
                sendAccept(ctx, offer, actualOffset)
                return
            } else {
                InAppLogger.d("FileReceiver",
                    "resume: tid=${offer.transferId.take(8)} offer=${offer.resumeOffset} but no session — fresh")
            }
        }

        // B18: логируем состояние — в логе будет видно почему decline
        val activeCount = activeSessions.values.count { s ->
            !s.failed.get() && !s.paused.get() && s.finished.get() < s.threadCount
        }
        InAppLogger.d("FileReceiver",
            "B18: onOffer state: busy=$isBusy sessions=${activeSessions.size} active=$activeCount")

        // B18: smart self-heal. Если все сессии в final state (done/failed/paused) —
        // busy больше не нужен. Проверяем «нет активных», а не «map пуст».
        // Это снимает lock даже если finalize async ещё не удалил сессию из map
        // (было 7-12-секундные busy от старого кода на receiver).
        if (_isBusy.get()) {
            if (activeCount == 0) {
                InAppLogger.d("FileReceiver",
                    "B18: smart self-heal — no active sessions, releasing busy (sessions=${activeSessions.size})")
                _isBusy.set(false)
                // Удаляем done + failed. Paused НЕ трогаем — нужны для resume-пути.
                val dead = activeSessions.values.filter { s ->
                    s.failed.get() || s.finished.get() >= s.threadCount
                }
                dead.forEach { s ->
                    activeSessions.remove(s.tid)
                    InAppLogger.d("FileReceiver",
                        "B18: cleanup dead session tid=${s.tid.take(8)}")
                }
            }
        }
        // АТОМАРНЫЙ захват busy — CAS. Если не получилось — decline
        if (!_isBusy.compareAndSet(false, true)) {
            InAppLogger.d("FileReceiver", "decline busy — CAS failed")
            sendDecline(ctx, offer, "busy")
            return
        }

        var accepted = false
        try {
            // B100a axiom#46: reject absurd size (Long overflow bypasses free-check)
            if (offer.size !in 0..100L * 1024 * 1024 * 1024) {
                InAppLogger.err("FileReceiver",
                    "B100-sec: reject absurd size ${offer.size}")
                sendDecline(ctx, offer, "bad_size")
                return
            }
            val required = offer.size + 5 * 1024 * 1024
            val free = ctx.getExternalFilesDir(null)?.usableSpace ?: 0L
            if (free < required) {
                sendDecline(ctx, offer, "no_space")
                return
            }

            val node = AtomController.meshNode
            if (node == null) {
                InAppLogger.d("FileReceiver", "node null — decline")
                sendDecline(ctx, offer, "declined")
                return
            }

            // B237 axiom#467: onIncomingTcp ДО sendAccept — иначе sender сразу connect,
            // TCP идёт в пустоту → retry × 2-4 (attempt 4 в логе file 6/8)
            node.onIncomingTcp = { socket -> handleIncomingSocket(socket, ctx, node, offer) }
            FileReceiverService.start(ctx, offer.name, offer.size, offer.peerName, offer.transferId,
                offer.fileIndex, offer.fileCount)  // B239 axiom#468
            accepted = true

            // B113: transferActive ++ только через FileReceiverService.onCreate (устраняет +1 leak)
            sendAccept(ctx, offer, 0L)
            InAppLogger.d("FileReceiver",
                "CAS OK — accepted, waiting TCP (tid=${offer.transferId.take(8)})")
            val wdTid = offer.transferId
            scope.launch {
                delay(30_000)
                val sess = activeSessions[wdTid]
                if (sess == null || sess.sockets.isEmpty()) {
                    InAppLogger.err("FileReceiver",
                        "B201: TCP timeout 30s tid=${wdTid.take(8)} - release busy")
                    activeSessions.remove(wdTid)
                    _isBusy.set(false)
                    val cur = AtomController.transferState.value
                    if (cur is TransferState.Running && cur.transferId == wdTid) {
                        AtomController.transferState.value = TransferState.Failed(
                            wdTid, offer.peerName, offer.name,
                            "TCP timeout 30s - peer не подключился", offer.fromIp, offer.hash)
                    }
                    FileReceiverService.stop(ctx)
                }
            }
        } finally {
            if (!accepted) {
                InAppLogger.d("FileReceiver", "releasing busy — не приняли")
                _isBusy.set(false)
                // B113: setTransferActive(false) НЕ вызываем — counter не инкрементировали
            }
        }
    }

    private fun sendAccept(ctx: Context, offer: MeshNode.FileOffer, offset: Long) {
        try {
            val node = AtomController.meshNode ?: return
            val json = org.json.JSONObject().apply {
                put("tid", offer.transferId)
                put("offset", offset)
            }
            node.sendPacket(offer.fromIp,
                com.mesh.core.MeshPacket(com.mesh.core.PacketType.FILE_ACCEPT, json))
            InAppLogger.d("FileReceiver", "FILE_ACCEPT sent (offset=$offset)")
        } catch (e: Exception) {
            InAppLogger.d("FileReceiver", "sendAccept error: ${e.message}")
        }
    }

    private fun sendDecline(ctx: Context, offer: MeshNode.FileOffer, reason: String) {
        try {
            val node = AtomController.meshNode ?: return
            val json = org.json.JSONObject().apply {
                put("tid", offer.transferId)
                put("reason", reason)
            }
            node.sendPacket(offer.fromIp,
                com.mesh.core.MeshPacket(com.mesh.core.PacketType.FILE_DECLINE, json))
            InAppLogger.d("FileReceiver", "FILE_DECLINE: $reason")
        } catch (e: Exception) {
            InAppLogger.d("FileReceiver", "sendDecline error: ${e.message}")
        }
    }

    private fun handleIncomingSocket(
        socket: Socket,
        ctx: Context,
        node: MeshNode,
        offer: MeshNode.FileOffer
    ) {
        var registered = false
        var staleTcp = false  // B117: stale TCP сброс busy запрещён
        var tidForLog: String = "?"
        try {
            socket.receiveBufferSize = 8 * 1024 * 1024
            socket.sendBufferSize = 8 * 1024 * 1024
            socket.tcpNoDelay = true  // B225 axiom#382: receiver-side symmetry (axiom#98)
            val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 512 * 1024))

            // Header — B112 axiom#46: validate len BEFORE readN (OOM protection)
            val tidLen = dis.readInt()
            if (tidLen !in 1..256) {
                InAppLogger.err("FileReceiver", "B112-sec: bad tid len=$tidLen")
                throw IllegalArgumentException("B112-sec: bad tid len")
            }
            val tid = String(readN(dis, tidLen), Charsets.UTF_8)
            if (!tid.matches(Regex("^[A-Za-z0-9._-]{1,128}$")) || tid.contains("..")) {
                throw IllegalArgumentException("bad tid format")
            }
            tidForLog = tid
            // B116: stale TCP — если header.tid != offer.transferId, это retry от старой сессии
            if (tid != offer.transferId) {
                InAppLogger.err("FileReceiver",
                    "B116: stale TCP tid=${tid.take(8)} != offer ${offer.transferId.take(8)}")
                staleTcp = true  // B117: flag — не сбрасывать busy чужого transfer в catch
                throw IllegalArgumentException("B116: stale TCP (tid mismatch)")
            }

            val hashLen = dis.readInt()
            if (hashLen !in 1..128) {
                InAppLogger.err("FileReceiver", "B112-sec: bad hash len=$hashLen")
                throw IllegalArgumentException("B112-sec: bad hash len")
            }
            val senderHash = String(readN(dis, hashLen), Charsets.UTF_8)

            val nameLen = dis.readInt()
            if (nameLen !in 1..512) {
                InAppLogger.err("FileReceiver", "B112-sec: bad name len=$nameLen")
                throw IllegalArgumentException("B112-sec: bad name len")
            }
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
            // B75#17: cap от malicious peer (threadCount=MAX_INT → вечный session)
            if (threadCount !in 1..8) {
                InAppLogger.d("FileReceiver", "B75: reject threadCount=" + threadCount)
                throw IllegalArgumentException("B75: reject threadCount=$threadCount")
            }
            if (threadIdx !in 0 until threadCount) {
                throw IllegalArgumentException("bad threadIdx=$threadIdx/$threadCount")
            }

            InAppLogger.d("FileReceiver",
                "TCP header: tid=${tid.take(8)} thr=$threadIdx/$threadCount range=$offset..$end size=$totalSize")

            val session = activeSessions.computeIfAbsent(tid) {
                // B101j-v1: API 28 — пишем сразу в target. API 29+ — staging.
                var writeFile: File? = null
                var writeRaf: RandomAccessFile? = null
                var directTarget: File? = null
                if (android.os.Build.VERSION.SDK_INT < 29) {
                    val t = MediaStoreSaver.resolveTargetFile(ctx, name, offer.relativePath)
                    if (t != null) {
                        try {
                            val r = RandomAccessFile(t, "rw")
                            r.setLength(totalSize)
                            writeRaf = r; writeFile = t; directTarget = t
                            InAppLogger.d("FileReceiver",
                                "B101j: direct write → ${t.absolutePath}")
                        } catch (e: Exception) {
                            InAppLogger.d("FileReceiver",
                                "B101j: direct open failed: ${e.message} → staging")
                            try { writeRaf?.close() } catch (_: Exception) {}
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
                    InAppLogger.d("FileReceiver", "session staging: ${pf.absolutePath}")
                }
                val wf = writeFile!!
                val wr = writeRaf!!
                InAppLogger.d("FileReceiver",
                    "B101j11: tid=${tid.take(8)} name=$name target=${directTarget?.absolutePath ?: "(staging)"}")
                ReceiveSession(
                    tid = tid, hash = senderHash, name = name,
                    totalSize = totalSize, threadCount = threadCount,
                    peerName = offer.peerName, relativePath = offer.relativePath,
                    peerId = offer.peerId,  // B113
                    targetFile = directTarget,
                    partFile = wf, raf = wr, channel = wr.channel
                )
            }
            // B237 axiom#470: registered=true ДО sockets.add — иначе exception между
            // getOrPut и add оставит _isBusy=true без cleanup в catch
            registered = true
            session.sockets.add(socket)
            // B101g: over-count fix — не праймить received здесь (multi-thread race)
            // (было: session.received.set(offset) при offset>0 && received==0)

            startWatchdogOnce(session, ctx)

            val myGen = session.generation.get()  // B112: snapshot для finally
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
                            // B116: write=0 — не break (тихая потеря), throw для явной ошибки
                            if (w <= 0) {
                                InAppLogger.err("FileReceiver",
                                    "B116: FileChannel.write=$w at pos=${pos + written}, read=$read")
                                throw java.io.IOException("FileChannel.write=$w (would lose ${read - written}B)")
                            }
                            written += w
                        }
                        pos += written
                        val total = session.received.addAndGet(written.toLong())
                        // B101g: защита от over-count (axiom#98 — race detection)
                        if (total > session.totalSize) {
                            InAppLogger.err("FileReceiver",
                                "B101g: over-count total=$total size=${session.totalSize} tid=${session.tid.take(8)}")
                            session.failed.set(true)
                            break
                        }
                        session.lastProgressAt = System.currentTimeMillis()
                        FileReceiverService.updateProgress(ctx, name, total, totalSize)
                        val pct = (total * 100 / totalSize).toInt()
                        if (pct % 10 == 0 && pct > 0) {
                            InAppLogger.d("FileReceiver",
                                "progress ${session.tid.take(8)}: ${pct}% (${total / 1024 / 1024} MB)")
                        }
                    }
                    InAppLogger.d("FileReceiver",
                        "thread $threadIdx done: ${pos - offset} bytes")
                } catch (e: Exception) {
                    InAppLogger.d("FileReceiver",
                        "thread $threadIdx error: ${e.javaClass.simpleName}: ${e.message}")
                    // B113: gen-guard — старая нить после resume не валит новую сессию
                    if (myGen == session.generation.get()) session.failed.set(true)
                } finally {
                    session.sockets.remove(socket)
                    // B112: gen check — старый thread после resume не трогает counters новой сессии
                    if (myGen != session.generation.get()) {
                        InAppLogger.d("FileReceiver",
                            "B112: thread $threadIdx old gen=$myGen cur=${session.generation.get()} — skip counters")
                    } else if (session.paused.get() && !session.failed.get()) {
                        InAppLogger.d("FileReceiver",
                            "thread $threadIdx paused — keeping .part (tid=${session.tid.take(8)})")
                        _isBusy.set(false)
                    } else {
                        val done = session.finished.incrementAndGet()
                        InAppLogger.d("FileReceiver",
                            "thread $threadIdx finished, $done/${session.threadCount} (tid=${session.tid.take(8)})")
                        if (done >= session.threadCount) {
                            InAppLogger.d("FileReceiver", "all threads done, starting finalize (busy until done)")
                            // B235 axiom#451: busy=false ПОСЛЕ finalize (SHA+MediaStore+activeSessions.remove)
                            FileReceiverService.finalizeStart()
                            scope.launch {
                                try {
                                    finalizeSession(session, ctx)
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
            val errClass = e.javaClass.simpleName
            val phase = if (tidForLog == "?") "before header" else "after header tid=${tidForLog.take(8)}"
            InAppLogger.d("FileReceiver",
                "handleIncomingSocket error ($phase): $errClass: ${e.message}")
            try { socket.close() } catch (_: Exception) {}
            if (!registered) {
                val hasActiveOther = activeSessions.values.any { s ->
                    !s.failed.get() && !s.paused.get() && s.finished.get() < s.threadCount
                }
                if (!staleTcp && !hasActiveOther && activeSessions[offer.transferId] == null) {
                    _isBusy.set(false)
                } else {
                    InAppLogger.d("FileReceiver",
                        "B117: keep busy (stale=$staleTcp other=$hasActiveOther)")
                }
            } else {
                val cur = activeSessions[tidForLog]
                // B114: _isBusy сбрасываем ТОЛЬКО если сессия ещё своя (gen==1),
                // иначе снимем lock новой сессии после resume
                if (cur != null && cur.generation.get() == 1) {
                    if (cur.sockets.size > 1) {
                        // B124: другие потоки моей сессии ещё пишут — не убиваем канал/файл.
                        // Cleanup через их finally (done==threadCount → finalizeSession(failed=true)).
                        InAppLogger.d("FileReceiver",
                            "B124: keep session, sockets=${cur.sockets.size} tid=${cur.tid.take(8)}")
                        cur.failed.set(true)
                    } else {
                        activeSessions.remove(tidForLog)
                        cur.failed.set(true)
                        try { cur.channel.close() } catch (_: Exception) {}
                        try { cur.raf.close() } catch (_: Exception) {}
                        cur.partFile.delete()
                        _isBusy.set(false)
                    }
                }
                // если gen != 1 — busy управляется новой сессией, не трогаем
            }
        }
    }

    private fun readN(dis: DataInputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        dis.readFully(b)
        return b
    }

    private fun checkAtomUpdate(ctx: Context, apkFile: File, fileName: String): Int? {
        if (!fileName.endsWith(".apk", ignoreCase = true)) return null
        return try {
            @Suppress("DEPRECATION")
            val info = ctx.packageManager.getPackageArchiveInfo(
                apkFile.absolutePath, 0
            ) ?: return null
            if (info.packageName != "com.garickbox.atom") return null
            val newVc = if (android.os.Build.VERSION.SDK_INT >= 28)
                info.longVersionCode.toInt()
            else @Suppress("DEPRECATION") info.versionCode
            if (newVc > com.garickbox.atom.BuildConfig.VERSION_CODE) {
                InAppLogger.d("FileReceiver",
                    "update apk detected: newVc=$newVc currentVc=${com.garickbox.atom.BuildConfig.VERSION_CODE}")
                newVc
            } else null
        } catch (e: Exception) {
            InAppLogger.d("FileReceiver", "checkAtomUpdate error: ${e.message}")
            null
        }
    }

    private fun startWatchdogOnce(session: ReceiveSession, ctx: Context) {
        // Один watchdog на сессию — не на поток
        if (!session.watchdogStarted.compareAndSet(false, true)) return
        scope.launch {
            while (true) {
                delay(30_000)
                // B234 axiom#445: сессия завершена → выходим БЕЗ ERR (axiom#119)
                if (session.finished.get() >= session.threadCount) return@launch
                if (activeSessions[session.tid] == null) return@launch
                val idleSec = (System.currentTimeMillis() - session.lastProgressAt) / 1000
                InAppLogger.d("FileReceiver",
                    "watchdog tick: ${session.tid.take(8)} idle=${idleSec}s")
                // B75#10: paused сессии не абортим watchdog'ом (иначе pause>5мин → .part удалён)
                if (session.paused.get()) {
                    session.lastProgressAt = System.currentTimeMillis()
                    continue
                }
                if (idleSec > 60) {
                    InAppLogger.d("FileReceiver",
                        "watchdog: ${session.tid.take(8)} нет прогресса ${idleSec} сек — abort")
                    session.failed.set(true)
                    session.sockets.forEach { try { it.close() } catch (_: Exception) {} }
                    try { session.channel.close() } catch (_: Exception) {}
                    try { session.raf.close() } catch (_: Exception) {}
                    session.partFile.delete()
                    activeSessions.remove(session.tid)
                    _isBusy.set(false)
                    AtomController.transferState.value = TransferState.Idle
                    FileReceiverService.stop(ctx)
                    return@launch
                }
            }
        }
    }

    private fun finalizeSession(session: ReceiveSession, ctx: Context) {
        val finalizeStart = System.currentTimeMillis()
        InAppLogger.d("FileReceiver", "finalize START tid=${session.tid.take(8)}")
        try {
            InAppLogger.d("FileReceiver",
                "finalize: ${session.received.get()}/${session.totalSize} received, failed=${session.failed.get()}")

            try { session.channel.force(true) } catch (e: Exception) {
                InAppLogger.err("FileReceiver", "B100c: fsync failed tid=${session.tid.take(8)}: ${e.message}")
                session.failed.set(true)
            }
            try { session.channel.close() } catch (_: Exception) {}
            try { session.raf.close() } catch (_: Exception) {}

            if (session.failed.get()) {
                // B101j11: явно удалить targetFile (API 28 direct write)
                if (session.targetFile != null) {
                    val ok = session.targetFile.delete()
                    InAppLogger.d("FileReceiver",
                        "B101j11: failed→delete target=${session.targetFile.absolutePath} ok=$ok")
                } else {
                    session.partFile.delete()
                }
                activeSessions.remove(session.tid)
                // busy уже освобождён в handleIncomingSocket
                // B80#59: если идёт newer transfer — не перезаписываем Failed
                val curF = AtomController.transferState.value
                // B116: не перезаписываем Idle/Paused/Success — юзер уже сбросил (cancel)
                val skipFailed = when (curF) {
                    is TransferState.Running -> curF.transferId != session.tid
                    is TransferState.Idle, is TransferState.Paused, is TransferState.Success,
                    is TransferState.UpdatePending -> true
                    else -> false
                }
                if (skipFailed) {
                    InAppLogger.d("FileReceiver",
                        "B116: skip Failed, state=${curF.javaClass.simpleName} (user reset)")
                } else {
                    AtomController.transferState.value = TransferState.Failed(
                        session.tid, session.peerName, session.name,
                        "Передача прервана — не все данные получены", "", ""
                    )
                }
                // stop → finalizeEnd()
                return
            }

            if (session.partFile.length() != session.totalSize) {
                InAppLogger.d("FileReceiver",
                    "size mismatch: ${session.partFile.length()}/${session.totalSize}")
                if (session.targetFile != null) {
                    val ok = session.targetFile.delete()
                    InAppLogger.d("FileReceiver",
                        "B101j11: size-mismatch→delete target ok=$ok")
                } else {
                    session.partFile.delete()
                }
                activeSessions.remove(session.tid)
                // busy уже освобождён в handleIncomingSocket
                // stop → finalizeEnd()
                return
            }

            // SHA-256
            val shaStart = System.currentTimeMillis()
            val actualHash = computeSha256(session.partFile)
            val shaMs = System.currentTimeMillis() - shaStart
            val hashOk = actualHash.equals(session.hash, ignoreCase = true)
            InAppLogger.d("FileReceiver",
                "SHA-256: ${if (hashOk) "OK" else "MISMATCH"} in ${shaMs}ms actual=${actualHash.take(16)}… expected=${session.hash.take(16)}…")

            // B123-FixA: cancel во время SHA (30-60s окно) — failed стал true после входа
            if (session.failed.get()) {
                InAppLogger.d("FileReceiver",
                    "B123-FixA: cancel during SHA tid=${session.tid.take(8)} — skip Success/UpdatePending")
                if (session.targetFile != null) session.targetFile.delete() else session.partFile.delete()
                activeSessions.remove(session.tid)
                return
            }

            // Если SHA-256 не сошёлся — не сохраняем битый файл в Downloads и не запускаем APK-update
            if (!hashOk) {
                InAppLogger.err("FileReceiver", "B109: SHA-256 mismatch → delete file, do NOT save")
                if (session.targetFile != null) session.targetFile.delete() else session.partFile.delete()
                activeSessions.remove(session.tid)
                TransferHistory.add(ctx, TransferHistory.Record(
                    id = session.tid,
                    peerName = session.peerName,
                    fileName = session.name,
                    bytes = session.totalSize,
                    durationMs = 0L,
                    status = "corrupted",
                    timestamp = System.currentTimeMillis(),
                    savedPath = ""
                ))
                val curF = AtomController.transferState.value
                val skipF = when (curF) {
                    is TransferState.Running -> curF.transferId != session.tid
                    is TransferState.Idle, is TransferState.Paused,
                    is TransferState.Success, is TransferState.UpdatePending -> true
                    else -> false
                }
                if (!skipF) {
                    AtomController.transferState.value = TransferState.Failed(
                        session.tid, session.peerName, session.name,
                        "SHA-256 mismatch (файл повреждён)", "", ""
                    )
                }
                return
            }

            // Детект apk-обновления Атома (до сохранения)
            val updateVc = checkAtomUpdate(ctx, session.partFile, session.name)

            // MediaStore сам уникализирует имя если файл существует
            val msStart = System.currentTimeMillis()
            // B15: если файл из папки — сохраняем с подпутём
            val dirPart = session.relativePath?.substringBeforeLast('/', "")
                ?.ifBlank { null }
            // B101j-v1: API 28 — файл уже в target, save = 0 (только scanFile)
            val result: MediaStoreSaver.SaveResult = if (session.targetFile != null) {
                android.media.MediaScannerConnection.scanFile(
                    ctx, arrayOf(session.targetFile.absolutePath), null, null
                )
                InAppLogger.d("FileReceiver",
                    "B101j: direct write, scanFile (${session.targetFile.absolutePath})")
                MediaStoreSaver.SaveResult(uri = null,
                    displayPath = session.targetFile.absolutePath)
            } else {
                MediaStoreSaver.save(ctx, session.partFile, session.name, null, dirPart)
            }
            val msMs = System.currentTimeMillis() - msStart
            try {
                com.mesh.core.CompactLog.receiver(
                    session.totalSize / 1024 / 1024, msMs, shaMs,
                    result.uri != null)
            } catch (_: Exception) {}
            InAppLogger.d("FileReceiver", "MediaStore save in ${msMs}ms → ${result.displayPath}")
            val savedName = result.displayPath.substringAfterLast('/')
            if (savedName != session.name) {
                InAppLogger.d("FileReceiver",
                    "name collision: requested='" + session.name + "' saved='" + savedName + "'")
            }

            // B101j: удалять staging только если это НЕ target (API 29+)
            if (session.targetFile == null) {
                session.partFile.delete()
            }
            activeSessions.remove(session.tid)
            // busy уже освобождён в handleIncomingSocket

            // B101h: на API 28 saveLegacy возвращает uri=null, но displayPath заполнен
            if (result.uri != null || result.displayPath.isNotBlank()) {
                InAppLogger.d("FileReceiver", "B101h: saved uri=${result.uri} path=${result.displayPath}")
                // B116: savedPath = content URI (API 29+) или absolute path (API 28)
                // иначе HistoryActivity.File(relativePath) не существует
                val savedPathValue: String = when {
                    result.uri != null -> result.uri.toString()
                    result.displayPath.startsWith("/") -> result.displayPath
                    else -> "/storage/emulated/0/${result.displayPath}"
                }
                TransferHistory.add(ctx, TransferHistory.Record(
                    id = session.tid,
                    peerName = session.peerName,
                    fileName = result.displayPath.substringAfterLast('/').ifBlank { session.name },
                    bytes = session.totalSize,
                    durationMs = 0L,
                    status = if (hashOk) "success" else "corrupted",
                    timestamp = System.currentTimeMillis(),
                    savedPath = savedPathValue
                ))
                if (updateVc != null && result.uri != null) {
                    // B123-FixB: skip UpdatePending если Running(другой) или user reset (симметрично B116)
                    val curU = AtomController.transferState.value
                    val skipU = when (curU) {
                        is TransferState.Running -> curU.transferId != session.tid
                        is TransferState.Idle, is TransferState.Paused,
                        is TransferState.Success, is TransferState.UpdatePending -> true
                        else -> false
                    }
                    if (skipU) {
                        InAppLogger.d("FileReceiver",
                            "B123-FixB: skip UpdatePending, state=${curU.javaClass.simpleName}")
                    } else {
                        AtomController.transferState.value = TransferState.UpdatePending(
                            apkUri = result.uri.toString(),
                            versionCode = updateVc,
                            peerName = session.peerName,
                            fileName = session.name,
                            bytesTotal = session.totalSize
                        )
                        InAppLogger.d("FileReceiver",
                            "UpdatePending: build=$updateVc, uri=${result.uri}")
                    }
                } else {
                    // B123-FixB: skip Success если Running(другой) или user reset (симметрично B116)
                    val curS = AtomController.transferState.value
                    val skipS = when (curS) {
                        is TransferState.Running -> curS.transferId != session.tid
                        is TransferState.Idle, is TransferState.Paused,
                        is TransferState.Success, is TransferState.UpdatePending -> true
                        else -> false
                    }
                    if (skipS) {
                        InAppLogger.d("FileReceiver",
                            "B123-FixB: skip Success, state=${curS.javaClass.simpleName}")
                    } else {
                        if (hashOk) {
                            try { com.mesh.core.InAppLogger.recv("SUCCESS " + session.name + " " + session.totalSize + "b") } catch (_: Exception) {}
                            try { BadgeHelper.increment(ctx) } catch (_: Exception) {}
                            AtomController.transferState.value = TransferState.Success(
                                session.peerName, 1, session.totalSize, 0
                            )
                            InAppLogger.d("FileReceiver", "Success state set (hashOk=true)")
                        } else {
                            AtomController.transferState.value = TransferState.Failed(
                                session.tid, session.peerName, session.name,
                                "SHA-256 mismatch (corrupted)", "", ""
                            )
                            InAppLogger.err("FileReceiver", "B109: SHA-256 mismatch → Failed")
                        }
                    }
                }
            } else {
                // B101h: явный Failed вместо тихого игнора
                InAppLogger.err("FileReceiver",
                    "B101h: save failed uri=${result.uri} path='${result.displayPath}'")
                val curH = AtomController.transferState.value
                if (curH is TransferState.Running && curH.transferId == session.tid) {
                    AtomController.transferState.value = TransferState.Failed(
                        session.tid, session.peerName, session.name,
                        "Не сохранилось (нет места/SELinux)", "", "")
                }
            }
            // stop → finalizeEnd()
        } catch (e: Exception) {
            InAppLogger.d("FileReceiver", "finalize error: ${e.message}")
            activeSessions.remove(session.tid)
            // busy уже освобождён в handleIncomingSocket
            // stop → finalizeEnd()
        } finally {
            InAppLogger.d("FileReceiver",
                "finalize DONE in ${System.currentTimeMillis() - finalizeStart}ms")
        }
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

fun cancelActiveReceive(ctx: Context) {
        InAppLogger.d("FileReceiver", "cancelActiveReceive")
        activeSessions.values.forEach { s ->
            s.failed.set(true)
            s.sockets.forEach { try { it.close() } catch (_: Exception) {} }
            try { s.channel.close() } catch (_: Exception) {}
            try { s.raf.close() } catch (_: Exception) {}
            s.partFile.delete()
        }
        activeSessions.clear()
        _isBusy.set(false)
        AtomController.transferState.value = TransferState.Idle
        FileReceiverService.stop(ctx)
    }

    fun onPause(ctx: Context, transferId: String) {
        InAppLogger.d("FileReceiver", "FILE_PAUSE tid=${transferId.take(8)}")
        val session = activeSessions[transferId]
        if (session != null) {
            session.paused.set(true)
            session.lastProgressAt = System.currentTimeMillis()
            // B117: на receive-side переводим state Running → Paused
            val cur = AtomController.transferState.value
            if (cur is TransferState.Running && cur.transferId == transferId) {
                AtomController.transferState.value = TransferState.Paused(
                    cur.transferId, cur.peerName, cur.fileName,
                    cur.bytesSent, cur.bytesTotal, cur.fileIndex, cur.fileCount
                )
                InAppLogger.d("FileReceiver",
                    "B117: state Running→Paused for receiver (tid=${transferId.take(8)})")
            }
            InAppLogger.d("FileReceiver", "session paused: ${transferId.take(8)}")
        } else {
            InAppLogger.d("FileReceiver", "onPause: no session for ${transferId.take(8)}")
        }
    }

    fun onCancel(ctx: Context, transferId: String) {
        try { com.mesh.core.InAppLogger.recv("CANCEL tid=" + transferId.take(8)) } catch (_: Exception) {}
        InAppLogger.d("FileReceiver", "FILE_CANCEL tid=${transferId.take(8)}")
        val session = activeSessions.remove(transferId)
        if (session != null) {
            session.failed.set(true)
            // B94: закрываем sockets/raf, но _isBusy отпускаем ТОЛЬКО когда все
            // threads finish (иначе multi-thread (B91) параллельно пишут в raf
            // после _isBusy=false → corrupt нового файла)
            session.sockets.forEach { try { it.close() } catch (_: Exception) {} }
            try { session.channel.close() } catch (_: Exception) {}
            try { session.raf.close() } catch (_: Exception) {}
            try { session.partFile.delete() } catch (_: Exception) {}
            // Ждём 300мс на thread finalization
            Thread {
                Thread.sleep(300)
                _isBusy.set(false)
                InAppLogger.d("FileReceiver", "B94: busy released after cancel wait")
            }.apply { isDaemon = true }.start()
        } else {
            _isBusy.set(false)
        }
        AtomController.transferState.value = TransferState.Idle
        FileReceiverService.stop(ctx)
    }
}

