package uk.co.tsasystems.tvhub.sendspin

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.pow

/**
 * Plays Sendspin PCM on time: each chunk starts when its server timestamp, translated by the
 * time filter, comes round. Big errors (start, seek, underrun) snap by dropping audio or
 * inserting silence; small drift is corrected one frame at a time, which is inaudible.
 */
class AudioOut(
    /** Server timestamp (µs) to local monotonic time (µs). */
    private val toLocal: (Long) -> Long,
) {
    private class Chunk(val serverUs: Long, val data: ByteArray, val offset: Int)

    private val lock = Object()
    private val queue = ArrayDeque<Chunk>()
    @Volatile private var running = false
    @Volatile private var generation = 0
    private var track: AudioTrack? = null
    private var sampleRate = 48_000
    private var channels = 2
    private var bitDepth = 16
    private var frameBytes = 4
    private var written = 0L
    private var needSnap = true
    private var latencyUs = 20_000L
    private var volume = 1f
    private var outputDelayUs = 0L

    fun setOutputDelay(ms: Int) { outputDelayUs = ms * 1000L }

    /** Volume 0-100 as perceived loudness; amplitude = (v/100)^1.5, as the spec suggests. */
    fun setVolume(v: Int, muted: Boolean) {
        volume = if (muted) 0f else (v.coerceIn(0, 100) / 100.0).pow(1.5).toFloat()
        track?.setVolume(volume)
    }

    fun start(rate: Int, ch: Int, bits: Int) {
        synchronized(lock) {
            val same = track != null && rate == sampleRate && ch == channels && bits == bitDepth
            sampleRate = rate; channels = ch; bitDepth = bits
            frameBytes = ch * 2 // 24-bit input is converted to 16-bit
            if (!same) {
                releaseTrack()
                track = buildTrack()
                written = 0
                needSnap = true
            }
            if (!running) {
                running = true
                val gen = ++generation
                thread(isDaemon = true, name = "sendspin-audio", priority = Thread.MAX_PRIORITY) { loop(gen) }
            }
        }
    }

    fun enqueue(serverUs: Long, data: ByteArray, offset: Int) {
        synchronized(lock) {
            if (!running) return
            queue.addLast(Chunk(serverUs, data, offset))
            lock.notifyAll()
        }
    }

    /** Clears buffered audio: everything, or only from [fromServerUs] on. */
    fun clear(fromServerUs: Long? = null) {
        synchronized(lock) {
            if (fromServerUs != null) {
                queue.removeAll { it.serverUs >= fromServerUs }
                return
            }
            queue.clear()
            track?.let { t -> runCatching { t.pause(); t.flush(); t.play() } }
            written = 0
            needSnap = true
        }
    }

    fun stop() {
        synchronized(lock) {
            running = false
            generation++
            queue.clear()
            releaseTrack()
            lock.notifyAll()
        }
    }

    private fun buildTrack(): AudioTrack {
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val size = maxOf(min * 2, sampleRate * frameBytes / 8) // about 125 ms
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
            )
            .setBufferSizeInBytes(size)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.setVolume(volume); it.play() }
    }

    private fun releaseTrack() {
        track?.let { runCatching { it.pause(); it.flush(); it.release() } }
        track = null
    }

    private val stamp = AudioTimestamp()

    /** Local time (µs) at which frame [frame] of the track will play. */
    private fun playTime(t: AudioTrack, frame: Long): Long {
        val now = System.nanoTime() / 1000
        val pending = frame - (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL)
        if (pending <= sampleRate / 100) {
            // Ran dry: the next frame plays as soon as it's written, plus the output latency.
            needSnap = true
            return now + latencyUs
        }
        if (t.getTimestamp(stamp) && stamp.nanoTime > 0) {
            val at = stamp.nanoTime / 1000 + (frame - stamp.framePosition) * 1_000_000L / sampleRate
            latencyUs = (at - now - pending * 1_000_000L / sampleRate).coerceIn(0, 500_000)
            return at
        }
        return now + pending * 1_000_000L / sampleRate + latencyUs
    }

    private fun loop(gen: Int) {
        val silence = ByteArray(sampleRate * frameBytes / 10)
        while (true) {
            val chunk: Chunk
            val t: AudioTrack
            synchronized(lock) {
                while (running && gen == generation && queue.isEmpty()) lock.wait(100)
                if (!running || gen != generation) return
                chunk = queue.removeFirst()
                t = track ?: return
            }
            var pcm = chunk.data
            var off = chunk.offset
            var len = pcm.size - off
            if (bitDepth == 24) {
                pcm = to16(pcm, off); off = 0; len = pcm.size
            }
            len -= len % frameBytes
            if (len <= 0) continue
            val frames = len / frameBytes

            val target = toLocal(chunk.serverUs) - outputDelayUs
            val at = playTime(t, written)
            val err = at - target // > 0: we're late; < 0: early
            if (needSnap || abs(err) > 30_000) {
                needSnap = false
                if (err > 0) {
                    val drop = (err * sampleRate / 1_000_000L).toInt()
                    if (drop >= frames) continue // entirely late
                    off += drop * frameBytes; len -= drop * frameBytes
                } else if (err < -1_000) {
                    var gap = minOf(-err * sampleRate / 1_000_000L, sampleRate * 2L) * frameBytes
                    while (gap > 0) {
                        val n = minOf(gap, silence.size.toLong()).toInt()
                        val w = t.write(silence, 0, n)
                        if (w <= 0) break
                        written += w / frameBytes; gap -= w
                    }
                }
            } else if (err > 2_000 && frames > 200) {
                off += frameBytes; len -= frameBytes // drop one frame to catch up
            } else if (err < -2_000) {
                val w = t.write(pcm, off, frameBytes) // repeat one frame to wait
                if (w > 0) written += 1
            }
            var pos = off
            val end = off + len
            while (pos < end) {
                val w = t.write(pcm, pos, end - pos)
                if (w <= 0) break
                pos += w
                written += w / frameBytes
            }
        }
    }

    private fun to16(src: ByteArray, off: Int): ByteArray {
        val samples = (src.size - off) / 3
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            out[2 * i] = src[off + 3 * i + 1]
            out[2 * i + 1] = src[off + 3 * i + 2]
        }
        return out
    }

    companion object { private const val TAG = "SendspinAudio" }

    @Suppress("unused") private fun log(m: String) = Log.d(TAG, m)
}
