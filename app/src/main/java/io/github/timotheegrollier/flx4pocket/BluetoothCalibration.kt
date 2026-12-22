package io.github.timotheegrollier.flx4pocket

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.max

/**
 * Records the phone's microphone while the engine plays calibration bursts through the
 * Bluetooth speaker, then asks [BluetoothCalibrator] for the speaker's extra delay.
 * Blocking: run it on a worker thread. Needs the RECORD_AUDIO permission.
 */
object BluetoothCalibration {

    private const val RECORD_RATE = 44100

    /** Long enough for every burst plus the longest speaker delay the slider can set. */
    private const val RECORD_MS = 3600

    @SuppressLint("MissingPermission") // the caller checks and requests RECORD_AUDIO first
    fun measure(engine: AudioEngine): Int? {
        val minBuffer = AudioRecord.getMinBufferSize(
            RECORD_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferBytes = max(minBuffer, RECORD_RATE / 2)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                RECORD_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            )
        } catch (_: Exception) {
            null
        } ?: return null
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return null
        }
        val pcm = ShortArray(RECORD_RATE * RECORD_MS / 1000)
        var read = 0
        var startNs = 0L
        try {
            record.startRecording()
            startNs = System.nanoTime()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) return null
            if (!engine.startCalibration()) return null
            val chunk = 1024
            val slice = ShortArray(chunk)
            while (read < pcm.size) {
                val got = record.read(slice, 0, minOf(chunk, pcm.size - read))
                if (got <= 0) break
                System.arraycopy(slice, 0, pcm, read, got)
                read += got
            }
        } catch (_: Exception) {
            return null
        } finally {
            val emits = engine.stopCalibration()
            runCatching { record.stop() }
            record.release()
            if (read > 0) {
                val result = BluetoothCalibrator.estimateOffsetMs(
                    emitTimesNs = emits,
                    pcm = pcm,
                    pcmLength = read,
                    sampleRate = RECORD_RATE,
                    recordStartNs = startNs,
                    measuredMs = engine.latencyMs,
                    maxOffsetMs = 600
                )
                if (result != null) return result
            }
        }
        return null
    }
}
