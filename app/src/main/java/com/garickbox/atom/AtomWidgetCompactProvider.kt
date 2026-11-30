package com.garickbox.atom

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.widget.RemoteViews
import com.mesh.core.InAppLogger

class AtomWidgetCompactProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_WIDGET_SEND = "com.garickbox.atom.WIDGET_SEND"
        @Volatile private var lastRefresh: Long = 0L

        fun refreshNow(ctx: android.content.Context) = refresh(ctx, force = true)

        /** B215: ring bitmap (перенесено из AtomWidgetProvider) — axiom#297 */
        fun makeRingBitmap(ctx: android.content.Context, pct: Int, sizePx: Int, showPercent: Boolean): android.graphics.Bitmap {
            val bmp = android.graphics.Bitmap.createBitmap(sizePx, sizePx, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            val stroke = sizePx * 0.10f
            val pad = stroke / 2f
            val rect = android.graphics.RectF(pad, pad, sizePx - pad, sizePx - pad)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = stroke
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
            paint.color = 0x33FFFFFF.toInt()
            c.drawArc(rect, 0f, 360f, false, paint)
            paint.color = 0xFFFFFFFF.toInt()
            val sweep = 360f * pct.coerceIn(0, 100) / 100f
            if (sweep > 0f) c.drawArc(rect, -90f, sweep, false, paint)
            if (showPercent) {
                paint.style = android.graphics.Paint.Style.FILL
                paint.textAlign = android.graphics.Paint.Align.CENTER
                paint.textSize = sizePx * 0.24f
                paint.color = 0xFFFFFFFF.toInt()
                paint.isFakeBoldText = true
                c.drawText("$pct%", sizePx / 2f, sizePx / 2f + paint.textSize * 0.35f, paint)
            }
            return bmp
        }

        fun refresh(ctx: Context, force: Boolean = false) {
            try {
                val now = System.currentTimeMillis()
                if (!force && now - lastRefresh < 500L) return
                lastRefresh = now
                val mgr = AppWidgetManager.getInstance(ctx)
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, AtomWidgetCompactProvider::class.java))
                if (ids.isEmpty()) return
                val rv = buildRvs(ctx, AtomController.transferState.value)
                mgr.updateAppWidget(ids, rv)
            } catch (e: Exception) {
                InAppLogger.d("WidgetCompact", "refresh: ${e.message}")
            }
        }

        private fun buildRvs(ctx: Context, state: TransferState): RemoteViews {
            val rv = RemoteViews(ctx.packageName, R.layout.widget_atom_compact)
            rv.setOnClickPendingIntent(R.id.compact_root, piOpenApp(ctx))

            val ringPct = when (state) {
                is TransferState.Running -> if (state.bytesTotal > 0) (state.bytesSent * 100 / state.bytesTotal).toInt() else 0
                else -> 0
            }
            val ringBmp = makeRingBitmap(ctx, ringPct, 200, showPercent = state is TransferState.Running)
            rv.setImageViewBitmap(R.id.ring, ringBmp)

            when (state) {
                is TransferState.Running -> {
                    val emoji = if (state.isReceiver) "📥" else "📤"
                    rv.setTextViewText(R.id.status, "$emoji ${state.fileIndex}/${state.fileCount}")
                    rv.setTextViewText(R.id.btn_action, if (state.isReceiver) "✕ Стоп" else "⏸ Пауза")
                    rv.setOnClickPendingIntent(R.id.btn_action,
                        if (state.isReceiver) piReceiverCancel(ctx, 6101)
                        else piService(ctx, 6102, TransferNotification.ACTION_PAUSE))
                }
                is TransferState.Paused -> {
                    rv.setTextViewText(R.id.status, "⏸ Пауза")
                    rv.setTextViewText(R.id.btn_action, "▶ Продолжить")
                    rv.setOnClickPendingIntent(R.id.btn_action, piService(ctx, 6103, TransferNotification.ACTION_RESUME))
                }
                is TransferState.Success -> {
                    rv.setTextViewText(R.id.status, "✅ Готово")
                    rv.setTextViewText(R.id.btn_action, "📥 Принять")
                    rv.setOnClickPendingIntent(R.id.btn_action, piToggle(ctx))
                }
                is TransferState.Failed -> {
                    rv.setTextViewText(R.id.status, "⚠️ Ошибка")
                    rv.setTextViewText(R.id.btn_action, "✕ Закрыть")
                    rv.setOnClickPendingIntent(R.id.btn_action, piService(ctx, 6104, TransferNotification.ACTION_CANCEL))
                }
                is TransferState.UpdatePending -> {
                    rv.setTextViewText(R.id.status, "⬆️ build-${state.versionCode}")
                    rv.setTextViewText(R.id.btn_action, "Установить")
                    rv.setOnClickPendingIntent(R.id.btn_action, piOpenApp(ctx))
                }
                else -> {
                    val fgs = WidgetReceiveService.isActive
                    if (fgs) {
                        val remain = (WidgetReceiveService.activeUntil - System.currentTimeMillis()) / 1000L
                        rv.setTextViewText(R.id.status, if (remain > 0) "📥 " + (remain / 60) + ":" + "%02d".format(remain % 60) else "📥 Приём")
                        rv.setTextViewText(R.id.btn_action, "⏹ Стоп")
                    } else {
                        rv.setTextViewText(R.id.status, "Готов")
                        rv.setTextViewText(R.id.btn_action, "📥 Принять")
                    }
                    rv.setOnClickPendingIntent(R.id.btn_action, piToggle(ctx))
                }
            }
            return rv
        }

        private fun piService(ctx: Context, code: Int, action: String): PendingIntent {
            val i = Intent(ctx, FileSenderService::class.java).apply { this.action = action }
            return PendingIntent.getForegroundService(ctx, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        private fun piReceiverCancel(ctx: Context, code: Int): PendingIntent {
            val i = Intent(ctx, FileReceiverService::class.java).apply {
                action = FileReceiverService.ACTION_CANCEL_RECEIVE
            }
            return PendingIntent.getForegroundService(ctx, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        private fun piToggle(ctx: Context): PendingIntent {
            val i = Intent(ctx, WidgetReceiveService::class.java).apply { action = WidgetReceiveService.ACTION_TOGGLE }
            return PendingIntent.getForegroundService(ctx, 6105, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        private fun piOpenApp(ctx: Context): PendingIntent {
            val i = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            return PendingIntent.getActivity(ctx, 6106, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        try { appWidgetManager.updateAppWidget(appWidgetIds, buildRvs(context, AtomController.transferState.value)) }
        catch (_: Exception) {}
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == "com.garickbox.atom.WIDGET_REFRESH_COMPACT") refresh(context, force = true)
    }
}

