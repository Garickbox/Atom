package com.garickbox.atom

import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import com.mesh.core.InAppLogger
import java.io.File
import java.security.MessageDigest

/**
 * Проверка подписи и packageName скачанного APK, поиск/сохранение OTA-APK в Downloads
 * и безопасный запуск системного установщика (Toast всегда на Main Looper).
 */
object ApkSignatureVerifier {

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun showToast(ctx: Context, message: String, duration: Int = Toast.LENGTH_LONG) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Toast.makeText(ctx, message, duration).show()
        } else {
            mainHandler.post {
                try {
                    Toast.makeText(ctx.applicationContext, message, duration).show()
                } catch (_: Exception) {}
            }
        }
    }

    fun currentVersionCodeLong(ctx: Context): Long {
        return try {
            val pkg = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode
            else @Suppress("DEPRECATION") pkg.versionCode.toLong()
        } catch (_: Exception) {
            0L
        }
    }

    fun currentVersionCode(ctx: Context): Int = currentVersionCodeLong(ctx).toInt()

    fun canInstall(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= 26) {
            ctx.packageManager.canRequestPackageInstalls()
        } else true
    }

    fun requestInstallPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 26) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(intent)
            showToast(activity, "Разрешите установку — скачивание начнётся автоматически при возврате")
        }
    }

    private enum class SigCheck { MATCH, MISMATCH, UNREADABLE }

    private fun checkSignature(ctx: Context, apk: File): SigCheck {
        return try {
            val pm = ctx.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            val pkgInfo = if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apk.absolutePath, flags)
            } ?: return SigCheck.UNREADABLE
            if (pkgInfo.packageName != ctx.packageName) {
                InAppLogger.err("ApkVerify", "APK pkg mismatch: ${pkgInfo.packageName}")
                return SigCheck.MISMATCH
            }
            val curInfo = if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(ctx.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(ctx.packageName, flags)
            }
            fun sigHashes(pi: PackageInfo): Set<String> {
                val md = MessageDigest.getInstance("SHA-256")
                val sigs: Array<Signature>? = if (Build.VERSION.SDK_INT >= 28) {
                    pi.signingInfo?.let { info ->
                        if (info.hasMultipleSigners()) info.apkContentsSigners
                        else info.signingCertificateHistory
                    } ?: @Suppress("DEPRECATION") pi.signatures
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
            if (a.isEmpty() || b.isEmpty()) {
                InAppLogger.d("ApkVerify", "sigs empty (archive=${a.size}, installed=${b.size}) — delegate to system installer")
                return SigCheck.UNREADABLE
            }
            if (a.any { it in b }) SigCheck.MATCH else {
                InAppLogger.err("ApkVerify", "APK signing cert mismatch (${a.first().take(12)} vs ${b.first().take(12)})")
                SigCheck.MISMATCH
            }
        } catch (e: Exception) {
            InAppLogger.err("ApkVerify", "checkSignature error: ${e.message}")
            SigCheck.UNREADABLE
        }
    }

    fun verifySignature(ctx: Context, apk: File): Boolean = checkSignature(ctx, apk) == SigCheck.MATCH

    fun installApk(ctx: Context, apk: File) {
        try {
            if (checkSignature(ctx, apk) == SigCheck.MISMATCH) {
                showToast(ctx, "Подпись APK не совпадает — удалите старый Атом и установите новый из Загрузок")
                return
            }
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            InAppLogger.d("ApkVerify", "installer started")
        } catch (e: Exception) {
            InAppLogger.err("ApkVerify", "installApk error: ${e.message}")
            showToast(ctx, "Не удалось открыть установщик: ${e.message}")
        }
    }

    fun installApkFromUri(ctx: Context, apkUri: Uri) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            InAppLogger.d("ApkVerify", "installer started from uri: $apkUri")
        } catch (e: Exception) {
            InAppLogger.err("ApkVerify", "installApkFromUri error: ${e.message}")
            showToast(ctx, "Не удалось открыть установщик: ${e.message}")
        }
    }

    fun findDownloadedApk(ctx: Context, forceReinstall: Boolean): UpdateChecker.DownloadedApk? {
        if (Build.VERSION.SDK_INT < 29) return null
        val savedVc = ctx.getSharedPreferences("atom", Context.MODE_PRIVATE)
            .getInt("last_downloaded_apk_vc", 0)
        if (savedVc > 0 && savedVc <= BuildConfig.VERSION_CODE && !forceReinstall) {
            InAppLogger.d("ApkVerify", "findDownloadedApk: savedVc=$savedVc <= current=${BuildConfig.VERSION_CODE} -> skip")
            return null
        }
        return try {
            val cursor = ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.DATE_ADDED
                ),
                "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("Atom%.apk", "Download/Atom/Documents%"),
                "${MediaStore.Downloads.DATE_ADDED} DESC"
            )
            cursor?.use { c ->
                if (c.moveToFirst()) {
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: "Atom.apk"
                    val date = c.getLong(2)
                    val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                    InAppLogger.d("ApkVerify", "findDownloadedApk: $name date=$date")
                    return UpdateChecker.DownloadedApk(uri, name, date)
                }
            }
            null
        } catch (e: Exception) {
            InAppLogger.d("ApkVerify", "findDownloadedApk error: ${e.message}")
            null
        }
    }

    fun saveApkToDownloads(ctx: Context, apk: File, tag: String): Uri? {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ctx.contentResolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                    arrayOf("Atom%.apk", "Download/Atom/Documents%")
                )
            } catch (_: Exception) {}
        }
        return try {
            val result = MediaStoreSaver.save(
                ctx, apk, "Atom.apk", "application/vnd.android.package-archive"
            )
            val vc = tag.removePrefix("build-").toIntOrNull() ?: 0
            if (vc > 0) {
                ctx.getSharedPreferences("atom", Context.MODE_PRIVATE)
                    .edit().putInt("last_downloaded_apk_vc", vc).apply()
            }
            InAppLogger.d("ApkVerify", "apk saved to downloads: ${result.displayPath}, uri=${result.uri}")
            result.uri
        } catch (e: Exception) {
            InAppLogger.d("ApkVerify", "saveApkToDownloads error: ${e.message}")
            null
        }
    }
}
