package com.garickbox.atom

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import com.mesh.core.CompactLog
import com.mesh.core.InAppLogger
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Завершение входящего файла: fsync, проверка длины и SHA-256, удаление битых данных,
 * сохранение в MediaStore (или scanFile на API 28), детекция APK-обновления и запись в историю.
 */
object ReceiverFinalizer {

    fun finalizeSession(
        session: ReceiveSession,
        ctx: Context,
        activeSessions: ConcurrentHashMap<String, ReceiveSession>
    ) {
        val finalizeStart = System.currentTimeMillis()
        InAppLogger.d("ReceiverFinalizer", "finalize START tid=${session.tid.take(8)}")
        try {
            InAppLogger.d(
                "ReceiverFinalizer",
                "finalize: ${session.received.get()}/${session.totalSize}, failed=${session.failed.get()}"
            )
            try {
                session.channel.force(true)
            } catch (e: Exception) {
                InAppLogger.err("ReceiverFinalizer", "fsync failed tid=${session.tid.take(8)}: ${e.message}")
                session.failed.set(true)
            }
            try { session.channel.close() } catch (_: Exception) {}
            try { session.raf.close() } catch (_: Exception) {}

            if (session.failed.get()) {
                val ok = session.deleteBackingFiles()
                InAppLogger.d("ReceiverFinalizer", "failed -> deleted backing file=$ok")
                activeSessions.remove(session.tid)
                val curF = AtomController.transferState.value
                val skipFailed = when (curF) {
                    is TransferState.Running -> curF.transferId != session.tid
                    is TransferState.Idle, is TransferState.Paused,
                    is TransferState.Success, is TransferState.UpdatePending -> true
                    else -> false
                }
                if (!skipFailed) {
                    AtomController.transferState.value = TransferState.Failed(
                        session.tid, session.peerName, session.name,
                        "Передача прервана — не все данные получены", "", ""
                    )
                }
                return
            }

            if (session.partFile.length() != session.totalSize) {
                InAppLogger.d("ReceiverFinalizer", "size mismatch: ${session.partFile.length()}/${session.totalSize}")
                session.deleteBackingFiles()
                activeSessions.remove(session.tid)
                return
            }

            val shaStart = System.currentTimeMillis()
            val actualHash = computeSha256(session.partFile)
            val shaMs = System.currentTimeMillis() - shaStart
            val hashOk = actualHash.equals(session.hash, ignoreCase = true)
            InAppLogger.d(
                "ReceiverFinalizer",
                "SHA-256: ${if (hashOk) "OK" else "MISMATCH"} in ${shaMs}ms actual=${actualHash.take(16)} expected=${session.hash.take(16)}"
            )

            if (session.failed.get()) {
                InAppLogger.d("ReceiverFinalizer", "cancel during SHA tid=${session.tid.take(8)} — cleanup")
                session.deleteBackingFiles()
                activeSessions.remove(session.tid)
                return
            }

            if (!hashOk) {
                InAppLogger.err("ReceiverFinalizer", "B109: SHA-256 mismatch -> delete file, do NOT save")
                session.deleteBackingFiles()
                activeSessions.remove(session.tid)
                TransferHistory.add(
                    ctx,
                    TransferHistory.Record(
                        id = session.tid,
                        peerName = session.peerName,
                        fileName = session.name,
                        bytes = session.totalSize,
                        durationMs = 0L,
                        status = "corrupted",
                        timestamp = System.currentTimeMillis(),
                        savedPath = ""
                    )
                )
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

            val updateVc = checkAtomUpdate(ctx, session.partFile, session.name)
            val msStart = System.currentTimeMillis()
            val dirPart = session.relativePath?.substringBeforeLast('/', "")?.ifBlank { null }
            val result: MediaStoreSaver.SaveResult = if (session.targetFile != null) {
                MediaScannerConnection.scanFile(
                    ctx, arrayOf(session.targetFile.absolutePath), null, null
                )
                InAppLogger.d("ReceiverFinalizer", "B101j: direct write scanFile (${session.targetFile.absolutePath})")
                MediaStoreSaver.SaveResult(uri = null, displayPath = session.targetFile.absolutePath)
            } else {
                MediaStoreSaver.save(ctx, session.partFile, session.name, null, dirPart)
            }
            val msMs = System.currentTimeMillis() - msStart
            try {
                CompactLog.receiver(session.totalSize / 1024 / 1024, msMs, shaMs, result.uri != null)
            } catch (_: Exception) {}
            InAppLogger.d("ReceiverFinalizer", "MediaStore save in ${msMs}ms -> ${result.displayPath}")

            if (session.targetFile == null) {
                session.partFile.delete()
            }
            activeSessions.remove(session.tid)

            if (result.uri != null || result.displayPath.isNotBlank()) {
                val savedPathValue: String = when {
                    result.uri != null -> result.uri.toString()
                    result.displayPath.startsWith("/") -> result.displayPath
                    else -> "/storage/emulated/0/${result.displayPath}"
                }
                TransferHistory.add(
                    ctx,
                    TransferHistory.Record(
                        id = session.tid,
                        peerName = session.peerName,
                        fileName = result.displayPath.substringAfterLast('/').ifBlank { session.name },
                        bytes = session.totalSize,
                        durationMs = 0L,
                        status = "success",
                        timestamp = System.currentTimeMillis(),
                        savedPath = savedPathValue
                    )
                )
                if (updateVc != null && result.uri != null) {
                    val curU = AtomController.transferState.value
                    val skipU = when (curU) {
                        is TransferState.Running -> curU.transferId != session.tid
                        is TransferState.Idle, is TransferState.Paused,
                        is TransferState.Success, is TransferState.UpdatePending -> true
                        else -> false
                    }
                    if (!skipU) {
                        AtomController.transferState.value = TransferState.UpdatePending(
                            apkUri = result.uri.toString(),
                            versionCode = updateVc,
                            peerName = session.peerName,
                            fileName = session.name,
                            bytesTotal = session.totalSize
                        )
                    }
                } else {
                    val curS = AtomController.transferState.value
                    val skipS = when (curS) {
                        is TransferState.Running -> curS.transferId != session.tid
                        is TransferState.Idle, is TransferState.Paused,
                        is TransferState.Success, is TransferState.UpdatePending -> true
                        else -> false
                    }
                    if (!skipS) {
                        try { InAppLogger.recv("SUCCESS ${session.name} ${session.totalSize}b") } catch (_: Exception) {}
                        try { BadgeHelper.increment(ctx) } catch (_: Exception) {}
                        AtomController.transferState.value = TransferState.Success(
                            session.peerName, 1, session.totalSize, 0
                        )
                    }
                }
            } else {
                InAppLogger.err("ReceiverFinalizer", "B101h: save failed uri=${result.uri} path='${result.displayPath}'")
                val curH = AtomController.transferState.value
                if (curH is TransferState.Running && curH.transferId == session.tid) {
                    AtomController.transferState.value = TransferState.Failed(
                        session.tid, session.peerName, session.name,
                        "Не сохранилось (нет места/SELinux)", "", ""
                    )
                }
            }
        } catch (e: Exception) {
            InAppLogger.d("ReceiverFinalizer", "finalize error: ${e.message}")
            activeSessions.remove(session.tid)
        } finally {
            InAppLogger.d("ReceiverFinalizer", "finalize DONE in ${System.currentTimeMillis() - finalizeStart}ms")
        }
    }

    fun checkAtomUpdate(ctx: Context, apkFile: File, fileName: String): Int? {
        if (!fileName.endsWith(".apk", ignoreCase = true)) return null
        return try {
            @Suppress("DEPRECATION")
            val info = ctx.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0) ?: return null
            if (info.packageName != ctx.packageName) return null
            val newVc = if (Build.VERSION.SDK_INT >= 28) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                info.versionCode
            }
            if (newVc > BuildConfig.VERSION_CODE) {
                InAppLogger.d("ReceiverFinalizer", "update apk detected: newVc=$newVc cur=${BuildConfig.VERSION_CODE}")
                newVc
            } else null
        } catch (e: Exception) {
            InAppLogger.d("ReceiverFinalizer", "checkAtomUpdate error: ${e.message}")
            null
        }
    }

    fun computeSha256(file: File): String {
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
}
