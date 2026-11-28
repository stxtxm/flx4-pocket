package io.github.timotheegrollier.flx4pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BpmAnalyzerTest {

    @Test
    fun `detects a 120 bpm click track`() {
        val fps = 100.0
        val seconds = 60.0
        val energy = FloatArray((seconds * fps).toInt()) { 0.0001f }
        var beat = 0.0
        while (beat < seconds) {
            val index = (beat * fps).toInt()
            if (index in energy.indices) energy[index] = 1.0f
            beat += 0.5
        }
        val estimate = BpmAnalyzer.estimate(energy, fps)
        assertNotNull(estimate)
        assertEquals(120.0, estimate!!.bpm, 0.01)
        assertOnBeat(estimate.anchorSec, expected = 0.0, bpm = 120.0)
    }

    @Test
    fun `detects a 128 bpm click track with an offset`() {
        val fps = 172.0
        val seconds = 45.0
        val period = 60.0 / 128.0
        val offset = 0.37
        val energy = FloatArray((seconds * fps).toInt()) { 0.0001f }
        var time = offset
        while (time < seconds) {
            val index = (time * fps).toInt()
            if (index in energy.indices) energy[index] = 1.0f
            time += period
        }
        val estimate = BpmAnalyzer.estimate(energy, fps)
        assertNotNull(estimate)
        assertEquals(128.0, estimate!!.bpm, 0.01)
        assertOnBeat(estimate.anchorSec, expected = offset, bpm = 128.0)
    }

    /**
     * A beat anchor is only meaningful modulo one beat: any beat of the track is
     * a valid grid origin. This asserts beat alignment rather than a specific
     * beat index, which is what sync actually consumes.
     */
    private fun assertOnBeat(anchor: Double, expected: Double, bpm: Double, maxDeltaSec: Double = 0.008) {
        val period = 60.0 / bpm
        var delta = (anchor - expected) % period
        if (delta < 0.0) delta += period
        delta = minOf(delta, period - delta)
        assertTrue(
            "anchor $anchor should sit within ${maxDeltaSec}s of a beat near $expected (delta $delta, period $period)",
            abs(delta) < maxDeltaSec
        )
    }

    /** Energy frames of a click on every beat, as [BpmAnalyzer.Onsets] would hand them over. */
    private fun clicks(fps: Double, seconds: Double, bpm: Double, offset: Double): FloatArray {
        val energy = FloatArray((seconds * fps).toInt()) { 0.0001f }
        var time = offset
        while (time < seconds) {
            val index = (time * fps).toInt()
            if (index in energy.indices) energy[index] = 1.0f
            time += 60.0 / bpm
        }
        return energy
    }

    @Test
    fun `a non-integer tempo is found to a hundredth of a BPM`() {
        val fps = 44100.0 / 256
        val estimate = BpmAnalyzer.estimate(clicks(fps, 300.0, 127.93, 0.21), fps)!!
        assertEquals(127.93, estimate.bpm, 0.005)
        assertOnBeat(estimate.anchorSec, expected = 0.21, bpm = 127.93)
    }

    @Test
    fun `80 bpm stays 80, and 160 stays 160`() {
        val fps = 44100.0 / 256
        val slow = BpmAnalyzer.estimate(clicks(fps, 240.0, 80.0, 0.137), fps)!!
        assertEquals("a slow track is not read at the next octave up", 80.0, slow.bpm, 0.01)
        assertOnBeat(slow.anchorSec, expected = 0.137, bpm = 80.0)
        val fast = BpmAnalyzer.estimate(clicks(fps, 240.0, 160.0, 0.137), fps)!!
        assertEquals(160.0, fast.bpm, 0.01)
    }

    @Test
    fun `the final analysis keeps the octave of the preview`() {
        assertEquals(128.0, BpmAnalyzer.sameOctave(256.0, 128.0), 1e-9)
        assertEquals(174.0, BpmAnalyzer.sameOctave(87.0, 174.0), 1e-9)
        assertEquals(130.0, BpmAnalyzer.sameOctave(130.0, 129.0), 1e-9)
        assertEquals("another tempo altogether is kept", 96.0, BpmAnalyzer.sameOctave(96.0, 128.0), 1e-9)
    }

    @Test
    fun `174 bpm does not come out as 87`() {
        val fps = 44100.0 / 256
        val estimate = BpmAnalyzer.estimate(clicks(fps, 240.0, 174.0, 0.1), fps)!!
        assertEquals(174.0, estimate.bpm, 0.01)
    }

    @Test
    fun `a silent intro does not spoil the grid`() {
        val fps = 44100.0 / 256
        val estimate = BpmAnalyzer.estimate(clicks(fps, 200.0, 128.0, 20.3), fps)!!
        assertEquals(128.0, estimate.bpm, 0.01)
        assertOnBeat(estimate.anchorSec, expected = 20.3, bpm = 128.0)
    }

    /** The real path, PCM in and grid out: a kick on every beat and a hat between, for five minutes. */
    @Test
    fun `the grid of a track still sits on its kicks after five minutes`() {
        val rate = 44100
        val bpm = 126.0
        val first = 0.137
        val period = rate * 60.0 / bpm
        val noise = java.util.Random(1)
        val onsets = BpmAnalyzer.Onsets(rate)
        val block = FloatArray(rate * 2)
        for (second in 0 until 300) {
            for (f in 0 until rate) {
                val sinceBeat = ((second.toLong() * rate + f - first * rate) % period + period) % period
                val kick = Math.sin(2 * Math.PI * 55.0 * sinceBeat / rate) * Math.exp(-sinceBeat / rate * 30.0)
                val sinceHat = (sinceBeat + period / 2) % period
                val hat = (noise.nextDouble() - 0.5) * 0.4 * Math.exp(-sinceHat / rate * 90.0)
                val v = (kick * 0.8 + hat).toFloat()
                block[f * 2] = v
                block[f * 2 + 1] = v
            }
            onsets.add(block, rate)
        }
        val grid = onsets.estimate()!!
        assertEquals(bpm, grid.bpm, 0.005)

        val beat = 60.0 / bpm
        val late = first + Math.round((295.0 - first) / beat) * beat // a kick near the end of the track
        val gridBeat = 60.0 / grid.bpm
        val nearest = grid.anchorSec + Math.round((late - grid.anchorSec) / gridBeat) * gridBeat
        assertEquals("grid against kick at ${late}s", late, nearest, 0.008)
    }

    @Test
    fun `realistic kick with transient click and long sub body anchors on the attack start`() {
        val rate = 44100
        val bpm = 128.0
        val first = 0.250
        val period = rate * 60.0 / bpm
        val onsets = BpmAnalyzer.Onsets(rate)
        val block = FloatArray(rate * 2)
        for (second in 0 until 60) {
            for (f in 0 until rate) {
                val since = ((second.toLong() * rate + f - first * rate) % period + period) % period / rate
                // Typical punchy techno/house kick: crisp attack click + 55 Hz sub decay over 180 ms
                val click = Math.exp(-since * 220.0) * Math.sin(2 * Math.PI * 180.0 * since) * 0.4
                val sub = Math.exp(-since * 12.0) * Math.sin(2 * Math.PI * 55.0 * since) * 0.9
                val v = (click + sub).toFloat()
                block[f * 2] = v
                block[f * 2 + 1] = v
            }
            onsets.add(block, rate)
        }
        val grid = onsets.estimate()!!
        assertEquals(bpm, grid.bpm, 0.02)
        assertOnBeat(grid.anchorSec, expected = first, bpm = bpm, maxDeltaSec = 0.0025)
    }

    @Test
    fun `soft-attack pitch-drop kick anchors on its rising edge within 3 ms`() {
        val rate = 44100
        val bpm = 125.0
        val first = 0.180
        val period = rate * 60.0 / bpm
        val onsets = BpmAnalyzer.Onsets(rate)
        val block = FloatArray(rate * 2)
        for (second in 0 until 45) {
            for (f in 0 until rate) {
                val since = ((second.toLong() * rate + f - first * rate) % period + period) % period / rate
                // 808/techno pitch-drop kick (160 -> 50 Hz sweep) with soft 4 ms envelope ramp
                val env = (1.0 - Math.exp(-since / 0.004)) * Math.exp(-since * 9.0)
                val phase = 2.0 * Math.PI * (50.0 * since + 110.0 * 0.025 * (1.0 - Math.exp(-since / 0.025)))
                val v = (env * Math.sin(phase) * 0.85).toFloat()
                block[f * 2] = v
                block[f * 2 + 1] = v
            }
            onsets.add(block, rate)
        }
        val grid = onsets.estimate()!!
        assertEquals(bpm, grid.bpm, 0.02)
        assertOnBeat(grid.anchorSec, expected = first, bpm = bpm, maxDeltaSec = 0.003)
    }

    @Test
    fun `rejects silence`() {
        val estimate = BpmAnalyzer.estimate(FloatArray(1000), 100.0)
        assertEquals(null, estimate)
    }
}
