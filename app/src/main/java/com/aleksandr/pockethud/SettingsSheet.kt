package com.aleksandr.pockethud

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal class SettingsSheetCallbacks(
    val currentMicSource: () -> MicSource,
    val onSelectMic: (MicSource) -> Unit,
    val onBleDiagnostic: () -> Unit,
    val onBluetoothProbe: () -> Unit,
    val currentOutputSummary: () -> String,
    val isMuted: () -> Boolean,
    val onChooseOutputDevice: () -> Unit,
    val onToggleMuteOnly: () -> Unit,
    val currentApiKey: () -> String,
    val onEditApiKey: () -> Unit,
    val onCopySummary: () -> Unit,
    val onShareSessionLog: () -> Unit,
    val onShareBleLog: () -> Unit,
    val onZipCleanup: () -> Unit
)

internal fun showSettingsSheet(context: Context, cb: SettingsSheetCallbacks): Dialog {
    val dialog = Dialog(context)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(HudPalette.Canvas)
    }

    // Header
    val header = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(HudPalette.Canvas)
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    val backBtn = TextView(context).apply {
        text = "←"
        textSize = 20f
        setTextColor(HudPalette.Forest)
        setTypeface(null, Typeface.BOLD)
        setPadding(context.dp(4), context.dp(4), context.dp(14), context.dp(4))
        isClickable = true
        setOnClickListener { dialog.dismiss() }
    }
    header.addView(backBtn)

    header.addView(TextView(context).apply {
        text = "Настройки"
        textSize = 20f
        setTextColor(HudPalette.Forest)
        setTypeface(null, Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    })
    root.addView(header)

    root.addView(View(context).apply {
        setBackgroundColor(HudPalette.Border)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.dp(1))
    })

    val scroll = ScrollView(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        )
    }

    val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(24))
    }

    fun addSectionLabel(title: String) {
        content.addView(TextView(context).apply {
            text = title.uppercase()
            textSize = 11f
            setTextColor(HudPalette.Muted)
            setTypeface(null, Typeface.BOLD)
            letterSpacing = 0.05f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(context.dp(4), context.dp(12), 0, context.dp(6)) }
        })
    }

    fun createCard(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.roundedDrawable(HudPalette.Paper, HudPalette.Border, 1, 16f)
        clipToOutline = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    fun addDivider(parent: LinearLayout) {
        parent.addView(View(context).apply {
            setBackgroundColor(HudPalette.Divider)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.dp(1))
        })
    }

    fun addRadioRow(
        parent: LinearLayout,
        title: String,
        subtitle: String? = null,
        selected: Boolean,
        actionText: String? = null,
        onAction: (() -> Unit)? = null,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(if (selected) HudPalette.Mint else Color.TRANSPARENT)
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            isClickable = true
            setOnClickListener { onClick() }
        }

        val dot = TextView(context).apply {
            text = if (selected) "●" else "○"
            textSize = 16f
            setTextColor(if (selected) HudPalette.Forest else HudPalette.Muted)
            setPadding(0, 0, context.dp(12), 0)
        }
        row.addView(dot)

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            textSize = 14f
            setTextColor(HudPalette.Ink)
            setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        })
        if (!subtitle.isNullOrBlank()) {
            textCol.addView(TextView(context).apply {
                text = subtitle
                textSize = 11.5f
                setTextColor(HudPalette.Muted)
            })
        }
        row.addView(textCol)

        if (!actionText.isNullOrBlank() && onAction != null) {
            row.addView(TextView(context).apply {
                text = actionText
                textSize = 12f
                setTextColor(HudPalette.Forest)
                setTypeface(null, Typeface.BOLD)
                setPadding(context.dp(10), context.dp(6), context.dp(4), context.dp(6))
                isClickable = true
                setOnClickListener { onAction() }
            })
        }

        parent.addView(row)
    }

    fun rebuildContent() {
        content.removeAllViews()

        // 1. Вход · Микрофон
        addSectionLabel("Вход · Микрофон")
        val micCard = createCard()
        val activeMic = cb.currentMicSource()
        val micEntries = listOf(
            Triple(MicSource.SMARTPHONE, "Микрофон смартфона", "Встроенный микрофон телефона"),
            Triple(MicSource.BLUETOOTH, "Bluetooth-гарнитура (SCO)", "Обычная BT-гарнитура"),
            Triple(MicSource.USB_C, "Микрофон USB-C", "Внешний USB-C микрофон / петличка"),
            Triple(MicSource.SOUNDCORE_SCO, "Soundcore Work (Bluetooth)", "Голосовой канал Bluetooth Live"),
            Triple(MicSource.SOUNDCORE_D3200, "Soundcore Work (BLE)", "Прямой приём BLE")
        )
        micEntries.forEachIndexed { index, (source, title, sub) ->
            if (index > 0) addDivider(micCard)
            val actionLabel = if (source == MicSource.SOUNDCORE_D3200) "BLE тест" else null
            val actionHandler = if (source == MicSource.SOUNDCORE_D3200) {
                { dialog.dismiss(); cb.onBleDiagnostic() }
            } else null
            addRadioRow(
                parent = micCard,
                title = title,
                subtitle = sub,
                selected = activeMic == source,
                actionText = actionLabel,
                onAction = actionHandler
            ) {
                cb.onSelectMic(source)
                rebuildContent()
            }
        }
        content.addView(micCard)

        // 2. Вывод звука (Перевод)
        addSectionLabel("Вывод звука (Перевод)")
        val outCard = createCard()
        val muted = cb.isMuted()
        addRadioRow(
            parent = outCard,
            title = "Устройство вывода звука",
            subtitle = "Сейчас: ${cb.currentOutputSummary()}",
            selected = !muted,
            actionText = "Выбрать",
            onAction = {
                cb.onChooseOutputDevice()
                dialog.dismiss()
            }
        ) {
            cb.onChooseOutputDevice()
            dialog.dismiss()
        }
        addDivider(outCard)
        addRadioRow(
            parent = outCard,
            title = "Только текст (без звука)",
            subtitle = if (muted) "Озвучка выключена" else "Выключить озвучку в наушник/динамик",
            selected = muted
        ) {
            cb.onToggleMuteOnly()
            rebuildContent()
        }
        content.addView(outCard)

        // 3. API-ключ
        addSectionLabel("API-ключ")
        val apiCard = createCard()
        val rawKey = cb.currentApiKey().trim()
        val maskedKey = when {
            rawKey.isEmpty() -> "Не задан — нажмите «Изменить»"
            rawKey.length <= 8 -> "••••••••"
            else -> "${rawKey.take(4)}••••••••••${rawKey.takeLast(4)}"
        }
        val apiRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            isClickable = true
            setOnClickListener {
                dialog.dismiss()
                cb.onEditApiKey()
            }
        }
        val apiTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        apiTextCol.addView(TextView(context).apply {
            text = "Google AI Studio Key"
            textSize = 14f
            setTextColor(HudPalette.Ink)
            setTypeface(null, Typeface.BOLD)
        })
        apiTextCol.addView(TextView(context).apply {
            text = maskedKey
            textSize = 12f
            setTextColor(if (rawKey.isEmpty()) HudPalette.StopRed else HudPalette.Muted)
        })
        apiRow.addView(apiTextCol)
        apiRow.addView(TextView(context).apply {
            text = "Изменить"
            textSize = 12.5f
            setTextColor(HudPalette.Forest)
            setTypeface(null, Typeface.BOLD)
        })
        apiCard.addView(apiRow)
        content.addView(apiCard)

        // 4. Диагностика и сервис
        addSectionLabel("Диагностика")
        val diagCard = createCard()
        val btnRow1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(6))
        }
        fun diagButton(label: String, marginEndDp: Int = 0, onClick: () -> Unit): TextView = TextView(context).apply {
            text = label
            textSize = 12f
            setTextColor(HudPalette.Forest)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = context.roundedDrawable(HudPalette.SoftGreenBtn, HudPalette.Border, 1, 10f)
            setPadding(context.dp(8), context.dp(10), context.dp(8), context.dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (marginEndDp > 0) marginEnd = context.dp(8)
            }
            isClickable = true
            setOnClickListener { onClick() }
        }
        btnRow1.addView(diagButton("Сводка", 8) { cb.onCopySummary() })
        btnRow1.addView(diagButton("Лог сессии", 8) { cb.onShareSessionLog() })
        btnRow1.addView(diagButton("Лог BLE", 0) { cb.onShareBleLog() })
        diagCard.addView(btnRow1)

        val btnRow2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(10))
        }
        btnRow2.addView(diagButton("Тест BT → BT", 8) { dialog.dismiss(); cb.onBluetoothProbe() })
        btnRow2.addView(diagButton("Очистить ZIP", 0) { dialog.dismiss(); cb.onZipCleanup() })
        diagCard.addView(btnRow2)
        content.addView(diagCard)
    }

    rebuildContent()
    scroll.addView(content)
    root.addView(scroll)

    dialog.setContentView(root)
    dialog.window?.let { w ->
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        w.setBackgroundDrawable(ColorDrawable(HudPalette.Canvas))
    }
    dialog.show()
    return dialog
}
