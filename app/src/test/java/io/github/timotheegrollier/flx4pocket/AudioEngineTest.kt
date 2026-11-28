package io.github.timotheegrollier.flx4pocket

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
}
