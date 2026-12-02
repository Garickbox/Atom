package com.garickbox.atom

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.mesh.core.InAppLogger

class AtomWidgetUltraProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_DISMISS_ERROR = "com.garickbox.atom.WIDGET_DISMISS_ERROR"
        @Volatile private var lastRefresh: Long = 0L

        fun refreshNow(ctx: Context) = refresh(ctx, force = true)

        fun refresh(ctx: Context, force: Boolean = false) {
            try {
                val now = System.currentTimeMillis()
                if (!force && now - lastRefresh < 500L) return
                lastRefresh = now
                val mgr = AppWidgetManager.getInstance(ctx)
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, AtomWidgetUltraProvider::class.java))
                if (ids.isEmpty()) return
                mgr.updateAppWidget(ids, buildRvs(ctx, AtomController.transferState.value))
            } catch (e: Exception) {
                InAppLogger.d("WidgetUltra", "refresh: " + e.message)
            }
        }

        private fun buildRvs(ctx: Context, state: TransferState): RemoteViews {
            val rv = RemoteViews(ctx.packageName, R.layout.widget_atom_ultra)
            rv.setOnClickPendingIntent(R.id.ultra_root, piOpenApp(ctx))
            val showTimer = state !is TransferState.Running &&
                state !is TransferState.Paused &&
                state !is TransferState.Success &&
                state !is TransferState.Failed &&
                state !is TransferState.UpdatePending &&
                WidgetReceiveService.isActive
            if (showTimer) {
                val remainMs = (WidgetReceiveService.activeUntil - System.currentTimeMillis()).coerceAtLeast(0L)
                rv.setViewVisibility(R.id.timer, android.view.View.VISIBLE)
                rv.setChronometerCountDown(R.id.timer, true)
                rv.setChronometer(R.id.timer, android.os.SystemClock.elapsedRealtime() + remainMs, "%s", true)
            } else {
                rv.setChronometer(R.id.timer, android.os.SystemClock.elapsedRealtime(), "%s", false)
                rv.setViewVisibility(R.id.timer, android.view.View.GONE)
            }
            when (state) {
                is TransferState.Running -> {
                    val pct = if (state.bytesTotal > 0) (state.bytesSent * 100 / state.bytesTotal).toInt() else 0
                    val icon = if (state.isReceiver) "📥" else "📤"
                    rv.setTextViewText(R.id.status, "$icon $pct%")
                    rv.setViewVisibility(R.id.progress, android.view.View.VISIBLE)
                    rv.setProgressBar(R.id.progress, 100, pct, state.bytesTotal <= 0)
                    if (state.isReceiver) {
                        rv.setTextViewText(R.id.btn_action, "✕")
                        rv.setOnClickPendingIntent(R.id.btn_action, piReceiverCancel(ctx, 7101))
                    } else {
                        rv.setTextViewText(R.id.btn_action, "⏸")
                        rv.setOnClickPendingIntent(R.id.btn_action, piService(ctx, 7102, TransferNotification.ACTION_PAUSE))
                    }
                }
                is TransferState.Paused -> {
                    val pct = if (state.bytesTotal > 0) (state.bytesSent * 100 / state.bytesTotal).toInt() else 0
                    rv.setTextViewText(R.id.status, "⏸ Пауза · $pct%")
                    rv.setViewVisibility(R.id.progress, android.view.View.VISIBLE)
                    rv.setProgressBar(R.id.progress, 100, pct, false)
                    rv.setTextViewText(R.id.btn_action, "▶")
                    rv.setOnClickPendingIntent(R.id.btn_action, piService(ctx, 7103, TransferNotification.ACTION_RESUME))
                }
                is TransferState.Success -> {
                    rv.setViewVisibility(R.id.progress, android.view.View.GONE)
                    rv.setTextViewText(R.id.status, "✅ Готово")
                    rv.setTextViewText(R.id.btn_action, "📥")
                    rv.setOnClickPendingIntent(R.id.btn_action, piToggle(ctx))
                }
                is TransferState.Failed -> {
                    rv.setViewVisibility(R.id.progress, android.view.View.GONE)
                    rv.setTextViewText(R.id.status, "⚠️ Ошибка")
                    rv.setTextViewText(R.id.btn_action, "✕")
                    rv.setOnClickPendingIntent(R.id.btn_action, piDismissError(ctx, 7104))
                }
                is TransferState.UpdatePending -> {
                    rv.setViewVisibility(R.id.progress, android.view.View.GONE)
                    rv.setTextViewText(R.id.status, "⬆️ build-" + state.versionCode)
                    rv.setTextViewText(R.id.btn_action, "⬆")
                    rv.setOnClickPendingIntent(R.id.btn_action, piOpenApp(ctx))
                }
                else -> {
                    rv.setViewVisibility(R.id.progress, android.view.View.GONE)
                    if (WidgetReceiveService.isActive) {
                        rv.setTextViewText(R.id.status, "📥 Приём")
                        rv.setTextViewText(R.id.btn_action, "⏹")
                    } else {
                        rv.setTextViewText(R.id.status, "Готов")
                        rv.setTextViewText(R.id.btn_action, "📥")
                    }
                    rv.setOnClickPendingIntent(R.id.btn_action, piToggle(ctx))
                }
            }
            return rv
        }

        private fun activityOptionsBundle(): android.os.Bundle? {
            if (android.os.Build.VERSION.SDK_INT < 34) return null
            return android.app.ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
                .toBundle()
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
        private fun piDismissError(ctx: Context, code: Int): PendingIntent {
            val i = Intent(ctx, AtomWidgetUltraProvider::class.java).apply { action = ACTION_DISMISS_ERROR }
            return PendingIntent.getBroadcast(ctx, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        private fun piToggle(ctx: Context): PendingIntent {
            val i = Intent(ctx, WidgetReceiveService::class.java).apply { action = WidgetReceiveService.ACTION_TOGGLE }
            return PendingIntent.getForegroundService(ctx, 7105, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        private fun piOpenApp(ctx: Context): PendingIntent {
            val i = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            return PendingIntent.getActivity(ctx, 7106, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE, activityOptionsBundle())
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        try { appWidgetManager.updateAppWidget(appWidgetIds, buildRvs(context, AtomController.transferState.value)) }
        catch (_: Exception) {}
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            "com.garickbox.atom.WIDGET_REFRESH_ULTRA" -> refresh(context, force = true)
            ACTION_DISMISS_ERROR -> {
                if (AtomController.transferState.value is TransferState.Failed) {
                    AtomController.transferState.value = TransferState.Idle
                }
                AtomWidgetCompactProvider.refresh(context, force = true)
                refresh(context, force = true)
                AtomQSTile.requestUpdate(context)
            }
        }
    }
}

