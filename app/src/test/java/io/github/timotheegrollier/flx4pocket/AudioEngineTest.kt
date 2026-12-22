package io.github.timotheegrollier.flx4pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
class AudioEngineTest {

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
