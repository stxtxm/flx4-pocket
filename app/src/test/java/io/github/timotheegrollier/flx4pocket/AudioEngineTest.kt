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
}
