package com.garickbox.atom

import android.app.Activity
import android.graphics.Typeface
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.mesh.core.InAppLogger

/**
 * Общий BottomSheet после подключения по QR или NFC для выбора категории отправки.
 */
object HandoverPickerSheet {

    fun show(
        activity: Activity,
        peerName: String,
        onPickImages: () -> Unit,
        onPickVideos: () -> Unit,
        onPickFiles: () -> Unit,
        onPickFolder: () -> Unit,
        onCancel: () -> Unit
    ) {
        try {
            val sheet = BottomSheetDialog(activity)
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 56, 48, 40)
            }
            container.addView(TextView(activity).apply {
                text = "Что отправить на $peerName?"
                textSize = 20f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, 0, 32)
            })
            val options = listOf(
                "📷  Фото" to onPickImages,
                "🎬  Видео" to onPickVideos,
                "📄  Файл" to onPickFiles,
                "📁  Папка" to onPickFolder
            )
            options.forEach { (label, action) ->
                container.addView(TextView(activity).apply {
                    text = label
                    textSize = 16f
                    setPadding(16, 36, 16, 36)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        sheet.dismiss()
                        action()
                    }
                })
            }
            sheet.setOnCancelListener { onCancel() }
            sheet.setContentView(container)
            sheet.show()
        } catch (e: Exception) {
            InAppLogger.err("HandoverSheet", "show error: ${e.message}")
            onCancel()
        }
    }
}
