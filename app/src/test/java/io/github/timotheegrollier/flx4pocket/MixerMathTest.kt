package io.github.timotheegrollier.flx4pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Fader and crossfader curves, Smart Fader bass swap, and harmonic matching helpers. */
class MixerMathTest {

    @Test
    fun `channel fader curves keep the ends and differ in the middle`() {
        assertEquals(0f, MixerMath.faderGain(0f, 0), 1e-6f)
        assertEquals(1f, MixerMath.faderGain(1f, 0), 1e-6f)
        assertEquals(1f, MixerMath.faderGain(1f, 1), 1e-6f)
        assertEquals(1f, MixerMath.faderGain(1f, 2), 1e-6f)
        assertEquals("default is the smooth squared curve", MixerMath.faderGain(0.5f), MixerMath.faderGain(0.5f, 0), 1e-6f)
        assertEquals(0.25f, MixerMath.faderGain(0.5f, 0), 1e-6f)
        assertEquals(0.5f, MixerMath.faderGain(0.5f, 1), 1e-6f)
        assertEquals(0.125f, MixerMath.faderGain(0.5f, 2), 1e-6f)
    }

    @Test
    fun `crossfader blend is equal power, sharp cuts fast at the centre, linear is straight`() {
        // Blend at the centre: both decks at -3 dB (0.707).
        assertEquals(0.7071f, MixerMath.crossGain(0.5f, 0, 0), 1e-3f)
        assertEquals(0.7071f, MixerMath.crossGain(0.5f, 1, 0), 1e-3f)
        // Sharp cut: at the centre both are already down, and each deck is full on its side.
        assertEquals(1f, MixerMath.crossGain(0f, 0, 1), 1e-6f)
        assertEquals(0f, MixerMath.crossGain(0f, 1, 1), 1e-6f)
        assertTrue("the incoming deck opens sooner than the blend", MixerMath.crossGain(0.25f, 1, 1) > MixerMath.crossGain(0.25f, 1, 0))
        assertTrue(MixerMath.crossGain(0.49f, 1, 1) > 0.9f) // incoming deck nearly full before the centre
        // Linear: sum of both weights is always 1.
        for (x in 0..10) {
            val cross = x / 10f
            assertEquals(1f, MixerMath.crossGain(cross, 0, 2) + MixerMath.crossGain(cross, 1, 2), 1e-6f)
        }
    }

    @Test
    fun `harmonic match follows the Camelot wheel and nearby tempo`() {
        // A minor is 8A: 8A, 9A and 7A mix harmonically; 8B (C major, its relative) too.
        val aMinor = MusicalKey(9, true, 1.0)
        val eMinor = MusicalKey(4, true, 1.0) // 9A
        val dMinor = MusicalKey(2, true, 1.0) // 7A
        val cMajor = MusicalKey(0, false, 1.0) // 8B
        val unrelated = MusicalKey(1, false, 1.0) // 3B? not near 8A
        assertEquals("8A", aMinor.camelot)
        assertTrue(MusicalKeys.harmonic(aMinor, aMinor))
        assertTrue("one step up the wheel", MusicalKeys.harmonic(aMinor, eMinor))
        assertTrue("one step down the wheel", MusicalKeys.harmonic(aMinor, dMinor))
        assertTrue("relative major", MusicalKeys.harmonic(aMinor, cMajor))
        assertTrue("compatibility is symmetric", MusicalKeys.harmonic(dMinor, aMinor))
        assertTrue("unrelated key rejected: ${unrelated.camelot}", !MusicalKeys.harmonic(aMinor, unrelated))
        assertTrue("tempo within 6 % matches", MusicalKeys.tempoMatch(124.0, 128.0))
        assertTrue("half or double tempo matches", MusicalKeys.tempoMatch(124.0, 62.0))
        assertTrue("90 vs 140 is neither close nor half or double", !MusicalKeys.tempoMatch(90.0, 140.0))

    }
}
