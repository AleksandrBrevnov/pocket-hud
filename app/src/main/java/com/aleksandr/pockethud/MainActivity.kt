package com.aleksandr.pockethud

import android.Manifest
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var recordingPlayer: MediaPlayer? = null
    private var audioSummaryProgressDialog: AlertDialog? = null
    private val textSummaryApi by lazy { AudioSummaryApi() }
    private var textSummaryCall: okhttp3.Call? = null
    private var textSummaryRequestId = 0L
    private var textSummaryDialog: AlertDialog? = null
    private var bleDiagnostic: D3200BleInput? = null
    private var activeAudioSummaryReqId: Long = 0L
    private var conversationExportProgressDialog: AlertDialog? = null
    private var activeConversationExportReqId: Long = 0L
    private var conversationExportThread: Thread? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private var scrollPending = false

    // Top bar
    private lateinit var liveStatusDot: View
    private lateinit var routeSubtitleText: TextView
    private lateinit var overlayIconBtn: TextView

    // Mode tabs (Variant B)
    private lateinit var tabDialogueBtn: TextView
    private lateinit var tabTranslationBtn: TextView
    private lateinit var tabOriginalBtn: TextView

    // Feed
    private lateinit var dialogueRecycler: RecyclerView
    private lateinit var dialogueLayoutManager: LinearLayoutManager
    private lateinit var dialogueAdapter: DialogueAdapter
    private lateinit var emptyPlaceholder: TextView

    // Bottom dock
    private lateinit var muteIconBtn: TextView
    private lateinit var muteLabelText: TextView
    private lateinit var mainCtaContainer: LinearLayout
    private lateinit var mainCtaIndicator: View
    private lateinit var mainCtaLabel: TextView
    private lateinit var micBarsContainer: LinearLayout
    private lateinit var micBar1: View
    private lateinit var micBar2: View
    private lateinit var micBar3: View

    private val prefsName = "pocket_hud_prefs"
    private val keyApiKey = "api_key"
    private val keyAudioMuted = "audio_muted"
    private val keyScreenMode = "screen_mode"
    private val keyMicSource = "mic_source"

    private var currentMode = ScreenMode.DIALOGUE
    private var currentMicSource = MicSource.SMARTPHONE
    private var latestStatusText = "Суфлёр остановлен"
    private var latestTelemetryText = "🎙️ 0% | 📦 0 | ⚡ 0"

    private val dialogueListener: (Int, DialogueTurn, Boolean) -> Unit = { turnIndex, turn, isNew ->
        onDialogueUpdated(turnIndex, turn, isNew)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(createLayout())

        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)

        val savedMicStr = prefs.getString(keyMicSource, MicSource.SMARTPHONE.name) ?: MicSource.SMARTPHONE.name
        currentMicSource = runCatching { MicSource.valueOf(savedMicStr) }.getOrDefault(MicSource.SMARTPHONE)
        PocketService.selectedMicSource = currentMicSource
        PocketService.selectedEngine = TranslationEngine.LIVE_WEBSOCKET
        PocketService.selectedLiveOutput = LiveOutputSelection.load(this)

        val isMuted = prefs.getBoolean(keyAudioMuted, false)
        PocketService.isAudioMuted = isMuted

        val savedMode = ScreenMode.fromSaved(prefs.getString(keyScreenMode, ScreenMode.DIALOGUE.name))
        setScreenMode(savedMode)

        setupServiceCallbacks()
        updateAllUi()
    }

    override fun onResume() {
        super.onResume()
        currentMicSource = PocketService.selectedMicSource
        PocketService.selectedLiveOutput = LiveOutputSelection.load(this)
        setupServiceCallbacks()
        restoreDialogueView()
        updateAllUi()
    }

    // =========================================================
    // UI Layout (Material 3 · Clean Main Screen)
    // =========================================================

    private fun createLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(HudPalette.Canvas)
        }

        // 1. Fixed 1-row Top App Bar (never changes height)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(HudPalette.Canvas)
            setPadding(dp(16), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(60)
            )
        }

        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(8) }
            isClickable = true
            setOnClickListener {
                Toast.makeText(
                    this@MainActivity,
                    "$latestStatusText\n$latestTelemetryText",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brandRow.addView(TextView(this).apply {
            text = "PocketHUD"
            textSize = 19f
            setTextColor(HudPalette.Forest)
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
        })

        liveStatusDot = View(this).apply {
            background = roundedDrawable(HudPalette.Muted, cornerRadiusDp = 99f)
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                marginStart = dp(8)
            }
        }
        brandRow.addView(liveStatusDot)
        brandCol.addView(brandRow)

        routeSubtitleText = TextView(this).apply {
            textSize = 11.5f
            setTextColor(HudPalette.Muted)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        brandCol.addView(routeSubtitleText)
        topBar.addView(brandCol)

        fun topIconButton(symbol: String, desc: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = symbol
            contentDescription = desc
            textSize = 18f
            setTextColor(HudPalette.Forest)
            gravity = Gravity.CENTER
            background = roundedDrawable(Color.TRANSPARENT, cornerRadiusDp = 12f)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginStart = dp(4)
            }
            isClickable = true
            setOnClickListener { onClick() }
        }

        val historyBtn = topIconButton("🕒", "История и записи") { showHistoryHubDialog() }
        overlayIconBtn = topIconButton("❐", "Плавающий оверлей") { toggleFloatingOverlay() }
        val settingsBtn = topIconButton("⚙", "Настройки") { openSettingsSheet() }.apply {
            background = roundedDrawable(HudPalette.SoftGreenBtn, cornerRadiusDp = 12f)
        }

        topBar.addView(historyBtn)
        topBar.addView(overlayIconBtn)
        topBar.addView(settingsBtn)
        root.addView(topBar)

        root.addView(View(this).apply {
            setBackgroundColor(HudPalette.Border)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        })

        // 2. Mode Switcher (Variant B: Диалог | Перевод | Оригинал) + More Menu
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val segmented = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedDrawable(HudPalette.NeutralTint, cornerRadiusDp = 12f)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(8) }
        }

        fun makeTab(label: String, mode: ScreenMode): TextView = TextView(this).apply {
            text = label
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(7), dp(6), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            isClickable = true
            setOnClickListener { setScreenMode(mode) }
        }

        tabDialogueBtn = makeTab("Диалог", ScreenMode.DIALOGUE)
        tabTranslationBtn = makeTab("Перевод", ScreenMode.TRANSLATION)
        tabOriginalBtn = makeTab("Оригинал", ScreenMode.ORIGINAL)
        segmented.addView(tabDialogueBtn)
        segmented.addView(tabTranslationBtn)
        segmented.addView(tabOriginalBtn)
        modeRow.addView(segmented)

        val moreBtn = TextView(this).apply {
            text = "•••"
            contentDescription = "Действия с диалогом"
            textSize = 14f
            setTextColor(HudPalette.Muted)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = roundedDrawable(HudPalette.Paper, HudPalette.Border, 1, 10f)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(36))
            isClickable = true
            setOnClickListener { showDialogueMoreMenu(it) }
        }
        modeRow.addView(moreBtn)
        root.addView(modeRow)

        // 3. Main Translation Feed (~75% of screen, RecyclerView without jitter)
        val feedContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        dialogueAdapter = DialogueAdapter(this)
        dialogueLayoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = false
        }
        dialogueRecycler = RecyclerView(this).apply {
            layoutManager = dialogueLayoutManager
            adapter = dialogueAdapter
            itemAnimator = null
            clipToPadding = false
            setPadding(dp(14), dp(4), dp(14), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        feedContainer.addView(dialogueRecycler)

        emptyPlaceholder = TextView(this).apply {
            text = "Нажмите «Старт», чтобы начать живой перевод речи (IT / EN → RU)."
            textSize = 15f
            setTextColor(HudPalette.Muted)
            gravity = Gravity.CENTER
            background = roundedDrawable(HudPalette.Paper, HudPalette.Border, 1, 18f)
            setPadding(dp(24), dp(28), dp(24), dp(28))
            setLineSpacing(dpF(4f), 1.25f)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                setMargins(dp(20), 0, dp(20), 0)
            }
        }
        feedContainer.addView(emptyPlaceholder)
        root.addView(feedContainer)

        // 4. Single-row Bottom Action Bar
        root.addView(View(this).apply {
            setBackgroundColor(HudPalette.Border)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        })

        val bottomDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(HudPalette.Paper)
            setPadding(dp(18), dp(10), dp(18), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Left: Mute toggle
        val muteCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(dp(74), LinearLayout.LayoutParams.WRAP_CONTENT)
            isClickable = true
            setOnClickListener { toggleMute() }
        }
        muteIconBtn = TextView(this).apply {
            text = "🔊"
            textSize = 18f
            gravity = Gravity.CENTER
            background = roundedDrawable(HudPalette.SoftGreenBtn, cornerRadiusDp = 99f)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        }
        muteLabelText = TextView(this).apply {
            text = "Звук вкл"
            textSize = 11f
            setTextColor(HudPalette.Muted)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        muteCol.addView(muteIconBtn)
        muteCol.addView(muteLabelText)
        bottomDock.addView(muteCol)

        bottomDock.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })

        // Center: Start / Stop pill with fixed-bounds mic bars
        mainCtaContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedDrawable(HudPalette.Forest, cornerRadiusDp = 28f)
            setPadding(dp(26), 0, dp(26), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(54)
            )
            minimumWidth = dp(156)
            isClickable = true
            setOnClickListener { onMainCtaClicked() }
        }

        mainCtaIndicator = View(this).apply {
            background = roundedDrawable(HudPalette.OnDark, cornerRadiusDp = 3f)
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).apply {
                marginEnd = dp(10)
            }
        }
        mainCtaContainer.addView(mainCtaIndicator)

        mainCtaLabel = TextView(this).apply {
            text = "Старт"
            textSize = 16f
            setTextColor(HudPalette.OnDark)
            setTypeface(null, Typeface.BOLD)
        }
        mainCtaContainer.addView(mainCtaLabel)

        micBarsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(16)
            ).apply { marginStart = dp(10) }
        }
        fun makeBar(): View = View(this).apply {
            background = roundedDrawable(0xD9FFFFFF.toInt(), cornerRadiusDp = 2f)
            layoutParams = LinearLayout.LayoutParams(dp(3), dp(4)).apply {
                marginEnd = dp(2)
            }
        }
        micBar1 = makeBar()
        micBar2 = makeBar()
        micBar3 = makeBar()
        micBarsContainer.addView(micBar1)
        micBarsContainer.addView(micBar2)
        micBarsContainer.addView(micBar3)
        mainCtaContainer.addView(micBarsContainer)
        bottomDock.addView(mainCtaContainer)

        bottomDock.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })

        // Right: AI Summary
        val summaryCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(dp(74), LinearLayout.LayoutParams.WRAP_CONTENT)
            isClickable = true
            setOnClickListener { openSummaryPicker() }
        }
        summaryCol.addView(TextView(this).apply {
            text = "📝"
            textSize = 18f
            gravity = Gravity.CENTER
            background = roundedDrawable(HudPalette.SoftGreenBtn, cornerRadiusDp = 99f)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        })
        summaryCol.addView(TextView(this).apply {
            text = "Конспект"
            textSize = 11f
            setTextColor(HudPalette.Muted)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })
        bottomDock.addView(summaryCol)

        root.addView(bottomDock)
        return root
    }

    // =========================================================
    // Main Interactions & State Updates
    // =========================================================

    private fun onMainCtaClicked() {
        if (PocketService.isServiceActive) {
            startService(Intent(this, PocketService::class.java).setAction(PocketService.ACTION_STOP_SERVICE))
            return
        }

        val key = getSavedApiKey()
        if (key.isEmpty()) {
            Toast.makeText(this, "Укажите Google AI Studio API Key", Toast.LENGTH_SHORT).show()
            showApiKeyDialog()
            return
        }

        if (!checkPermissions()) {
            requestPermissions()
            return
        }

        latestStatusText = "Подключение к Gemini Live..."
        restoreDialogueView()

        val intent = Intent(this, PocketService::class.java).apply {
            putExtra(PocketService.EXTRA_API_KEY, key)
            putExtra(PocketService.EXTRA_IS_MUTED, PocketService.isAudioMuted)
            putExtra(PocketService.EXTRA_MIC_SOURCE, currentMicSource.name)
            putExtra(PocketService.EXTRA_TRANSLATION_ENGINE, TranslationEngine.LIVE_WEBSOCKET.name)
        }
        ContextCompat.startForegroundService(this, intent)
        PocketService.isServiceActive = true
        updateAllUi()
    }

    private fun toggleMute() {
        val newMuted = !PocketService.isAudioMuted
        PocketService.isAudioMuted = newMuted
        getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putBoolean(keyAudioMuted, newMuted).apply()
        updateMuteUi()
        updateRouteSubtitle()
        Toast.makeText(
            this,
            if (newMuted) "Звук выключен (только текст)" else "Звук включён",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun setScreenMode(mode: ScreenMode) {
        currentMode = mode
        getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putString(keyScreenMode, mode.name).apply()
        dialogueAdapter.screenMode = mode
        updateTabStyles()
        scrollFeedToBottom(force = true)
    }

    private fun updateTabStyles() {
        val tabs = listOf(
            ScreenMode.DIALOGUE to tabDialogueBtn,
            ScreenMode.TRANSLATION to tabTranslationBtn,
            ScreenMode.ORIGINAL to tabOriginalBtn
        )
        for ((mode, btn) in tabs) {
            val active = mode == currentMode
            btn.background = if (active) roundedDrawable(HudPalette.Paper, cornerRadiusDp = 9f)
            else null
            btn.setTextColor(if (active) HudPalette.Forest else HudPalette.Muted)
        }
    }

    private fun updateAllUi() {
        updateMainCtaUi()
        updateMuteUi()
        updateOverlayIconUi()
        updateRouteSubtitle()
        updateTabStyles()
    }

    private fun updateMainCtaUi() {
        val active = PocketService.isServiceActive
        if (active) {
            mainCtaContainer.background = roundedDrawable(HudPalette.StopRed, cornerRadiusDp = 28f)
            mainCtaIndicator.visibility = View.VISIBLE
            mainCtaLabel.text = "Стоп"
            micBarsContainer.visibility = View.VISIBLE
            liveStatusDot.background = roundedDrawable(HudPalette.LiveDot, cornerRadiusDp = 99f)
        } else {
            mainCtaContainer.background = roundedDrawable(HudPalette.Forest, cornerRadiusDp = 28f)
            mainCtaIndicator.visibility = View.GONE
            mainCtaLabel.text = "Старт"
            micBarsContainer.visibility = View.GONE
            liveStatusDot.background = roundedDrawable(HudPalette.Muted, cornerRadiusDp = 99f)
        }
    }

    private fun updateMuteUi() {
        if (PocketService.isAudioMuted) {
            muteIconBtn.text = "🔇"
            muteIconBtn.background = roundedDrawable(HudPalette.ErrorTint, cornerRadiusDp = 99f)
            muteLabelText.text = "Без звука"
            muteLabelText.setTextColor(HudPalette.StopRed)
        } else {
            muteIconBtn.text = "🔊"
            muteIconBtn.background = roundedDrawable(HudPalette.SoftGreenBtn, cornerRadiusDp = 99f)
            muteLabelText.text = "Звук вкл"
            muteLabelText.setTextColor(HudPalette.Muted)
        }
    }

    private fun updateOverlayIconUi() {
        overlayIconBtn.background = if (FloatingWidgetService.isOverlayActive) {
            roundedDrawable(HudPalette.MintPill, cornerRadiusDp = 12f)
        } else {
            roundedDrawable(Color.TRANSPARENT, cornerRadiusDp = 12f)
        }
    }

    private fun resolveActiveOutputDeviceName(): String? {
        val selection = PocketService.selectedLiveOutput
        val manager = getSystemService(AudioManager::class.java) ?: return null
        val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty().filter { it.isSink }
        return when (selection.route) {
            LiveOutputRoute.SPEAKER -> null
            LiveOutputRoute.BLUETOOTH_MEDIA, LiveOutputRoute.USB -> {
                val matched = devices.firstOrNull { selection.route.supports(it.type) && it.liveRouteKey() == selection.deviceKey }
                    ?: devices.firstOrNull { selection.route.supports(it.type) }
                matched?.productName?.toString()
            }
            LiveOutputRoute.AUTOMATIC -> {
                devices.firstOrNull { LiveOutputRoute.AUTOMATIC.supports(it.type) }?.productName?.toString()
            }
        }
    }

    private fun updateRouteSubtitle() {
        val selection = PocketService.selectedLiveOutput
        val deviceName = resolveActiveOutputDeviceName()
        routeSubtitleText.text = formatRouteSubtitle(
            mic = currentMicSource,
            outputRoute = selection.route,
            outputDeviceName = deviceName,
            isMuted = PocketService.isAudioMuted
        )
    }

    private fun updateMicBars(ampPercent: Int) {
        if (!PocketService.isServiceActive) return
        val clamped = ampPercent.coerceIn(0, 100)
        val h1 = dp(4 + (clamped * 8 / 100))
        val h2 = dp(5 + (clamped * 11 / 100))
        val h3 = dp(4 + (clamped * 7 / 100))
        if (micBar1.layoutParams.height != h1) {
            micBar1.layoutParams = (micBar1.layoutParams as LinearLayout.LayoutParams).apply { height = h1 }
            micBar2.layoutParams = (micBar2.layoutParams as LinearLayout.LayoutParams).apply { height = h2 }
            micBar3.layoutParams = (micBar3.layoutParams as LinearLayout.LayoutParams).apply { height = h3 }
        }
    }

    private fun showDialogueMoreMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, "Копировать текст")
        menu.menu.add(0, 2, 1, "Поделиться диалогом")
        menu.menu.add(0, 3, 2, "Очистить экран")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> copyCurrentDialogue()
                2 -> shareDialogue()
                3 -> {
                    PocketService.clearDialogueTurns(this)
                    PocketService.clearSessionTexts()
                    restoreDialogueView()
                    Toast.makeText(this, "Диалог сохранён в историю и очищен", Toast.LENGTH_SHORT).show()
                }
            }
            true
        }
        menu.show()
    }

    private fun copyCurrentDialogue() {
        val turns = PocketService.getSessionDialogueTurns()
        if (turns.isEmpty()) {
            Toast.makeText(this, "История диалога пуста", Toast.LENGTH_SHORT).show()
            return
        }
        val textToCopy = when (currentMode) {
            ScreenMode.ORIGINAL -> turns.mapNotNull { it.italianText.takeIf(String::isNotBlank) }.joinToString("\n")
            ScreenMode.TRANSLATION -> DialogueHistoryManager.formatDialogueText(turns, includeOriginal = false)
            ScreenMode.DIALOGUE -> DialogueHistoryManager.formatDialogueText(turns, includeOriginal = true)
        }
        copyToClipboard("PocketHUD Dialogue", textToCopy.trim())
        Toast.makeText(this, "Текст скопирован", Toast.LENGTH_SHORT).show()
    }

    private fun openSummaryPicker() {
        AlertDialog.Builder(this)
            .setTitle("AI-Конспект")
            .setItems(arrayOf(
                "Текстовый конспект текущего диалога",
                "Суть по аудио (из записей Live)"
            )) { _, which ->
                if (which == 0) requestAiSummary() else showAudioRecordings()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun openSettingsSheet() {
        showSettingsSheet(
            context = this,
            cb = SettingsSheetCallbacks(
                currentMicSource = { currentMicSource },
                onSelectMic = { source -> setMicSource(source) },
                onBleDiagnostic = { startBleDiagnostic() },
                onBluetoothProbe = { startActivity(Intent(this, BluetoothSplitProbeActivity::class.java)) },
                currentOutputSummary = {
                    val sel = PocketService.selectedLiveOutput
                    val dev = resolveActiveOutputDeviceName()
                    shortOutputLabel(sel.route, dev, isMuted = false)
                },
                isMuted = { PocketService.isAudioMuted },
                onChooseOutputDevice = { chooseLiveOutput() },
                onToggleMuteOnly = { toggleMute() },
                currentApiKey = { getSavedApiKey() },
                onEditApiKey = { showApiKeyDialog() },
                onCopySummary = {
                    val summary = PocketService.getDiagnosticSummary()
                    copyToClipboard("PocketHUD Diagnostics", summary)
                    Toast.makeText(this, "Сводка скопирована в буфер обмена", Toast.LENGTH_SHORT).show()
                },
                onShareSessionLog = { shareLogFile(soundcore = false) },
                onShareBleLog = { shareLogFile(soundcore = true) },
                onZipCleanup = { promptZipCleanup() }
            )
        )
    }

    private fun getSavedApiKey(): String =
        getSharedPreferences(prefsName, Context.MODE_PRIVATE).getString(keyApiKey, "")?.trim().orEmpty()

    private fun showApiKeyDialog() {
        val input = EditText(this).apply {
            hint = "Введите Google AI Studio API Key"
            setText(getSavedApiKey())
            setTextColor(HudPalette.Ink)
            setHintTextColor(HudPalette.Muted)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            textSize = 14f
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Google AI Studio API Key")
            .setMessage("Ключ хранится локально на устройстве.")
            .setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                val newKey = input.text.toString().trim()
                getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
                    .putString(keyApiKey, newKey).apply()
                Toast.makeText(this, "API-ключ сохранён", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun chooseLiveOutput() {
        val active = PocketService.selectedLiveOutput
        val manager = getSystemService(AudioManager::class.java)
        val devices = manager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty().filter { it.isSink }
        val options = buildList {
            add("${LiveOutputRoute.AUTOMATIC.label} (только наушники)" to LiveOutputSelection())
            for (route in listOf(LiveOutputRoute.BLUETOOTH_MEDIA, LiveOutputRoute.USB)) {
                val candidates = devices.filter { route.supports(it.type) }
                for (device in candidates) {
                    add("${route.label} · ${device.productName}" to LiveOutputSelection(route, device.liveRouteKey()))
                }
                if (active.route == route && active.deviceKey != null &&
                    candidates.none { it.liveRouteKey() == active.deviceKey }) {
                    add("${route.label} · жду выбранное устройство" to active)
                }
                if (candidates.isEmpty()) add(route.label to LiveOutputSelection(route))
            }
            add(LiveOutputRoute.SPEAKER.label to LiveOutputSelection(LiveOutputRoute.SPEAKER))
        }
        AlertDialog.Builder(this)
            .setTitle("Вывод звука (Перевод)")
            .setSingleChoiceItems(
                options.map { it.first }.toTypedArray(),
                options.indexOfFirst { it.second == active }
            ) { dialog, index ->
                val selection = options[index].second
                selection.save(this)
                PocketService.selectedLiveOutput = selection
                if (PocketService.isAudioMuted) {
                    PocketService.isAudioMuted = false
                    getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
                        .putBoolean(keyAudioMuted, false).apply()
                }
                updateMuteUi()
                updateRouteSubtitle()
                dialog.dismiss()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun setMicSource(source: MicSource) {
        if (source == MicSource.SOUNDCORE_D3200 && !checkPermissions(source)) {
            requestPermissions(source, 102)
            return
        }
        currentMicSource = source
        if (PocketService.selectedMicSource == source && source.usesExternalAndroidInput) {
            PocketService.confirmLiveMicSelection(source)
        } else {
            PocketService.selectedMicSource = source
        }
        getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putString(keyMicSource, source.name).apply()
        updateRouteSubtitle()
        Toast.makeText(this, "Микрофон: ${shortMicLabel(source)}", Toast.LENGTH_SHORT).show()
    }

    // =========================================================
    // Service Callbacks & Smooth RecyclerView Updates
    // =========================================================

    private val serviceListener = object : PocketService.PocketServiceListener {
        override fun onStatusChanged(status: String) {
            runOnUiThread {
                latestStatusText = status
                if (status.contains("🔴")) {
                    liveStatusDot.background = roundedDrawable(HudPalette.StopRed, cornerRadiusDp = 99f)
                    routeSubtitleText.text = status.replace("🔴", "").trim()
                } else {
                    updateRouteSubtitle()
                }
                updateMainCtaUi()
            }
        }
    }

    private fun setupServiceCallbacks() {
        PocketService.addListener(serviceListener)
        PocketService.addDialogueListener(dialogueListener)

        PocketService.onTelemetryUpdated = { micAmp, chunks, responses ->
            runOnUiThread {
                latestTelemetryText = "🎙️ $micAmp% | 📦 $chunks | ⚡ $responses"
                updateMicBars(micAmp)
            }
        }

        PocketService.onMuteStateChanged = {
            runOnUiThread {
                updateMuteUi()
                updateRouteSubtitle()
            }
        }

        PocketService.onMicSourceChanged = { source ->
            runOnUiThread {
                currentMicSource = source
                getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
                    .putString(keyMicSource, source.name).apply()
                updateRouteSubtitle()
            }
        }
    }

    private fun onDialogueUpdated(turnIndex: Int, turn: DialogueTurn, isNew: Boolean) {
        runOnUiThread {
            val wasAtBottom = !dialogueRecycler.canScrollVertically(1) ||
                dialogueLayoutManager.findLastVisibleItemPosition() >= dialogueAdapter.itemCount - 2
            dialogueAdapter.upsertTurn(turnIndex, turn, isNew)
            emptyPlaceholder.visibility = if (dialogueAdapter.itemCount == 0) View.VISIBLE else View.GONE
            if (wasAtBottom) {
                scrollFeedToBottom(force = false)
            }
        }
    }

    private fun restoreDialogueView() {
        val turns = PocketService.getSessionDialogueTurns()
        dialogueAdapter.replaceAll(turns)
        emptyPlaceholder.visibility = if (turns.isEmpty()) View.VISIBLE else View.GONE
        if (turns.isNotEmpty()) {
            scrollFeedToBottom(force = true)
        }
    }

    private fun scrollFeedToBottom(force: Boolean) {
        val count = dialogueAdapter.itemCount
        if (count == 0) return
        if (force) {
            dialogueRecycler.post {
                val last = dialogueAdapter.itemCount - 1
                if (last >= 0) dialogueLayoutManager.scrollToPositionWithOffset(last, 0)
            }
            return
        }
        if (scrollPending) return
        scrollPending = true
        uiHandler.postDelayed({
            scrollPending = false
            val last = dialogueAdapter.itemCount - 1
            if (last >= 0) {
                dialogueLayoutManager.scrollToPositionWithOffset(last, -dp(500))
            }
        }, 80L)
    }

    // =========================================================
    // Overlay, History Hub, Recordings & AI Summaries
    // =========================================================

    private fun toggleFloatingOverlay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Предоставьте разрешение на отображение поверх других окон", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (FloatingWidgetService.isOverlayActive) {
            FloatingWidgetService.hideOverlay(this)
            Toast.makeText(this, "Плавающий оверлей скрыт", Toast.LENGTH_SHORT).show()
        } else {
            FloatingWidgetService.showOverlay(this)
            Toast.makeText(this, "Плавающий оверлей запущен", Toast.LENGTH_SHORT).show()
        }
        updateOverlayIconUi()
    }

    private fun showHistoryHubDialog() {
        AlertDialog.Builder(this)
            .setTitle("История и записи")
            .setItems(arrayOf(
                "💬 Сохранённые диалоги",
                "🎙 Аудиозаписи и конспекты Live",
                "📦 Экспорт разговоров (WAV / ZIP)"
            )) { _, which ->
                when (which) {
                    0 -> showSavedDialoguesDialog()
                    1 -> showAudioRecordings()
                    2 -> promptConversationExport()
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun shareLogFile(soundcore: Boolean = currentMicSource == MicSource.SOUNDCORE_D3200) {
        val logFile = if (soundcore) PocketService.getD3200LogFile(this) else PocketService.getLogFile(this)
        if (soundcore && (!logFile.isFile || logFile.length() == 0L)) {
            Toast.makeText(this, "Сначала запустите сеанс Soundcore Work", Toast.LENGTH_SHORT).show()
            return
        }
        if (!logFile.exists() || logFile.length() == 0L) {
            val summary = PocketService.getDiagnosticSummary()
            runCatching { logFile.writeText("=== POCKET HUD SESSION LOG ===\n$summary\n", Charsets.UTF_8) }
        } else {
            PocketService.currentInstance?.logEvent("EXPORT_LOG_CLICKED")
        }
        if (!logFile.exists() || logFile.length() == 0L) {
            Toast.makeText(this, "Файл лога пока пуст", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", logFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("PocketHUD Session Log", uri)
                putExtra(Intent.EXTRA_SUBJECT, "PocketHUD Session Log")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Поделиться логом PocketHUD"))
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка экспорта лога: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareDialogue(customTurns: List<DialogueTurn>? = null, customDate: String? = null) {
        val turns = customTurns ?: PocketService.getSessionDialogueTurns()
        if (turns.isEmpty()) {
            Toast.makeText(this, "История диалога пуста", Toast.LENGTH_SHORT).show()
            return
        }
        val includeOrig = currentMode != ScreenMode.TRANSLATION
        val textToShare = DialogueHistoryManager.formatDialogueText(turns, includeOrig, customDate)
        val textFile = DialogueHistoryManager.saveSessionTextFile(this, turns, customDate)
        try {
            val uri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", textFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, textToShare)
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("PocketHUD Dialogue", uri)
                putExtra(Intent.EXTRA_SUBJECT, if (customDate != null) "PocketHUD Диалог ($customDate)" else "PocketHUD Диалог")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Поделиться диалогом PocketHUD"))
        } catch (e: Exception) {
            runCatching {
                val textIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, textToShare)
                    putExtra(Intent.EXTRA_SUBJECT, "PocketHUD Диалог")
                }
                startActivity(Intent.createChooser(textIntent, "Поделиться диалогом PocketHUD"))
            }.onFailure {
                Toast.makeText(this, "Ошибка отправки диалога: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showAudioRecordings() {
        if (PocketService.isServiceActive) {
            Toast.makeText(this, "Остановите перевод перед прослушиванием записи", Toast.LENGTH_LONG).show()
            return
        }
        val files = AudioRecordingManager.getAllAudioRecords(this).filter(File::isFile)
        val audioNames = files.map { it.name }.toSet()
        val retainedSummaries = (AudioRecordingManager.getRecordsDir(this).listFiles().orEmpty().asSequence() +
            preparedConversationDir().walkTopDown())
            .filter { it.isFile && it.name.endsWith(".summary.md") }
            .mapNotNull { AudioSummaryManager.getInstance().loadSummary(it) }
            .filter { it.sourceFileName !in audioNames }
            .sortedByDescending { it.summaryFile.lastModified() }
            .toList()
        val unfinished = AudioRecordingManager.getRecordsDir(this).listFiles()?.count {
            it.name.endsWith(".part") || it.name.endsWith(".incomplete")
        } ?: 0
        if (files.isEmpty() && retainedSummaries.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Аудиозаписи")
                .setMessage("Готовых записей нет. Запись сохраняется автоматически после остановки перевода. Незавершённых файлов: $unfinished.")
                .setPositiveButton("Разговоры") { _, _ -> promptConversationExport() }
                .setNeutralButton("Очистить ZIP") { _, _ -> promptZipCleanup() }
                .setNegativeButton("Закрыть", null)
                .show()
            return
        }
        val actions = if (files.isEmpty()) emptyList() else listOf("Выбрать и отправить")
        val labels = (actions + retainedSummaries.map { "📝 Конспект: ${it.sourceFileName}\n${it.rangeFormatted}" } +
            files.map(::recordingLabel)).toTypedArray()
        AlertDialog.Builder(this).setTitle("Записи Live (неполных: $unfinished)")
            .setItems(labels) { _, index ->
                if (index < actions.size) {
                    showRecordingSelection(files, RecordingConversationExport.group(files))
                    return@setItems
                }
                val recordingIndex = index - actions.size
                if (recordingIndex < retainedSummaries.size) {
                    val summary = retainedSummaries[recordingIndex]
                    val content = summary.summaryMarkdown +
                        (summary.cleanupWarning?.let { "\n\n[Предупреждение: $it]" } ?: "")
                    showAiSummaryDialog(content, "AI-Конспект (${summary.rangeFormatted})")
                    return@setItems
                }
                val file = files[recordingIndex - retainedSummaries.size]
                AlertDialog.Builder(this).setTitle(RecordingConversationExport.displayName(file))
                    .setItems(arrayOf("Прослушать", "Суть по аудио", "Сохранённые конспекты", "Поделиться аудио")) { _, action ->
                        when (action) {
                            0 -> playRecording(file)
                            1 -> promptAudioSummary(file)
                            2 -> showSavedSummariesDialog(file)
                            3 -> shareAudioRecordings(listOf(file))
                        }
                    }.show()
            }
            .setPositiveButton("Разговоры") { _, _ -> promptConversationExport() }
            .setNeutralButton("Очистить ZIP") { _, _ -> promptZipCleanup() }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun playRecording(file: File) {
        recordingPlayer?.release()
        val player = MediaPlayer()
        recordingPlayer = player
        val dialog = AlertDialog.Builder(this).setTitle("Прослушивание")
            .setMessage(RecordingConversationExport.displayName(file))
            .setPositiveButton("Стоп", null).create()
        dialog.setOnDismissListener {
            if (recordingPlayer === player) recordingPlayer = null
            player.release()
        }
        player.setOnPreparedListener { if (dialog.isShowing) it.start() }
        player.setOnCompletionListener { dialog.dismiss() }
        player.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "Не удалось воспроизвести запись", Toast.LENGTH_LONG).show()
            dialog.dismiss()
            true
        }
        dialog.show()
        try {
            player.setDataSource(file.absolutePath)
            player.prepareAsync()
        } catch (e: Exception) {
            Log.e("PocketHUD", "Audio playback failed", e)
            dialog.dismiss()
        }
    }

    private fun recordingLabel(file: File): String =
        "${RecordingConversationExport.displayName(file)}\n${file.length() / 1024} КБ"

    private fun showRecordingSelection(files: List<File>, conversations: List<RecordingConversationExport.Conversation>) {
        val labels = conversations.map { "Разговор\n${it.label}" } +
            files.map { "Запись\n${recordingLabel(it)}" }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Разговоры и записи")
            .setMultiChoiceItems(labels.toTypedArray(), null) { popup, _, _ ->
                updateRecordingSelectionButtons(popup as AlertDialog, labels.size)
            }
            .setPositiveButton("Отправить", null)
            .setNeutralButton("Все", null)
            .setNegativeButton("Отмена", null)
            .create()
        dialog.show()

        val list = dialog.listView
        val send = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val selectAll = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        selectAll.setOnClickListener {
            val select = list.checkedItemCount != labels.size
            labels.indices.forEach { list.setItemChecked(it, select) }
            updateRecordingSelectionButtons(dialog, labels.size)
        }
        send.setOnClickListener {
            val selectedConversations = conversations.filterIndexed { index, _ -> list.isItemChecked(index) }
            val selectedFiles = files.filterIndexed { index, _ -> list.isItemChecked(conversations.size + index) }
            val started = if (selectedConversations.isEmpty()) {
                selectedFiles.isNotEmpty() && shareAudioRecordings(selectedFiles)
            } else {
                prepareConversationAudio(
                    prepare = { selectedConversations.map(::prepareConversationFile) + selectedFiles },
                    onReady = { shareAudioRecordings(it.distinct()) }
                )
            }
            if (started) dialog.dismiss()
        }
        updateRecordingSelectionButtons(dialog, labels.size)
    }

    private fun updateRecordingSelectionButtons(dialog: AlertDialog, itemCount: Int) {
        val count = dialog.listView.checkedItemCount
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = count > 0
            text = if (count == 0) "Отправить" else "Отправить ($count)"
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).text = if (count == itemCount) "Снять все" else "Все"
    }

    private fun shareAudioRecordings(files: List<File>): Boolean {
        if (files.any { !it.isFile || !it.canRead() }) {
            Toast.makeText(this, "Часть записей недоступна. Обновите список.", Toast.LENGTH_LONG).show()
            return false
        }
        try {
            val names = files.map { RecordingConversationExport.displayName(it) }
            val streams = ArrayList(files.zip(names).map { (file, name) ->
                FileProvider.getUriForFile(this, "$packageName.fileprovider", file, name)
            })
            val mimeTypes = files.map {
                when (it.extension.lowercase(Locale.ROOT)) {
                    "wav" -> "audio/wav"
                    "zip" -> "application/zip"
                    else -> "audio/mp4"
                }
            }
            val share = Intent(if (streams.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
                type = mimeTypes.distinct().singleOrNull() ?: "audio/*"
                if (streams.size == 1) {
                    putExtra(Intent.EXTRA_STREAM, streams.first())
                    putExtra(Intent.EXTRA_SUBJECT, names.first())
                } else {
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams)
                }
                clipData = ClipData.newRawUri(names.first(), streams.first()).apply {
                    streams.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "Поделиться аудиозаписями"))
            return true
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "Нет приложения для отправки аудио.", Toast.LENGTH_LONG).show()
        } catch (e: IllegalArgumentException) {
            Log.w("PocketHUD", "Could not prepare recording attachments", e)
            Toast.makeText(this, "Не удалось подготовить аудио к отправке.", Toast.LENGTH_LONG).show()
        }
        return false
    }

    private fun promptConversationExport() {
        val files = AudioRecordingManager.getAllAudioRecords(this).filter(File::isFile)
        val conversations = RecordingConversationExport.group(files)
        if (conversations.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Разговоры")
                .setMessage("Нет готовых записей разговоров для экспорта.")
                .setPositiveButton("Закрыть", null)
                .setNeutralButton("Очистить ZIP") { _, _ -> promptZipCleanup() }
                .show()
            return
        }
        val labels = listOf("Выбрать и отправить") + conversations.map { it.label }
        AlertDialog.Builder(this)
            .setTitle("Разговоры")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) showRecordingSelection(files, conversations)
                else promptConversationAction(conversations[which - 1])
            }
            .setNeutralButton("Очистить ZIP") { _, _ -> promptZipCleanup() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun promptConversationAction(conversation: RecordingConversationExport.Conversation) {
        val isWav = conversation.files.all { it.extension.equals("wav", ignoreCase = true) }
        val actions = if (isWav) {
            arrayOf("Поделиться одним WAV", "Конспект всего разговора", "Сохранённые конспекты", "Выгрузить ZIP", "Удалить аудио разговора")
        } else {
            arrayOf("Поделиться аудио", "Выгрузить ZIP", "Удалить аудио разговора")
        }
        AlertDialog.Builder(this)
            .setTitle(conversation.label)
            .setItems(actions) { _, which ->
                if (which == actions.lastIndex) {
                    confirmDeleteConversationAudio(conversation)
                } else if (which == actions.lastIndex - 1) {
                    prepareConversationAudio(
                        prepare = { RecordingConversationExport.writeZip(conversation, File(filesDir, "conversation_exports")) },
                        onReady = { shareAudioRecordings(listOf(it)) }
                    )
                } else {
                    prepareConversationAudio(prepare = { prepareConversationFile(conversation) }) { file ->
                        when (which) {
                            0 -> shareAudioRecordings(listOf(file))
                            1 -> promptAudioSummary(file)
                            2 -> showSavedSummariesDialog(file)
                        }
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun canPerformCleanupOperation(): Pair<Boolean, String?> {
        if (PocketService.isServiceActive) return false to "Остановите перевод перед удалением файлов."
        if (conversationExportProgressDialog?.isShowing == true || conversationExportThread?.isAlive == true) {
            return false to "Выполняется экспорт разговора. Дождитесь завершения."
        }
        if (audioSummaryProgressDialog?.isShowing == true || AudioSummaryManager.getInstanceOrNull()?.isGenerating() == true) {
            return false to "Выполняется генерация конспекта аудио."
        }
        return true to null
    }

    private fun confirmDeleteConversationAudio(conversation: RecordingConversationExport.Conversation) {
        val (canStart, initialReason) = canPerformCleanupOperation()
        if (!canStart) {
            Toast.makeText(this, initialReason, Toast.LENGTH_LONG).show()
            return
        }
        val recordsDir = AudioRecordingManager.getRecordsDir(this)
        val plan = runCatching { RecordingCleanup.planConversationAudioCleanup(conversation, recordsDir) }.getOrElse {
            Toast.makeText(this, "Ошибка плана удаления: ${it.message}", Toast.LENGTH_LONG).show()
            return
        }
        if (plan.fileCount == 0) {
            AlertDialog.Builder(this).setTitle("Удаление аудио").setMessage("Файлы аудио отсутствуют.")
                .setPositiveButton("Закрыть", null).show()
            return
        }
        val sizeFormatted = RecordingCleanup.formatBytes(plan.totalBytes)
        AlertDialog.Builder(this)
            .setTitle("Удаление аудио разговора")
            .setMessage("Разговор: ${conversation.label}\nФайлов: ${plan.fileCount}\nОбъём: $sizeFormatted\n\nАудио будет удалено без восстановления. Конспекты останутся.")
            .setPositiveButton("Удалить") { _, _ ->
                val (allowed, reason) = canPerformCleanupOperation()
                if (!allowed) {
                    Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val result = RecordingCleanup.executePlan(plan, recordsDir)
                val freedFormatted = RecordingCleanup.formatBytes(result.bytesFreed)
                if (result.isSuccess) {
                    RecordingConversationExport.preparedWavDirectory(preparedConversationDir(), conversation)
                        .walkBottomUp().filter { it.isFile && it.extension == "wav" }.forEach { it.delete() }
                    Toast.makeText(this, "Удалено файлов: ${result.deleted}, освобождено $freedFormatted", Toast.LENGTH_LONG).show()
                    showAudioRecordings()
                } else {
                    AlertDialog.Builder(this).setTitle("Частичный сбой удаления")
                        .setMessage("Удалено: ${result.deleted}, сбоев: ${result.failed}, освобождено: $freedFormatted")
                        .setPositiveButton("Закрыть", null).show()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun promptZipCleanup() {
        val (canStart, initialReason) = canPerformCleanupOperation()
        if (!canStart) {
            Toast.makeText(this, initialReason, Toast.LENGTH_LONG).show()
            return
        }
        val exportsDir = File(filesDir, "conversation_exports")
        val plan = runCatching { RecordingCleanup.planExportZipCleanup(exportsDir) }.getOrElse {
            Toast.makeText(this, "Ошибка проверки ZIP: ${it.message}", Toast.LENGTH_LONG).show()
            return
        }
        if (plan.fileCount == 0) {
            AlertDialog.Builder(this).setTitle("Очистить ZIP").setMessage("ZIP-архивов не найдено.")
                .setPositiveButton("Закрыть", null).show()
            return
        }
        val sizeFormatted = RecordingCleanup.formatBytes(plan.totalBytes)
        AlertDialog.Builder(this)
            .setTitle("Очистить ZIP экспорта")
            .setMessage("Найдено архивов: ${plan.fileCount} ($sizeFormatted). Аудиозаписи и конспекты останутся.")
            .setPositiveButton("Очистить") { _, _ ->
                val result = RecordingCleanup.executePlan(plan, exportsDir)
                val freed = RecordingCleanup.formatBytes(result.bytesFreed)
                Toast.makeText(this, "Удалено архивов: ${result.deleted}, освобождено $freed", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun preparedConversationDir(): File = File(filesDir, "conversation_audio")

    private fun prepareConversationFile(conversation: RecordingConversationExport.Conversation): File {
        val single = conversation.files.singleOrNull()
        if (single != null && single.extension.equals("m4a", ignoreCase = true)) return single
        return RecordingConversationExport.prepareWav(conversation, preparedConversationDir())
    }

    private fun <T> prepareConversationAudio(prepare: () -> T, onReady: (T) -> Unit): Boolean {
        if (conversationExportProgressDialog?.isShowing == true) {
            Toast.makeText(this, "Экспорт уже выполняется...", Toast.LENGTH_SHORT).show()
            return false
        }
        val reqId = ++activeConversationExportReqId
        val progressDialog = AlertDialog.Builder(this).apply {
            setTitle("Подготовка разговора")
            setMessage("Подготавливаю файлы разговора…")
            setCancelable(false)
            setNegativeButton("Отмена") { _, _ ->
                activeConversationExportReqId++
                conversationExportThread?.interrupt()
                conversationExportThread = null
                conversationExportProgressDialog?.dismiss()
                conversationExportProgressDialog = null
            }
        }.create()
        conversationExportProgressDialog = progressDialog
        progressDialog.show()

        val activityRef = WeakReference(this)
        conversationExportThread = Thread({
            try {
                val prepared = prepare()
                activityRef.get()?.runOnUiThread {
                    if (isFinishing || isDestroyed || activeConversationExportReqId != reqId) return@runOnUiThread
                    conversationExportThread = null
                    conversationExportProgressDialog?.dismiss()
                    conversationExportProgressDialog = null
                    onReady(prepared)
                }
            } catch (e: Exception) {
                activityRef.get()?.runOnUiThread {
                    if (isFinishing || isDestroyed || activeConversationExportReqId != reqId) return@runOnUiThread
                    conversationExportThread = null
                    conversationExportProgressDialog?.dismiss()
                    conversationExportProgressDialog = null
                    AlertDialog.Builder(this)
                        .setTitle("Не удалось подготовить аудио")
                        .setMessage(e.message ?: "Ошибка сборки разговора")
                        .setPositiveButton("Закрыть", null)
                        .show()
                }
            }
        }, "PocketHUD-prepare-conversation").also { it.start() }
        return true
    }

    private fun promptAudioSummary(file: File) {
        if (file.extension.equals("m4a", ignoreCase = true)) {
            AlertDialog.Builder(this).setTitle("Суть по аудио")
                .setMessage("Суть пока доступна для WAV Live.")
                .setPositiveButton("Понятно", null).show()
            return
        }
        val wavInfo = runCatching { WavAudioClip.parseHeader(file) }.getOrElse {
            AlertDialog.Builder(this).setTitle("Ошибка файла")
                .setMessage("Не удалось разобрать WAV: ${it.message}")
                .setPositiveButton("Закрыть", null).show()
            return
        }
        val durationFormatted = WavAudioClip.formatSecondsToTime(wavInfo.durationSeconds)
        lateinit var startInput: EditText
        lateinit var endInput: EditText
        lateinit var intervalRadio: RadioButton

        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            addView(TextView(context).apply {
                text = "Длительность: $durationFormatted (${String.format(Locale.US, "%.1f", wavInfo.durationSeconds)} с)"
                textSize = 14f
                setTextColor(HudPalette.Ink)
            })
            val radioGroup = RadioGroup(context).apply { orientation = LinearLayout.VERTICAL }
            val wholeRadio = RadioButton(context).apply {
                id = View.generateViewId()
                text = "Вся запись ($durationFormatted)"
                isChecked = true
            }
            intervalRadio = RadioButton(context).apply {
                id = View.generateViewId()
                text = "Интервал"
            }
            radioGroup.addView(wholeRadio)
            radioGroup.addView(intervalRadio)
            addView(radioGroup)

            val rangeRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = View.GONE
            }
            rangeRow.addView(TextView(context).apply { text = "От: " })
            startInput = EditText(context).apply {
                setText("00:00.0")
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            rangeRow.addView(startInput)
            rangeRow.addView(TextView(context).apply { text = " До: " })
            endInput = EditText(context).apply {
                setText(durationFormatted)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            rangeRow.addView(endInput)
            addView(rangeRow)

            radioGroup.setOnCheckedChangeListener { _, checkedId ->
                rangeRow.visibility = if (checkedId == intervalRadio.id) View.VISIBLE else View.GONE
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Суть по аудио (${RecordingConversationExport.displayName(file)})")
            .setView(dialogView)
            .setPositiveButton("Сформировать", null)
            .setNegativeButton("Отмена", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val apiKey = getSavedApiKey()
                if (apiKey.isEmpty()) {
                    Toast.makeText(this, "Укажите API-ключ Gemini в настройках", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val startSec: Double
                val endSec: Double
                if (intervalRadio.isChecked) {
                    startSec = runCatching { WavAudioClip.parseTimeToSeconds(startInput.text.toString()) }.getOrElse {
                        Toast.makeText(this, "Неверное время начала", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    endSec = runCatching { WavAudioClip.parseTimeToSeconds(endInput.text.toString()) }.getOrElse {
                        Toast.makeText(this, "Неверное время окончания", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    if (startSec < 0.0 || endSec <= startSec || endSec > wavInfo.durationSeconds + 0.001) {
                        Toast.makeText(this, "Неверный диапазон времени", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                } else {
                    startSec = 0.0
                    endSec = wavInfo.durationSeconds
                }
                dialog.dismiss()

                val reqId = ++activeAudioSummaryReqId
                val progressDialog = AlertDialog.Builder(this).apply {
                    setTitle("Суть по аудио")
                    setMessage("Подготовка аудио...")
                    setCancelable(false)
                    setNegativeButton("Отмена") { _, _ ->
                        activeAudioSummaryReqId++
                        audioSummaryProgressDialog?.dismiss()
                        audioSummaryProgressDialog = null
                        AudioSummaryManager.getInstanceOrNull()?.cancelCurrent()
                    }
                }.create()
                audioSummaryProgressDialog = progressDialog
                progressDialog.show()

                val activityRef = WeakReference(this)
                AudioSummaryManager.getInstance().requestSummary(
                    wavFile = file,
                    startSeconds = startSec,
                    endSeconds = endSec,
                    apiKey = apiKey,
                    onStart = {},
                    onProgress = { status ->
                        activityRef.get()?.runOnUiThread {
                            if (!isFinishing && !isDestroyed && activeAudioSummaryReqId == reqId) {
                                audioSummaryProgressDialog?.setMessage(status)
                            }
                        }
                    },
                    onSuccess = { saved ->
                        activityRef.get()?.runOnUiThread {
                            if (isFinishing || isDestroyed || activeAudioSummaryReqId != reqId) return@runOnUiThread
                            audioSummaryProgressDialog?.dismiss()
                            audioSummaryProgressDialog = null
                            val content = saved.summaryMarkdown + (saved.cleanupWarning?.let { "\n\n[Предупреждение: $it]" } ?: "")
                            showAiSummaryDialog(content, "AI-Конспект (${saved.rangeFormatted})")
                        }
                    },
                    onError = { err ->
                        activityRef.get()?.runOnUiThread {
                            if (isFinishing || isDestroyed || activeAudioSummaryReqId != reqId) return@runOnUiThread
                            audioSummaryProgressDialog?.dismiss()
                            audioSummaryProgressDialog = null
                            AlertDialog.Builder(this).setTitle("Ошибка формирования сути")
                                .setMessage(err).setPositiveButton("Закрыть", null).show()
                        }
                    }
                )
            }
        }
        dialog.show()
    }

    private fun showSavedSummariesDialog(file: File) {
        val summaries = AudioSummaryManager.getInstance().getSavedSummaries(file)
        if (summaries.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Сохранённые конспекты")
                .setMessage("Для записи ${file.name} пока нет конспектов.")
                .setPositiveButton("Закрыть", null).show()
            return
        }
        val items = summaries.map { "${it.rangeFormatted}\n${it.createdAt} [${it.model}]" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Конспекты: ${file.name}")
            .setItems(items) { _, idx ->
                val s = summaries[idx]
                val content = s.summaryMarkdown + (s.cleanupWarning?.let { "\n\n[Предупреждение: $it]" } ?: "")
                showAiSummaryDialog(content, "AI-Конспект (${s.rangeFormatted})")
            }
            .setNegativeButton("Закрыть", null).show()
    }

    private fun requestAiSummary(
        sourceTurns: List<DialogueTurn> = PocketService.getSessionDialogueTurns(),
        savedAt: Long? = null
    ) {
        val turns = sourceTurns.filter { it.italianText.isNotBlank() || it.russianText.isNotBlank() }
        if (turns.isEmpty()) {
            Toast.makeText(this, "В текущем диалоге нет реплик", Toast.LENGTH_SHORT).show()
            return
        }
        val apiKey = getSavedApiKey()
        if (apiKey.isBlank()) {
            Toast.makeText(this, "Укажите API-ключ Gemini в настройках", Toast.LENGTH_LONG).show()
            return
        }
        if (textSummaryCall != null) return
        val requestId = ++textSummaryRequestId
        val progress = AlertDialog.Builder(this)
            .setTitle("Текстовый конспект")
            .setMessage("Gemini обрабатывает диалог…")
            .setCancelable(false)
            .setNegativeButton("Отмена") { _, _ ->
                textSummaryRequestId++
                textSummaryCall?.cancel()
                textSummaryCall = null
                textSummaryDialog = null
            }
            .show()
        textSummaryDialog = progress
        val dialogue = DialogueHistoryManager.formatDialogueText(turns, includeOriginal = true)
        textSummaryCall = textSummaryApi.requestTextSummary(dialogue, apiKey) { result ->
            runOnUiThread {
                if (isFinishing || isDestroyed || requestId != textSummaryRequestId) return@runOnUiThread
                textSummaryCall = null
                textSummaryDialog = null
                progress.dismiss()
                when (result) {
                    is AudioSummaryResult.Success -> {
                        DialogueHistoryManager.saveSessionSummary(this, result.summaryMarkdown, savedAt ?: turns.first().timestamp)
                        showAiSummaryDialog(result.summaryMarkdown, "Текстовый конспект диалога")
                    }
                    is AudioSummaryResult.Error -> AlertDialog.Builder(this)
                        .setTitle("Ошибка конспекта")
                        .setMessage(result.userMessage)
                        .setPositiveButton("Закрыть", null)
                        .show()
                }
            }
        }
    }

    private fun showAiSummaryDialog(summaryMarkdown: String, titleText: String? = null) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(HudPalette.Paper, HudPalette.Border, 1, 18f)
            setPadding(dp(20), dp(20), dp(20), dp(16))

            addView(TextView(context).apply {
                text = titleText ?: "AI-Конспект встречи"
                textSize = 16.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(HudPalette.Forest)
            })

            val sv = ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(360))
                    .apply { setMargins(0, dp(12), 0, dp(12)) }
            }
            sv.addView(TextView(context).apply {
                text = summaryMarkdown
                textSize = 13.5f
                setTextColor(HudPalette.Ink)
                setLineSpacing(dpF(3f), 1.15f)
                setTextIsSelectable(true)
            })
            addView(sv)

            val btnBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            btnBar.addView(Button(context).apply {
                text = "Копировать"
                textSize = 12f
                setTextColor(HudPalette.OnDark)
                background = roundedDrawable(HudPalette.Forest, cornerRadiusDp = 10f)
                setOnClickListener {
                    copyToClipboard("PocketHUD AI Summary", summaryMarkdown)
                    Toast.makeText(context, "Конспект скопирован", Toast.LENGTH_SHORT).show()
                }
            })
            btnBar.addView(Button(context).apply {
                text = "Отправить"
                textSize = 12f
                setTextColor(HudPalette.OnDark)
                background = roundedDrawable(HudPalette.Forest, cornerRadiusDp = 10f)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(8) }
                setOnClickListener {
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        putExtra(Intent.EXTRA_TEXT, summaryMarkdown)
                        type = "text/plain"
                    }
                    startActivity(Intent.createChooser(sendIntent, "Поделиться AI-конспектом"))
                }
            })
            btnBar.addView(Button(context).apply {
                text = "Закрыть"
                textSize = 12f
                setTextColor(HudPalette.Muted)
                background = roundedDrawable(HudPalette.NeutralTint, cornerRadiusDp = 10f)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(8) }
                setOnClickListener { dialog.dismiss() }
            })
            addView(btnBar)
        })
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun showSavedDialoguesDialog() {
        val sessions = DialogueHistoryManager.listSavedSessions(this)
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(HudPalette.Paper, HudPalette.Border, 1, 18f)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(12) }
        }
        header.addView(TextView(this).apply {
            text = "Сохранённые диалоги (${sessions.size})"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(HudPalette.Forest)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        DialogueHistoryManager.loadLatestSummary(this)?.let { latest ->
            header.addView(TextView(this).apply {
                text = "Конспект"
                textSize = 11.5f
                setTextColor(HudPalette.Forest)
                background = roundedDrawable(HudPalette.MintPill, cornerRadiusDp = 8f)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = dp(8) }
                isClickable = true
                setOnClickListener { showAiSummaryDialog(latest.first, "AI-Конспект диалога") }
            })
        }
        header.addView(TextView(this).apply {
            text = "✕"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(HudPalette.Muted)
            setPadding(dp(8), dp(4), dp(4), dp(4))
            isClickable = true
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        if (sessions.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "Нет сохранённых диалогов.\nОни сохраняются автоматически при остановке или очистке."
                textSize = 13f
                setTextColor(HudPalette.Muted)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(24), dp(12), dp(24))
            })
        } else {
            val scroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(420))
            }
            val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            for (session in sessions) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedDrawable(HudPalette.Canvas, HudPalette.Border, 1, 14f)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                        .apply { bottomMargin = dp(8) }
                }
                val meta = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                meta.addView(TextView(this).apply {
                    text = session.formattedDate
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(HudPalette.Forest)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                meta.addView(TextView(this).apply {
                    text = "${session.turnCount} реплик"
                    textSize = 10.5f
                    setTextColor(HudPalette.Forest)
                    background = roundedDrawable(HudPalette.MintPill, cornerRadiusDp = 8f)
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                })
                card.addView(meta)

                card.addView(TextView(this).apply {
                    text = session.preview
                    textSize = 12f
                    setTextColor(HudPalette.OrigInk)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                        .apply { setMargins(0, dp(4), 0, dp(8)) }
                })

                val actions = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                fun chip(label: String, bg: Int = HudPalette.SoftGreenBtn, fg: Int = HudPalette.Forest, onClick: () -> Unit): TextView =
                    TextView(this).apply {
                        text = label
                        textSize = 11f
                        setTextColor(fg)
                        setTypeface(null, Typeface.BOLD)
                        background = roundedDrawable(bg, cornerRadiusDp = 8f)
                        setPadding(dp(8), dp(5), dp(8), dp(5))
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                            .apply { marginStart = dp(6) }
                        isClickable = true
                        setOnClickListener { onClick() }
                    }
                actions.addView(chip("Открыть") {
                    val turns = DialogueHistoryManager.loadSessionTurns(session.file)
                    if (turns.isNotEmpty()) {
                        PocketService.restoreDialogueTurns(turns)
                        DialogueHistoryManager.saveCurrentSessionCache(this, turns)
                        restoreDialogueView()
                        dialog.dismiss()
                    }
                })
                actions.addView(chip("Конспект") {
                    dialog.dismiss()
                    requestAiSummary(DialogueHistoryManager.loadSessionTurns(session.file), session.timestamp)
                })
                actions.addView(chip("📤") {
                    val turns = DialogueHistoryManager.loadSessionTurns(session.file)
                    if (turns.isNotEmpty()) shareDialogue(turns, session.formattedDate)
                })
                actions.addView(chip("✕", HudPalette.ErrorTint, HudPalette.StopRed) {
                    DialogueHistoryManager.deleteSession(session.file)
                    dialog.dismiss()
                    showSavedDialoguesDialog()
                })
                card.addView(actions)
                listContainer.addView(card)
            }
            scroll.addView(listContainer)
            root.addView(scroll)
        }

        dialog.setContentView(root)
        dialog.window?.let { w ->
            w.setLayout((resources.displayMetrics.widthPixels * 0.92).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.show()
    }

    // =========================================================
    // Permissions & BLE Diagnostic
    // =========================================================

    private fun missingPermissions(source: MicSource): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            if (source == MicSource.SOUNDCORE_D3200) add(Manifest.permission.BLUETOOTH_SCAN)
        } else if (source == MicSource.SOUNDCORE_D3200) {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }

    private fun checkPermissions(source: MicSource = currentMicSource): Boolean = missingPermissions(source).isEmpty()

    private fun requestPermissions(source: MicSource = currentMicSource, requestCode: Int = 101) {
        ActivityCompat.requestPermissions(this, missingPermissions(source).toTypedArray(), requestCode)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            102 -> if (checkPermissions(MicSource.SOUNDCORE_D3200)) setMicSource(MicSource.SOUNDCORE_D3200)
            else Toast.makeText(this, "Для Soundcore Work нужен доступ к Bluetooth и микрофону", Toast.LENGTH_LONG).show()
            103 -> if (checkPermissions(MicSource.SOUNDCORE_D3200)) startBleDiagnostic()
            101 -> if (checkPermissions()) Toast.makeText(this, "Разрешения получены! Нажмите «Старт»", Toast.LENGTH_SHORT).show()
            else Toast.makeText(this, "Требуются разрешения на запись звука", Toast.LENGTH_LONG).show()
        }
    }

    private fun startBleDiagnostic() {
        if (PocketService.isServiceActive || bleDiagnostic != null) {
            Toast.makeText(this, "Остановите текущий сеанс перед диагностикой", Toast.LENGTH_SHORT).show()
            return
        }
        if (!checkPermissions(MicSource.SOUNDCORE_D3200)) {
            requestPermissions(MicSource.SOUNDCORE_D3200, 103)
            return
        }
        val log = PocketService.getD3200LogFile(this)
        val dialog = AlertDialog.Builder(this).setTitle("Диагностика Soundcore BLE")
            .setMessage("Поиск устройства…")
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Лог") { _, _ -> shareLogFile(soundcore = true) }
            .show()
        val input = D3200BleInput(applicationContext, { status ->
            runOnUiThread { if (dialog.isShowing) dialog.setMessage(status) }
        }, { false }, {
            runOnUiThread { bleDiagnostic = null }
        }, { event ->
            runCatching { log.appendText("[${java.time.Instant.now()}] $event\n", Charsets.UTF_8) }
        }, diagnosticOnly = true)
        bleDiagnostic = input
        dialog.setOnDismissListener { input.stop() }
        input.start()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        bleDiagnostic?.stop()
        textSummaryRequestId++
        textSummaryCall?.cancel()
        textSummaryCall = null
        textSummaryDialog?.dismiss()
        recordingPlayer?.release()
        audioSummaryProgressDialog?.dismiss()
        conversationExportProgressDialog?.dismiss()
        activeConversationExportReqId++
        conversationExportThread?.interrupt()
        AudioSummaryManager.getInstanceOrNull()?.cancelCurrent()
        PocketService.removeListener(serviceListener)
        PocketService.removeDialogueListener(dialogueListener)
        PocketService.onTelemetryUpdated = null
        PocketService.onMuteStateChanged = null
        PocketService.onMicSourceChanged = null
        super.onDestroy()
    }
}
