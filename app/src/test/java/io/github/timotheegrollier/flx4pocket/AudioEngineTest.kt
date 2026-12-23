package io.github.timotheegrollier.flx4pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
class AudioEngineTest {

    private class ConstantSource(private val level: Float, override val durationSec: Double) : PcmSource {
        override val sampleRate = 44100
        override fun sampleFrame(frame: Double, out: FloatArray): Boolean {
            if (frame < 0 || frame > durationSec * sampleRate) return false
            out[0] = level
            out[1] = level
            return true
        }
        override fun hasFrame(frame: Double) = frame >= 0 && frame <= durationSec * sampleRate
        override fun seek(seconds: Double) {}
        override fun close() {}
    }

    @Test
    fun `split cue sends master mono left and pre-fader cue mono right`() {
        val engine = AudioEngine(RuntimeEnvironment.getApplication())
        try {
            val a = engine.decks[0]
            val b = engine.decks[1]
            a.load(ConstantSource(0.5f, 30.0), "A", "", 0.0)
            b.load(ConstantSource(0.25f, 30.0), "B", "", 0.0)
            engine.crossfader = 0f
            engine.masterGain = 1f
            engine.headphoneGain = 1f
            engine.headphoneMix = 0f
            a.volume = 1f
            b.volume = 0f // channel fader down: only the CUE bus may hear B
            a.cueEnabled = false
            b.cueEnabled = true
            a.togglePlay()

            // Paused on its cue point: holding CUE previews B in the headphones only.
            b.cueDown()
            engine.mixForTest(64, 2, true)
            val last = 63 * 2
            assertEquals("master A mono on the left", 0.5f, engine.outputAt(last), 0.01f)
            assertEquals("B cue preview mono on the right", 0.25f, engine.outputAt(last + 1), 0.01f)
            b.cueUp()

            // B plays with its fader down and PFL on: the pre-fader cue stays in the headphones.
            b.togglePlay()
            engine.mixForTest(64, 2, true)
            assertEquals(0.5f, engine.outputAt(last), 0.01f)
            assertEquals(0.25f, engine.outputAt(last + 1), 0.01f)

            // PFL off: B leaves the cue bus, right is silent and nothing bleeds into master left.
            b.cueEnabled = false
            engine.mixForTest(64, 2, true)
            assertEquals(0.5f, engine.outputAt(last), 0.01f)
            assertEquals(0f, engine.outputAt(last + 1), 0f)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `the playing follower takes over when the sync master reaches the end of its track`() {
        val engine = AudioEngine(RuntimeEnvironment.getApplication())
        try {
            val a = engine.decks[0]
            val b = engine.decks[1]
            a.load(ConstantSource(0.2f, 1.0), "short", "", 0.0)
            b.load(ConstantSource(0.2f, 60.0), "long", "", 0.0)
            a.setGrid(120.0, 0.0, 2.0)
            b.setGrid(124.0, 0.0, 2.0)
            a.togglePlay()
            b.togglePlay()
            engine.setMasterDeck(0)
            assertTrue(b.engageSync(a))
            assertEquals(120.0, b.effectiveBpm(), 1e-6)

            var blocks = 0
            while (a.playing && blocks++ < 2000) engine.mixForTest(64, 2, false)
            assertFalse("the short master reached its end", a.playing)
            engine.mixForTest(64, 2, false)
            assertEquals("the playing follower becomes master", 1, engine.masterDeckIndex)
            assertFalse("and is released from sync", b.syncEnabled)
            assertTrue("and keeps playing", b.playing)
            assertEquals("at the exact BPM it was playing", 120.0, b.effectiveBpm(), 1e-6)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `touching a deck never changes the sync master, stopping it hands over`() {
        val engine = AudioEngine(RuntimeEnvironment.getApplication())
        try {
            val a = engine.decks[0]
            val b = engine.decks[1]
            a.load(ConstantSource(0.2f, 600.0), "A", "", 0.0)
            b.load(ConstantSource(0.2f, 600.0), "B", "", 0.0)
            a.setGrid(120.0, 0.0, 2.0)
            b.setGrid(124.0, 0.0, 2.0)
            a.togglePlay()
            b.togglePlay()
            engine.setMasterDeck(0)
            assertTrue(b.engageSync(a))
            engine.mixForTest(64, 2, false)
            val playing = b.effectiveBpm()

            a.bend(5) // the DJ pushes the master: the pair is not disturbed
            engine.mixForTest(64, 2, false)
            assertEquals("the master stays", 0, engine.masterDeckIndex)
            assertTrue("the follower stays synced", b.syncEnabled)

            b.bend(5) // and the follower
            engine.mixForTest(64, 2, false)
            assertEquals("still the master", 0, engine.masterDeckIndex)
            assertTrue("still synced", b.syncEnabled)

            a.pause()
            engine.mixForTest(64, 2, false)
            assertEquals("the playing deck takes the role", 1, engine.masterDeckIndex)
            assertFalse("and is released", b.syncEnabled)
            assertEquals("at the BPM it was playing", playing, b.effectiveBpm(), 1e-3)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `detects Pixel 9 family to bypass broken multichannel USB HAL`() {
        ShadowBuild.setModel("Pixel 9a")
        ShadowBuild.setDevice("tegu")
        assertTrue(AudioEngine.isPixel9Family())

        ShadowBuild.setModel("Pixel 9 Pro")
        ShadowBuild.setDevice("caiman")
        assertTrue(AudioEngine.isPixel9Family())

        ShadowBuild.setModel("Pixel 8")
        ShadowBuild.setDevice("shiba")
        assertFalse(AudioEngine.isPixel9Family())

        ShadowBuild.setModel("Galaxy S24")
        ShadowBuild.setDevice("e1s")
        assertFalse(AudioEngine.isPixel9Family())
    }

    @Test
    fun `null device checks return false safely`() {
        assertFalse(AudioEngine.isUsbSink(null))
        assertFalse(AudioEngine.isBluetoothSink(null))
        assertFalse(AudioEngine.hasFourChannels(null))
    }

    @Test
    fun `AAudio candidate scoring prefers low latency exclusive and smaller burst and buffer`() {
        val lowLatExcl = AAudioOutput.Metrics(1L, 48000, 2, true, AAudioOutput.PERF_LOW_LATENCY, AAudioOutput.SHARING_EXCLUSIVE, 192, 192, 1920, 5)
        val lowLatExclLargerBuf = AAudioOutput.Metrics(4L, 48000, 2, true, AAudioOutput.PERF_LOW_LATENCY, AAudioOutput.SHARING_EXCLUSIVE, 192, 384, 1920, 5)
        val lowLatShared = AAudioOutput.Metrics(2L, 48000, 2, true, AAudioOutput.PERF_LOW_LATENCY, AAudioOutput.SHARING_SHARED, 192, 384, 1920, 5)
        val normalLarge = AAudioOutput.Metrics(3L, 48000, 2, false, AAudioOutput.PERF_NONE, AAudioOutput.SHARING_SHARED, 960, 1920, 3840, 5)
        assertTrue(lowLatExcl.score() > lowLatExclLargerBuf.score())
        assertTrue(lowLatExclLargerBuf.score() > lowLatShared.score())
        assertTrue(lowLatShared.score() > normalLarge.score())
    }

    @Test
    fun `Bluetooth offset delays the waveforms only on a Bluetooth output`() {
        assertEquals("no offset without a Bluetooth link", 110, AudioEngine.heardLatencyMs(110, false, 250))
        assertEquals("speaker delay added on Bluetooth", 360, AudioEngine.heardLatencyMs(110, true, 250))
        assertEquals("offset alone when Android reports no delay yet", 250, AudioEngine.heardLatencyMs(0, true, 250))
        assertEquals("a negative offset never advances the waveform", 110, AudioEngine.heardLatencyMs(110, true, -50))
    }

    @Test
    fun `Bluetooth probes the link's own rate with game usage before any explicit rate`() {
        val probes = AudioEngine.bluetoothProbes()
        val first = probes.first()
        assertEquals("unspecified rate keeps the codec path, no resampling", 0, first.rate)
        assertEquals(AAudioOutput.USAGE_GAME, first.usage)
        assertEquals(AAudioOutput.SHARING_SHARED, first.sharing)
        val firstExplicit = probes.indexOfFirst { it.rate != 0 }
        assertTrue("every unspecified-rate probe comes before explicit rates", firstExplicit > 0)
        assertTrue("a rate-0 shared game probe exists", probes.any {
            it.rate == 0 && it.sharing == AAudioOutput.SHARING_SHARED && it.usage == AAudioOutput.USAGE_GAME
        })
        assertTrue("explicit rates are the last resort", probes.drop(firstExplicit).all { it.rate != 0 })
    }
}
