package io.github.timotheegrollier.flx4pocket

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

/** What a [Deck] needs from a track: random access to interpolated PCM. */
interface PcmSource {
    val sampleRate: Int
    val durationSec: Double

    /** Reads the stereo frame at fractional index [frame]; false if it is not buffered. */
    fun sampleFrame(frame: Double, out: FloatArray): Boolean
    fun hasFrame(frame: Double): Boolean

    /** Asks for audio around [seconds]; frames become available asynchronously. */
    fun seek(seconds: Double)
    fun close()
}

/**
 * Streams a local audio file into a [PcmRing], and decodes the whole of it
 * into a [TrackBuffer] in the background.
 *
 * The streaming decoder runs on its own thread and stays a few seconds ahead
 * of the mixer's read position, so playback starts at once. A second decoder
 * fills the track buffer from the start at full speed; reads prefer it, so
 * once it is done every jump is instant and the streaming decoder stops. The
 * mixer never touches an extractor or codec, so nothing can block the output.
 */
class AudioSource(context: Context, private val uri: Uri) : PcmSource {

    private val appContext = context.applicationContext
    private val extractor = MediaExtractor()
    private val format: MediaFormat
    private val layout: PcmDecoder.Layout

    @Volatile
    override var sampleRate: Int = 44100
        private set

    override val durationSec: Double

    @Volatile
    var error: String? = null
        private set

    @Volatile
    private var ring: PcmRing

    private val seekRequestUs = AtomicLong(NO_SEEK)

    @Volatile
    private var track: TrackBuffer? = null

    @Volatile
    private var running = true
    private var thread: Thread? = null
    private var filler: Thread? = null
    private var stereo = FloatArray(0)

    init {
        try {
            extractor.setDataSource(context.applicationContext, uri, null)
            format = requireNotNull(PcmDecoder.selectAudioTrack(extractor)) { "No audio track" }
        } catch (e: Exception) {
            extractor.release()
            throw e
        }
        layout = PcmDecoder.Layout(format)
        sampleRate = layout.sampleRate
        durationSec = format.longOr(MediaFormat.KEY_DURATION, 0L) / 1_000_000.0
        ring = PcmRing(sampleRate, RING_SECONDS)
    }

    fun start() {
        if (thread != null || !running) return
        thread = Thread(::decodeLoop, "flx4-decode").apply { start() }
        filler = Thread(::fillLoop, "flx4-fill").apply { start() }
    }

    override fun seek(seconds: Double) {
        seekRequestUs.set((seconds.coerceAtLeast(0.0) * 1_000_000.0).toLong())
    }

    /** The whole-track buffer, when it holds this frame at the rate the deck reads. */
    private fun full(frame: Double): TrackBuffer? = track?.takeIf { it.sampleRate == sampleRate && it.has(frame) }

    override fun sampleFrame(frame: Double, out: FloatArray): Boolean =
        full(frame)?.sample(frame, out) ?: ring.sample(frame, out)

    override fun hasFrame(frame: Double): Boolean = full(frame) != null || ring.hasFrame(frame)

    override fun close() {
        running = false
        val worker = thread
        if (worker == null) {
            extractor.release()
            return
        }
        try {
            worker.join(800)
            filler?.join(800)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun fillLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        // Long files (DJ mixes) only stream beyond the memory budget, so far jumps there can still gap.
        if (durationSec <= 0.0 || durationSec > MAX_BUFFER_SECONDS) return
        var fits = true
        val reachedEnd = PcmDecoder.decode(appContext, uri) { stereo, frames, rate, _ ->
            val buffer = track ?: try {
                TrackBuffer(rate, bufferFrames(rate, durationSec)).also { track = it }
            } catch (_: OutOfMemoryError) {
                return@decode false // keep streaming only
            }
            fits = buffer.append(stereo, frames)
            running && fits
        }
        if (reachedEnd && fits && running) track?.complete = true
    }

    private fun decodeLoop() {
        var codec: MediaCodec? = null
        try {
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var nextPtsUs = 0L
            var basePtsUs = -1L
            var sequentialFrame = 0L
            var postSeek = false

            while (running) {
                if (track?.complete == true) break // the whole track is in memory now
                val seekUs = seekRequestUs.getAndSet(NO_SEEK)
                if (seekUs != NO_SEEK) {
                    if (seekUs == 0L) {
                        extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        codec.flush()
                        ring.reset(0L)
                        sequentialFrame = 0L
                        nextPtsUs = 0L
                        basePtsUs = -1L
                        postSeek = false
                    } else {
                        val anchorPts = if (basePtsUs >= 0L) basePtsUs else 0L
                        // PREVIOUS_SYNC: decoding starts at or before the target, and
                        // the ring drops what precedes it, so there is no silent gap.
                        extractor.seekTo(seekUs + anchorPts, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        codec.flush()
                        ring.reset(frameAt(seekUs))
                        nextPtsUs = seekUs
                        postSeek = true
                    }
                    inputDone = false
                    outputDone = false
                }
                if (outputDone || !ring.wantsData(sampleRate * AHEAD_SECONDS)) {
                    Thread.sleep(4)
                    continue
                }

                if (!inputDone) inputDone = PcmDecoder.queueInput(codec, extractor)
                val index = codec.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    layout.update(codec.outputFormat)
                    if (layout.sampleRate != sampleRate) {
                        ring = PcmRing(layout.sampleRate, RING_SECONDS)
                        sampleRate = layout.sampleRate
                    }
                } else if (index >= 0) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        buffer.limit(info.offset + info.size)
                        buffer.position(info.offset)
                        val frames = layout.frames(info.size)
                        if (stereo.size < frames * 2) stereo = FloatArray(frames * 2)
                        layout.toStereo(buffer, frames, stereo)
                        if (!postSeek) {
                            if (basePtsUs < 0L) basePtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                            ring.write(sequentialFrame, stereo, frames)
                            sequentialFrame += frames
                        } else {
                            // Compensate container/encoder initial PTS offset so PcmRing matches TrackBuffer & BpmAnalyzer sample-for-sample.
                            val base = basePtsUs.coerceAtLeast(0L)
                            val rawPtsUs = if (info.presentationTimeUs > 0L) info.presentationTimeUs - base else nextPtsUs
                            val ptsUs = rawPtsUs.coerceAtLeast(0L)
                            nextPtsUs = ptsUs + frames * 1_000_000L / sampleRate
                            ring.write(frameAt(ptsUs), stereo, frames)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    private fun frameAt(timeUs: Long): Long = (timeUs / 1_000_000.0 * sampleRate).roundToLong()

    companion object {
        private const val NO_SEEK = -1L

        /** Audio kept in memory per deck; what is behind the playhead serves loops and scratching. */
        private const val RING_SECONDS = 24
        private const val AHEAD_SECONDS = 6

        /** Longest track decoded whole: 15 min is about 160 MB at 48 kHz. */
        private const val MAX_BUFFER_SECONDS = 15 * 60

        /**
         * Frames a whole-track buffer may hold: the track, capped by its share of the heap.
         * Two decks take at most two fifths of the heap, so the rest (ring, analysis,
         * codecs) always fits and the collector is never pushed into long pauses
         * mid-set. A small heap simply buffers fewer minutes and streams beyond.
         */
        internal fun bufferFrames(rate: Int, durationSec: Double): Int {
            val heapShare = Runtime.getRuntime().maxMemory() / 5
            val budget = (heapShare / 4).coerceAtLeast(MIN_BUFFER_BYTES / 4).coerceAtMost(Int.MAX_VALUE.toLong())
            val wanted = ((durationSec + 1.0) * rate).toLong()
            return wanted.coerceAtMost(budget).toInt()
        }

        /** Never give a deck less than about a minute and a half of buffer, unless the heap cannot take it. */
        private const val MIN_BUFFER_BYTES = 16L * 1024 * 1024
    }
}
