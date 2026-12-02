package com.garickbox.atom

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private val AtomLightColors = lightColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = Color(0xFF0F766E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCCFBF1),
    onSecondaryContainer = Color(0xFF134E4A),
    tertiary = Color(0xFF0284C7),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE0F2FE),
    onTertiaryContainer = Color(0xFF0C4A6E),
    background = Color(0xFFF8FAFC),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFEFF4FA),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCBD5E1),
    outlineVariant = Color(0xFFE2E8F0),
    error = Color(0xFFDC2626),
    onError = Color(0xFFFFFFFF)
)

private val AtomDarkColors = darkColorScheme(
    primary = Color(0xFF60A5FA),
    onPrimary = Color(0xFF0F172A),
    primaryContainer = Color(0xFF1E3A8A),
    onPrimaryContainer = Color(0xFFDBEAFE),
    secondary = Color(0xFF34D399),
    onSecondary = Color(0xFF052E16),
    secondaryContainer = Color(0xFF064E3B),
    onSecondaryContainer = Color(0xFFD1FAE5),
    tertiary = Color(0xFF38BDF8),
    onTertiary = Color(0xFF082F49),
    tertiaryContainer = Color(0xFF0C4A6E),
    onTertiaryContainer = Color(0xFFE0F2FE),
    background = Color(0xFF0B1120),
    onBackground = Color(0xFFF8FAFC),
    surface = Color(0xFF111827),
    onSurface = Color(0xFFF8FAFC),
    surfaceVariant = Color(0xFF1E293B),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF475569),
    outlineVariant = Color(0xFF334155),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A)
)

@Composable
fun AtomTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val ctx = LocalContext.current
        if (darkTheme) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    } else {
        if (darkTheme) AtomDarkColors else AtomLightColors
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}

/**
 * Видимая D-pad рамка и мягкий масштаб для Android TV без лишних фокус-остановок.
 */
@Composable
fun Modifier.tvFocusable(
    enabled: Boolean,
    shape: Shape = RoundedCornerShape(16.dp),
    focusColor: Color = MaterialTheme.colorScheme.primary
): Modifier {
    if (!enabled) return this
    var focused by remember { mutableStateOf(false) }
    val animScale by animateFloatAsState(
        targetValue = if (focused) 1.03f else 1.0f,
        animationSpec = tween(140),
        label = "tvFocusScale"
    )
    return this
        .scale(animScale)
        .onFocusChanged { focused = it.isFocused || it.hasFocus }
        .then(
            if (focused) Modifier.border(2.5.dp, focusColor, shape)
            else Modifier
        )
}

/**
 * Единые pure-JVM форматтеры размеров, скорости, ETA и относительного времени.
 */
object AtomFormat {

    fun bytes(b: Long): String {
        val safe = if (b < 0L) 0L else b
        if (safe < 1024L) return "$safe Б"
        if (safe < 1024L * 1024L) return "%.1f КБ".format(java.util.Locale.US, safe / 1024.0)
        if (safe < 1024L * 1024L * 1024L) {
            return "%.1f МБ".format(java.util.Locale.US, safe / (1024.0 * 1024.0))
        }
        return "%.1f ГБ".format(java.util.Locale.US, safe / (1024.0 * 1024.0 * 1024.0))
    }

    fun speed(bps: Long): String {
        if (bps <= 0L) return "…"
        if (bps < 1024L * 1024L) {
            return "%.0f КБ/с".format(java.util.Locale.US, bps / 1024.0)
        }
        return "%.1f МБ/с".format(java.util.Locale.US, bps / (1024.0 * 1024.0))
    }

    fun eta(bytesSent: Long, bytesTotal: Long, bytesPerSecond: Long): String {
        if (bytesPerSecond <= 0L || bytesTotal <= bytesSent) return "…"
        val sec = (bytesTotal - bytesSent) / bytesPerSecond
        val hrs = sec / 3600L
        val mins = (sec % 3600L) / 60L
        val remSec = sec % 60L
        return if (hrs > 0L) "%d:%02d:%02d".format(java.util.Locale.US, hrs, mins, remSec)
        else "%d:%02d".format(java.util.Locale.US, mins, remSec)
    }

    fun ago(ts: Long, nowMs: Long = System.currentTimeMillis()): String {
        val d = (nowMs - ts).coerceAtLeast(0L)
        return when {
            d < 30_000L -> "сейчас"
            d < 60_000L -> "${d / 1000L} сек назад"
            d < 3_600_000L -> "${d / 60_000L} мин назад"
            d < 86_400_000L -> "${d / 3_600_000L} ч назад"
            else -> "давно"
        }
    }

    fun pluralFiles(n: Int): String = when {
        n % 100 in 11..19 -> "файлов"
        n % 10 == 1 -> "файл"
        n % 10 in 2..4 -> "файла"
        else -> "файлов"
    }
}
