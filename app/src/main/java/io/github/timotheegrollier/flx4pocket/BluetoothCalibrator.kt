package io.github.timotheegrollier.flx4pocket

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Measures the extra delay of a Bluetooth speaker: the engine plays short 2.5 kHz tone bursts
 * and records the time each one is mixed; the phone's microphone records the air, the detector
 * finds when each burst arrived, and the difference minus the delay Android reports is the
 * speaker's own delay (codec, radio, speaker processing). Pure maths, no Android classes, so
 * the JVM tests drive it with synthetic recordings.
 */
object BluetoothCalibrator {

    const val TONE_HZ = 2500.0
    /**
     * Bursts played, one every [CLICK_INTERVAL_MS]. The interval is longer than the longest
     * delay searched (measured delay + 600 ms + margin), so each burst the microphone hears
     * belongs to the click just before it and can never be mistaken for the next one.
     */
    const val CLICKS = 3
    const val CLICK_INTERVAL_MS = 1000
    /** Length of one burst and the fade at each end, in ms. */
    const val TONE_MS = 12
    const val RAMP_MS = 1
    /** Burst amplitude (linear, 1 = full scale). */
    const val AMPLITUDE = 0.35f
    /** How long after its burst a click may arrive: measured delay + offset + margin. */
    const val SEARCH_MARGIN_MS = 250

    private const val WINDOW_MS = 4
    private const val HOP_MS = 1

    /**
     * Extra delay in ms, or null when fewer than two bursts were heard clearly.
     *
     * [emitTimesNs] holds the [System.nanoTime] of each burst as the mixer rendered it,
     * [pcm] the microphone recording in mono 16-bit, [recordStartNs] the [System.nanoTime]
     * when the recording started, and [measuredMs] the delay Android already reports from
     * the mixer to its output: the result is what the speaker adds on top.
     */
    fun estimateOffsetMs(
        emitTimesNs: LongArray,
        pcm: ShortArray,
        pcmLength: Int,
        sampleRate: Int,
        recordStartNs: Long,
        measuredMs: Int,
        maxOffsetMs: Int = 600
    ): Int? {
        if (emitTimesNs.isEmpty() || pcmLength <= 0 || sampleRate <= 0) return null
        val length = pcmLength.coerceAtMost(pcm.size)
        val win = max(16, sampleRate * WINDOW_MS / 1000)
        val hop = max(1, sampleRate * HOP_MS / 1000)
        if (length < win + hop) return null
        val frames = (length - win) / hop + 1
        val amplitude = DoubleArray(frames)
        val window = DoubleArray(win)
        val w = 2.0 * PI * TONE_HZ / sampleRate
        val coeff = 2.0 * cos(w)
        for (f in 0 until frames) {
            val start = f * hop
            var s1 = 0.0
            var s2 = 0.0
            for (n in 0 until win) {
                val x = pcm[start + n] / 32768.0
                window[n] = x
                val s = x + coeff * s1 - s2
                s2 = s1
                s1 = s
            }
            // Goertzel: magnitude of the tone at TONE_HZ in this window, as an amplitude.
            val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
            amplitude[f] = sqrt(max(0.0, power)) / win * 2.0
        }
        val noise = median(amplitude.copyOf())
        val threshold = max(0.05, noise * 5.0)
        val msToFrames = { ms: Int -> (sampleRate.toLong() * ms / 1000L).toInt() }

        val delays = ArrayList<Double>()
        for (emit in emitTimesNs) {
            val fromMs = -20
            val toMs = (measuredMs.coerceAtLeast(0) + maxOffsetMs + SEARCH_MARGIN_MS)
                .coerceAtMost(CLICK_INTERVAL_MS - 40)
            val fromSample = msFromRecord(recordStartNs, emit, sampleRate, fromMs)
            val toSample = msFromRecord(recordStartNs, emit, sampleRate, toMs)
            val f0 = (fromSample / hop).coerceAtLeast(0)
            val f1 = (toSample / hop).coerceAtMost(frames - 1)
            var onset = -1
            for (f in f0..f1) {
                if (amplitude[f] < threshold) continue
                // Two consecutive loud windows: a real burst, not a stray tick of the room.
                val next = (f + 2).coerceAtMost(frames - 1)
                if (amplitude[next] < threshold) continue
                // The window starts before the burst: walk back while the tone is still loud.
                var first = f
                while (first > f0 && amplitude[first - 1] >= threshold) first--
                onset = first
                break
            }
            if (onset < 0) continue
            // Centre of the first loud window, converted to a time from the recording start.
            val onsetSample = onset * hop + win / 2
            val onsetNs = recordStartNs + onsetSample * 1_000_000_000L / sampleRate
            val delayMs = (onsetNs - emit) / 1_000_000.0
            if (delayMs > -10.0 && delayMs < toMs) delays.add(delayMs)
        }
        if (delays.size < 2) return null
        delays.sort()
        val medianDelay = delays[delays.size / 2]
        val extra = medianDelay - measuredMs
        if (!extra.isFinite()) return null
        return extra.coerceIn(0.0, maxOffsetMs.toDouble()).toInt()
    }

    /** Sample index in the recording of [offsetMs] relative to [emitNs], clamped to the start. */
    private fun msFromRecord(recordStartNs: Long, emitNs: Long, sampleRate: Int, offsetMs: Int): Int {
        val ns = emitNs - recordStartNs + offsetMs * 1_000_000L
        return (ns * sampleRate / 1_000_000_000L).toInt().coerceAtLeast(0)
    }

    private fun median(sorted: DoubleArray): Double {
        sorted.sort()
        return if (sorted.isEmpty()) 0.0 else sorted[sorted.size / 2]
    }
}
