package io.github.timotheegrollier.flx4pocket

import kotlin.math.roundToInt

/**
 * A whole track as 16-bit stereo PCM, filled from its start by a background
 * decoder a few seconds after loading. Once a frame is in, a jump to it (hot
 * cue, loop, beat jump, needle) plays at once: no codec seek, no gap.
 *
 * About 10 MB a minute on the Java heap: the manifest asks for a large heap, so
 * two long tracks fit. Storage is split in small chunks allocated as decoding
 * progresses: no giant contiguous allocation on the heap (which could trigger
 * a long GC pause right in the middle of a set), and a track that cannot fit
 * or hits OutOfMemory keeps streaming instead of failing.
 *
 * One writer thread, one reader thread (the mixer). Android-free.
 */
class TrackBuffer(val sampleRate: Int, private val capacityFrames: Int) {

    // 2048 frames = 8 KB of 16-bit stereo per chunk, below Android's large-object
    // threshold so chunks stay cheap to allocate and to free.
    private val chunks = arrayOfNulls<ShortArray>((capacityFrames + CHUNK_FRAMES - 1) / CHUNK_FRAMES)

    private val weights = FloatArray(Sinc.TAPS)

    /** Frames decoded so far, from frame 0; published after their samples. */
    @Volatile
    var frames = 0
        private set

    /** Set once the decoder reached the end of the file. */
    @Volatile
    var complete = false

    /** Appends interleaved stereo; false when it did not all fit. */
    fun append(stereo: FloatArray, count: Int): Boolean {
        val first = frames
        val n = minOf(count, capacityFrames - first)
        var added = 0
        while (added < n) {
            val frame = first + added
            val chunkIndex = frame shr CHUNK_SHIFT
            val chunk = chunks[chunkIndex] ?: try {
                val length = minOf(CHUNK_FRAMES, capacityFrames - (chunkIndex shl CHUNK_SHIFT)) * 2
                ShortArray(length).also { chunks[chunkIndex] = it }
            } catch (_: OutOfMemoryError) {
                frames = first + added
                return false
            }
            val inChunk = frame and CHUNK_MASK
            val take = minOf(n - added, CHUNK_FRAMES - inChunk)
            var src = added * 2
            var dst = inChunk * 2
            val end = dst + take * 2
            while (dst < end) {
                chunk[dst++] = (stereo[src++] * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
            }
            added += take
        }
        frames = first + n
        return n == count
    }

    fun has(frame: Double): Boolean = frame >= 0.0 && frame + 1.0 < frames

    /** Same interpolation as [PcmRing.sample]; false until [frame] is decoded. One reader thread at a time. */
    fun sample(frame: Double, out: FloatArray): Boolean {
        val available = frames
        if (!(frame >= 0.0 && frame + 1.0 < available)) return false
        val index = frame.toInt()
        val t = (frame - index).toFloat()
        if (t == 0f) { // a whole frame: the sample itself
            val chunk = chunks[index shr CHUNK_SHIFT] ?: return false
            val at = (index and CHUNK_MASK) shl 1
            out[0] = chunk[at] / 32768f
            out[1] = chunk[at + 1] / 32768f
            return true
        }
        Sinc.weigh(t, weights)
        val last = available - 1
        var left = 0f
        var right = 0f
        for (k in 0 until Sinc.TAPS) {
            // Edges reuse the end frame.
            val f = (index + k - Sinc.BEFORE).coerceIn(0, last)
            val chunk = chunks[f shr CHUNK_SHIFT] ?: continue
            val at = (f and CHUNK_MASK) shl 1
            left += chunk[at] / 32768f * weights[k]
            right += chunk[at + 1] / 32768f * weights[k]
        }
        out[0] = left
        out[1] = right
        return true
    }

    private companion object {
        const val CHUNK_SHIFT = 11
        const val CHUNK_FRAMES = 1 shl CHUNK_SHIFT // 2048 frames, ~43 ms at 48 kHz
        const val CHUNK_MASK = CHUNK_FRAMES - 1
    }
}
