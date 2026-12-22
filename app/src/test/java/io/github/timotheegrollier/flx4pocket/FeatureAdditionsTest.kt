package io.github.timotheegrollier.flx4pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/** Key Shift, manual grid anchor/fit, and the Smart Fader bass control, on pure decks. */
class FeatureAdditionsTest {

    private val rate = 44100

    private fun tone(hz: Double, seconds: Double = 30.0) = object : PcmSource {
        override val sampleRate = rate
        override val durationSec = seconds
        override fun sampleFrame(frame: Double, out: FloatArray): Boolean {
            val v = sin(2.0 * PI * hz * frame / rate).toFloat()
            out[0] = v
            out[1] = v
            return true
        }
        override fun hasFrame(frame: Double) = true
        override fun seek(seconds: Double) {}
        override fun close() {}
    }

    /** Positive-going zero crossings per second while rendering [seconds] of the deck. */
    private fun renderedHz(deck: Deck, seconds: Double = 1.0): Double {
        val blocks = (seconds * rate / 64).toInt()
        val l = FloatArray(64)
        val r = FloatArray(64)
        var previous = 0f
        var crossings = 0
        var frames = 0
        for (b in 0 until blocks) {
            deck.render(64, l, r, null)
            for (i in 0 until 64) {
                if (previous <= 0f && l[i] > 0f) crossings++
                previous = l[i]
            }
            frames += 64
        }
        return crossings * rate.toDouble() / frames
    }

    @Test
    fun `key shift raises the pitch an octave without changing the tempo`() {
        val deck = Deck(0)
        deck.load(tone(440.0), "Tone", "", 30.0)
        deck.setOutputRate(rate)
        deck.togglePlay()
        val plain = renderedHz(deck)
        assertEquals("the deck starts at its own pitch", 440.0, plain, 5.0)
        assertEquals("and moves at its own tempo", 1.0, deck.positionSec, 0.02)

        deck.keyShift = 12
        // Skip the first grain so the test measures the shifted sound, not the transition.
        val l = FloatArray(64)
        val r = FloatArray(64)
        repeat(40) { deck.render(64, l, r, null) }
        val before = deck.positionSec
        val shifted = renderedHz(deck, 1.0)
        val moved = deck.positionSec - before
        assertEquals("one octave up", 880.0, shifted, 15.0)
        assertEquals("the playhead still moves at 1x speed", 1.0, moved, 0.03)

        deck.keyShift = -12
        repeat(60) { deck.render(64, l, r, null) }
        val down = renderedHz(deck)
        assertEquals("one octave down", 220.0, down, 8.0)
    }

    @Test
    fun `key shift keeps the tempo and pitch really separate`() {
        val deck = Deck(0)
        deck.load(tone(440.0), "Tone", "", 30.0)
        deck.setOutputRate(rate)
        deck.togglePlay()
        deck.keyShift = 7 // a fifth up
        val l = FloatArray(64)
        val r = FloatArray(64)
        repeat(40) { deck.render(64, l, r, null) }
        val start = deck.positionSec
        val hz = renderedHz(deck, 1.0)
        val moved = deck.positionSec - start
        assertEquals("a fifth up is 1.498x the frequency", 440.0 * 1.4983, hz, 15.0)
        assertEquals("while one second of track plays in one second", 1.0, moved, 0.03)
    }

    @Test
    fun `beat 1 can be anchored on the playhead and the tempo fitted to a later beat`() {
        val deck = Deck(0)
        deck.load(tone(440.0), "Tone", "", 60.0)
        deck.setOutputRate(rate)
        deck.setGrid(124.0, 0.0, 1.0)
        deck.seekTo(10.0)
        assertTrue(deck.anchorGridHere())
        assertEquals("beat 1 sits on the playhead", 10.0, deck.grid.anchorSec, 1e-9)
        assertEquals("the tempo is untouched", 124.0, deck.grid.bpm, 1e-9)
        assertEquals("a phase at the anchor is beat 0", 0.0, deck.phase(), 1e-9)

        // A real 121 BPM track: 16 beats after the anchor is 16 * 60 / 121 s later.
        val span = 16 * 60.0 / 121.0
        deck.seekTo(10.0 + span)
        val fitted = deck.fitGridToHere()
        assertEquals("the fitted tempo is the real 121 BPM", 121.0, fitted, 0.01)
        assertEquals(121.0, deck.grid.bpm, 0.01)
        assertEquals("beat 1 stays where it was", 10.0, deck.grid.anchorSec, 1e-9)
    }

    @Test
    fun `fit refuses a position too close to beat 1 or far off the grid`() {
        val deck = Deck(0)
        deck.load(tone(440.0), "Tone", "", 60.0)
        deck.setOutputRate(rate)
        deck.setGrid(120.0, 0.0, 1.0)
        deck.seekTo(0.5) // two beats after beat 1, too close for an accurate fit
        assertEquals(0.0, deck.fitGridToHere(), 0.0)
        // Between two beats of the grid being fitted (14.5 beats): no whole beat to count.
        deck.seekTo(7.25)
        assertEquals("not on a beat of the grid being fitted", 0.0, deck.fitGridToHere(), 0.0)
        assertFalse(deck.grid.bpm == 100.0)
    }

    @Test
    fun `Smart Fader bass scale attenuates the low band only`() {
        fun rms(bassScale: Float): Double {
            val deck = Deck(0)
            deck.load(tone(80.0, 5.0), "Low", "", 5.0)
            deck.setOutputRate(rate)
            deck.bassScale = bassScale
            deck.togglePlay()
            val l = FloatArray(64)
            val r = FloatArray(64)
            repeat(40) { deck.render(64, l, r, null) } // settle the filters
            var sum = 0.0
            repeat(200) {
                deck.render(64, l, r, null)
                for (v in l) sum += v * v
            }
            return sqrt(sum / (200 * 64))
        }
        val full = rms(1f)
        val ducked = rms(0.3f)
        assertTrue("low band is ducked: $full -> $ducked", ducked < full * 0.5)
        assertTrue(abs(full) > 0.2)
        // A high tone keeps its level: the bass swap must not touch the top end.
        fun high(bassScale: Float): Double {
            val deck = Deck(0)
            deck.load(tone(6000.0, 5.0), "High", "", 5.0)
            deck.setOutputRate(rate)
            deck.bassScale = bassScale
            deck.togglePlay()
            val l = FloatArray(64)
            val r = FloatArray(64)
            repeat(40) { deck.render(64, l, r, null) }
            var sum = 0.0
            repeat(200) {
                deck.render(64, l, r, null)
                for (v in l) sum += v * v
            }
            return sqrt(sum / (200 * 64))
        }
        assertEquals("highs untouched by the bass swap", high(1f), high(0.3f), 0.03)
    }
}
