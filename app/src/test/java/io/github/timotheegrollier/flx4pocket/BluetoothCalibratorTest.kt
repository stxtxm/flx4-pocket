package io.github.timotheegrollier.flx4pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/** The microphone detector of the Bluetooth offset calibration, driven with synthetic sound. */
class BluetoothCalibratorTest {

    private val rate = 44100

    /** Simulates a recording: 2.5 kHz bursts arriving [offsetMs] after the engine rendered them. */
    private fun record(
        emits: LongArray,
        offsetMs: Int,
        noise: Double = 0.002,
        burst: Boolean = true
    ): ShortArray {
        val recordStart = 1_000_000_000L
        val pcm = ShortArray(rate * 4)
        val random = java.util.Random(7)
        for (i in pcm.indices) {
            val v = (random.nextGaussian() * noise).coerceIn(-0.5, 0.5)
            pcm[i] = (v * 32767).toInt().toShort()
        }
        if (burst) {
            val tone = rate * BluetoothCalibrator.TONE_MS / 1000
            val ramp = rate * BluetoothCalibrator.RAMP_MS / 1000
            for (emit in emits) {
                val startNs = emit - recordStart + offsetMs * 1_000_000L
                val start = (startNs * rate / 1_000_000_000L).toInt()
                for (n in 0 until tone) {
                    if (start + n !in pcm.indices) continue
                    val env = minOf(n, tone - n).coerceAtMost(ramp).toDouble() / ramp
                    val v = sin(2.0 * PI * BluetoothCalibrator.TONE_HZ * n / rate) * BluetoothCalibrator.AMPLITUDE * env
                    pcm[start + n] = ((pcm[start + n] / 32767.0 + v).coerceIn(-1.0, 1.0) * 32767).toInt().toShort()
                }
            }
        }
        return pcm
    }

    private fun emits(startMs: Long, count: Int = BluetoothCalibrator.CLICKS): LongArray =
        LongArray(count) { 1_000_000_000L + (startMs + it * BluetoothCalibrator.CLICK_INTERVAL_MS) * 1_000_000L }

    @Test
    fun `measures the speaker delay left after the Android output delay`() {
        val emits = emits(120)
        // 320 ms from render to ears, of which Android already reports 60 ms: the speaker adds 260.
        val pcm = record(emits, offsetMs = 320)
        val offset = BluetoothCalibrator.estimateOffsetMs(emits, pcm, pcm.size, rate, 1_000_000_000L, measuredMs = 60)
        assertEquals("the speaker adds 260 ms", 260.0, offset!!.toDouble(), 3.0)
    }

    @Test
    fun `returns null when no burst is heard`() {
        val emits = emits(120)
        val pcm = record(emits, offsetMs = 320, burst = false)
        assertNull(BluetoothCalibrator.estimateOffsetMs(emits, pcm, pcm.size, rate, 1_000_000_000L, measuredMs = 60))
    }

    @Test
    fun `returns null when the engine played no burst`() {
        val pcm = record(LongArray(0), offsetMs = 0)
        assertNull(BluetoothCalibrator.estimateOffsetMs(LongArray(0), pcm, pcm.size, rate, 1_000_000_000L, measuredMs = 0))
    }

    @Test
    fun `never returns a negative or above-slider offset`() {
        val emits = emits(120)
        // Heard sooner than Android reports: nothing to add, clamp to 0.
        val early = record(emits, offsetMs = 30)
        assertEquals(0, BluetoothCalibrator.estimateOffsetMs(emits, early, early.size, rate, 1_000_000_000L, measuredMs = 120))
        // A very slow speaker: capped at the slider's 600 ms.
        val late = record(emits, offsetMs = 100 + 700)
        assertEquals(600, BluetoothCalibrator.estimateOffsetMs(emits, late, late.size, rate, 1_000_000_000L, measuredMs = 100))
    }
}
