package com.aleksandr.pockethud

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import androidx.core.content.ContextCompat

/** Shell-only entry point packaged with the debug variant. */
class LiveAudioBenchmarkActivity : Activity() {
    private lateinit var status: TextView
    private var startPending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { text = "Pocket HUD Live audio benchmark" }
        setContentView(status)
        startPending = savedInstanceState == null
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        startPending = true
    }

    override fun onPostResume() {
        super.onPostResume()
        if (!startPending) return
        startPending = false
        val runId = intent.getStringExtra("id")
        val mode = intent.getStringExtra("mode") ?: "wav"
        if (mode == "stop") {
            runId?.let(PocketService::stopLiveBenchmark)
            finish()
            return
        }
        if (PocketService.isServiceActive) {
            reject("service_already_running", runId)
            return
        }
        val apiKey = getSharedPreferences("pocket_hud_prefs", MODE_PRIVATE)
            .getString("api_key", "").orEmpty().trim()
        if (apiKey.isEmpty()) {
            reject("missing_api_key", runId)
            return
        }
        val mic = if (mode == "microphone") intent.getStringExtra("mic") ?: "SOUNDCORE_SCO" else "SMARTPHONE"
        val command = Intent(this, PocketService::class.java).apply {
            putExtra(PocketService.EXTRA_API_KEY, apiKey)
            putExtra(PocketService.EXTRA_TRANSLATION_ENGINE, TranslationEngine.LIVE_WEBSOCKET.name)
            putExtra(PocketService.EXTRA_MIC_SOURCE, mic)
            putExtra(PocketService.EXTRA_IS_MUTED, false)
            putExtra(LiveAudioBenchmark.EXTRA_RUN_ID, runId.orEmpty())
            putExtra("mode", mode)
            putExtra("chunk_ms", intent.getIntExtra("chunk_ms", 100))
            putExtra("tail_ms", intent.getIntExtra("tail_ms", 8000))
            putExtra("playback_ms", intent.getIntExtra("playback_ms", 0))
            putExtra("profile", intent.getStringExtra("profile") ?: "baseline")
            putExtra("effects", intent.getStringExtra("effects") ?: "stock")
            putExtra("source", intent.getStringExtra("source") ?: "stock")
        }
        try {
            ContextCompat.startForegroundService(this, command)
            status.text = "Pocket HUD Live audio benchmark is running. Results are available through ADB."
        } catch (error: RuntimeException) {
            reject(error.javaClass.simpleName, runId)
        }
    }

    private fun reject(reason: String, runId: String?) {
        val id = runId?.takeIf(LiveAudioBenchmark::validRunId) ?: "invalid"
        Log.e(LiveAudioBenchmark.TAG, "LIVE_BENCH_REJECTED id=$id reason=$reason")
        status.text = "Pocket HUD Live audio benchmark could not start ($reason)."
    }
}
