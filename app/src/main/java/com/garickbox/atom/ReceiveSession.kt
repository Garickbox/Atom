package com.garickbox.atom

import java.io.File
import java.io.RandomAccessFile
import java.net.Socket
import java.nio.channels.FileChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Модель активной входящей сессии приёма файла и централизованное освобождение файлов/сокетов.
 */
data class ReceiveSession(
    val tid: String,
    val hash: String,
    val name: String,
    val totalSize: Long,
    val threadCount: Int,
    val peerName: String,
    val partFile: File,
    val targetFile: File? = null,
    val raf: RandomAccessFile,
    val channel: FileChannel,
    val received: AtomicLong = AtomicLong(0),
    val finished: AtomicInteger = AtomicInteger(0),
    val failed: AtomicBoolean = AtomicBoolean(false),
    val paused: AtomicBoolean = AtomicBoolean(false),
    val sockets: CopyOnWriteArrayList<Socket> = CopyOnWriteArrayList(),
    @Volatile var lastProgressAt: Long = System.currentTimeMillis(),
    val watchdogStarted: AtomicBoolean = AtomicBoolean(false),
    val relativePath: String? = null,
    val generation: AtomicInteger = AtomicInteger(1),
    val peerId: String = ""
) {
    fun closeQuietly() {
        sockets.forEach { try { it.close() } catch (_: Exception) {} }
        try { channel.close() } catch (_: Exception) {}
        try { raf.close() } catch (_: Exception) {}
    }

    fun deleteBackingFiles(): Boolean {
        return if (targetFile != null) {
            targetFile.delete()
        } else {
            partFile.delete()
        }
    }
}
