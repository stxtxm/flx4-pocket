package io.github.timotheegrollier.flx4pocket

import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object AAudioNative {
    val loaded: Boolean = if (Build.VERSION.SDK_INT >= 27) {
        runCatching {
            System.loadLibrary("flx4audio")
            nativeAvailable()
        }.getOrDefault(false)
    } else {
        false
    }

    external fun nativeAvailable(): Boolean

    external fun nativeOpen(
        sink: AAudioOutput,
        directBuffer: ByteBuffer,
        maxBufFrames: Int,
        deviceId: Int,
        channels: Int,
        sampleRate: Int,
        isFloat: Boolean,
        sharingMode: Int,
        usage: Int,
        profile: Int,
        metricsOut: IntArray
    ): Long

    external fun nativeStart(handle: Long): Int

    external fun nativeClose(handle: Long)

    external fun nativePollStats(handle: Long, playing: Boolean, statsOut: IntArray)
}

/**
 * Low-latency native AAudio output sink backing [AudioEngine] on Android 8.1+.
 * Uses a real-time callback writing into a shared direct buffer so zero heap
 * allocations occur on the audio thread.
 */
internal class AAudioOutput(
    private val renderCallback: (frames: Int, channels: Int, isFloat: Boolean, buffer: ByteBuffer) -> Unit,
    private val disconnectCallback: () -> Unit
) {
    data class Metrics(
        val handle: Long,
        val sampleRate: Int,
        val channels: Int,
        val isFloat: Boolean,
        val performanceMode: Int,
        val sharingMode: Int,
        val framesPerBurst: Int,
        val bufferFrames: Int,
        val capacityFrames: Int,
        val deviceId: Int
    ) {
        val lowLatency: Boolean get() = performanceMode == PERF_LOW_LATENCY
        val exclusive: Boolean get() = sharingMode == SHARING_EXCLUSIVE
        val burstMs: Double get() = framesPerBurst * 1000.0 / sampleRate.coerceAtLeast(8000)
        val bufferMs: Double get() = bufferFrames * 1000.0 / sampleRate.coerceAtLeast(8000)

        fun score(): Double {
            val perfScore = if (lowLatency) 10_000.0 else 0.0
            val shareScore = if (exclusive) 2_000.0 else 0.0
            val quadBonus = if (channels >= 4) 100.0 else 0.0
            val floatBonus = if (isFloat) 5.0 else 0.0
            return perfScore + shareScore + quadBonus + floatBonus - bufferMs * 12.0 - burstMs * 16.0
        }
    }

    // 4096 frames x 4 channels x 4 bytes (float32) = 64 KB preallocated direct buffer.
    private val maxFrames = 4096
    private val directBuffer: ByteBuffer = ByteBuffer
        .allocateDirect(maxFrames * 4 * 4)
        .order(ByteOrder.nativeOrder())

    @Volatile
    private var handle: Long = 0L

    @Volatile
    var metrics: Metrics? = null
        private set

    fun openCandidate(
        deviceId: Int,
        channels: Int,
        sampleRate: Int,
        isFloat: Boolean,
        sharingMode: Int,
        usage: Int,
        profile: Int = PROFILE_DIRECT
    ): Metrics? {
        if (!AAudioNative.loaded) return null
        val out = IntArray(9)
        val h = AAudioNative.nativeOpen(
            this, directBuffer, maxFrames, deviceId, channels, sampleRate, isFloat, sharingMode, usage, profile, out
        )
        if (h == 0L) return null
        return Metrics(
            handle = h,
            sampleRate = out[0],
            channels = out[1],
            isFloat = out[2] != 0,
            performanceMode = out[3],
            sharingMode = out[4],
            framesPerBurst = out[5],
            bufferFrames = out[6],
            capacityFrames = out[7],
            deviceId = out[8]
        )
    }

    fun closeCandidate(m: Metrics) {
        if (m.handle != 0L) AAudioNative.nativeClose(m.handle)
    }

    fun start(chosen: Metrics): Boolean {
        if (chosen.handle == 0L) return false
        metrics = chosen
        handle = chosen.handle
        val res = AAudioNative.nativeStart(chosen.handle)
        if (res != 0) {
            close()
            return false
        }
        return true
    }

    fun pollStats(playing: Boolean, out: IntArray): Boolean {
        synchronized(this) {
            val h = handle
            if (h == 0L) return false
            AAudioNative.nativePollStats(h, playing, out)
        }
        return true
    }

    fun close() = synchronized(this) {
        val h = handle
        handle = 0L
        metrics = null
        if (h != 0L) AAudioNative.nativeClose(h)
    }

    /** Called directly on AAudio's SCHED_FIFO audio thread via JNI. */
    @Suppress("unused")
    fun onRenderAudio(frames: Int, channels: Int, isFloat: Boolean) {
        renderCallback(frames, channels, isFloat, directBuffer)
    }

    /** Called from AAudio's error thread if the stream disconnects (USB unplugged, etc.). */
    @Suppress("unused")
    fun onStreamDisconnected() {
        disconnectCallback()
    }

    companion object {
        const val SHARING_EXCLUSIVE = 0
        const val SHARING_SHARED = 1
        const val PERF_NONE = 10
        const val PERF_LOW_LATENCY = 12
        const val USAGE_MEDIA = 1
        const val USAGE_GAME = 14
        const val PROFILE_DIRECT = 0
        const val PROFILE_USB = 1
        const val PROFILE_BLUETOOTH = 2

        val isSupported: Boolean get() = AAudioNative.loaded
    }
}
