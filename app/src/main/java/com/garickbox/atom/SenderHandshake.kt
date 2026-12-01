package com.garickbox.atom

import com.mesh.core.InAppLogger
import com.mesh.core.MeshNode
import com.mesh.core.MeshPacket
import com.mesh.core.PacketType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class DeclineException(val reason: String) : Exception("Peer declined: $reason")

/**
 * Протокольный модуль согласования отправки файла:
 * отправка FILE_OFFER, ожидание FILE_ACCEPT / FILE_DECLINE и retry с backoff при busy.
 */
object SenderHandshake {

    data class AcceptResult(
        val acceptedOffset: Long,
        val acceptMs: Long,
        val busyCount: Int
    )

    private val pendingAccepts = ConcurrentHashMap<String, CompletableDeferred<Result<Long>>>()

    fun attachToNode(node: MeshNode?) {
        if (node == null) return
        node.onFileAccept = { tid, offset ->
            val deferred = pendingAccepts[tid]
            if (deferred != null) {
                InAppLogger.d("SenderHandshake", "got FILE_ACCEPT tid=${tid.take(8)} offset=$offset")
                deferred.complete(Result.success(offset))
            } else {
                InAppLogger.d("SenderHandshake", "got FILE_ACCEPT tid=${tid.take(8)} (late/no awaiter)")
            }
        }
        node.onFileDecline = { tid, reason ->
            InAppLogger.d("SenderHandshake", "got FILE_DECLINE tid=$tid reason=$reason")
            pendingAccepts[tid]?.complete(Result.failure(DeclineException(reason)))
        }
    }

    fun detachFromNode(node: MeshNode?) {
        try {
            node?.onFileAccept = null
            node?.onFileDecline = null
        } catch (_: Exception) {}
    }

    fun clearPending() {
        pendingAccepts.clear()
    }

    fun buildOfferJson(
        transferId: String,
        contentHash: String,
        name: String,
        size: Long,
        resumeOffset: Long,
        relativePath: String?,
        fileIndex: Int,
        fileCount: Int
    ): JSONObject = JSONObject().apply {
        put("tid", transferId)
        put("hash", contentHash)
        put("name", name)
        put("size", size)
        put("peer_id", AtomController.myId)
        put("peer_name", AtomController.myName)
        put("resume_offset", resumeOffset)
        put("relative_path", relativePath ?: "")
        put("file_index", fileIndex)
        put("file_count", fileCount)
    }

    suspend fun requestAccept(
        node: MeshNode,
        peerIp: String,
        transferId: String,
        offerJson: JSONObject,
        maxAttempts: Int = 30
    ): Result<AcceptResult> {
        var lastReason: String? = null
        val offerStart = System.currentTimeMillis()
        for (attempt in 1..maxAttempts) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("paused during offer retry-loop")
            }
            val deferred = CompletableDeferred<Result<Long>>()
            pendingAccepts[transferId] = deferred
            node.sendPacket(peerIp, MeshPacket(PacketType.FILE_OFFER, offerJson))
            val r = try {
                withTimeoutOrNull(1_500L) { deferred.await() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                pendingAccepts.remove(transferId, deferred)
            }
            if (r != null) {
                if (r.isSuccess) {
                    val offerMs = System.currentTimeMillis() - offerStart
                    val offset = r.getOrNull() ?: 0L
                    InAppLogger.d("SenderHandshake", "accept OK in ${offerMs}ms (attempt $attempt)")
                    return Result.success(AcceptResult(offset, offerMs, attempt - 1))
                }
                val reason = (r.exceptionOrNull() as? DeclineException)?.reason ?: "declined"
                if (reason == "busy") {
                    lastReason = "busy"
                    val delayMs = 200L * minOf(attempt, 3)
                    InAppLogger.d("SenderHandshake", "busy ($attempt/$maxAttempts) — retry in ${delayMs}ms")
                    delay(delayMs)
                    continue
                }
                return Result.failure(DeclineException(reason))
            }
            InAppLogger.d("SenderHandshake", "offer timeout ($attempt/$maxAttempts)")
        }
        return Result.failure(DeclineException(lastReason ?: "timeout"))
    }

    suspend fun retryOffer(
        node: MeshNode,
        peerIp: String,
        transferId: String,
        offerJson: JSONObject,
        maxAttempts: Int = 10
    ): Long? {
        for (offerAttempt in 1..maxAttempts) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("cancelled during reconnect offer")
            }
            val d = CompletableDeferred<Result<Long>>()
            pendingAccepts[transferId] = d
            node.sendPacket(peerIp, MeshPacket(PacketType.FILE_OFFER, offerJson))
            val r = try {
                withTimeoutOrNull(1_500L) { d.await() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                pendingAccepts.remove(transferId, d)
            }
            if (r != null && r.isSuccess) {
                return r.getOrNull() ?: 0L
            }
            if (r != null && !r.isSuccess) {
                val reason = (r.exceptionOrNull() as? DeclineException)?.reason
                if (reason != "busy") break
                delay(200L * minOf(offerAttempt, 3))
            }
        }
        return null
    }

    fun humanDeclineReason(reason: String): String = when (reason) {
        "busy" -> "Получатель занят — принимает другой файл"
        "no_space" -> "На устройстве получателя нет места"
        "tid_conflict" -> "Конфликт сессии — попробуйте ещё раз"
        "bad_size" -> "Некорректный размер файла"
        "declined" -> "Получатель отклонил приём"
        "timeout" -> "Нет ответа от получателя — проверьте Wi-Fi Direct"
        else -> "Ошибка передачи"
    }
}
