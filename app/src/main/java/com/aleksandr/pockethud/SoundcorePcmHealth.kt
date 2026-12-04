package com.aleksandr.pockethud

/** Windowed PCM16 diagnostics; exact digital silence is distinct from quiet speech. */
internal class SoundcorePcmHealth {
    var samples = 0L
        private set
    var zeroSamples = 0L
        private set
    var peak = 0
        private set
    private var sumSquares = 0.0
    val rms: Double get() = if (samples == 0L) 0.0 else kotlin.math.sqrt(sumSquares / samples)
    val allZero: Boolean get() = samples > 0L && samples == zeroSamples
    fun add(buffer: ShortArray, count: Int) {
        require(count in 0..buffer.size)
        for (i in 0 until count) {
            val value = buffer[i].toInt()
            val magnitude = kotlin.math.abs(value)
            if (value == 0) zeroSamples++
            peak = maxOf(peak, magnitude)
            sumSquares += value.toDouble() * value
        }
        samples += count
    }
    fun reset() {
        samples = 0L
        zeroSamples = 0L
        peak = 0
        sumSquares = 0.0
    }
}
