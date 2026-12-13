package uk.co.tsasystems.tvhub.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.sqrt

/**
 * 16 kHz mono 16-bit microphone capture. Calls [onFrame] with every 10 ms frame (160 samples)
 * on its own thread.
 */
class AudioCapture(private val onFrame: (ShortArray, Int) -> Unit) {

    companion object {
        private const val TAG = "AudioCapture"
        const val SAMPLE_RATE = 16000
        const val FRAME = 160

        fun hasPermission(context: Context) =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        /** True if the device reports a microphone (built-in, USB or Bluetooth). */
        fun hasMicrophone(context: Context): Boolean {
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)) {
                val am = context.getSystemService(AudioManager::class.java) ?: return false
                return am.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC || it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                }
            }
            return true
        }
    }

    @Volatile private var running = false
    private var thread: Thread? = null

    /** Recent input level 0..1, for the on-screen indicator. */
    @Volatile var level = 0f
        private set

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(context: Context): Boolean {
        if (running) return true
        if (!hasPermission(context)) {
            Log.w(TAG, "No RECORD_AUDIO permission")
            return false
        }
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, SAMPLE_RATE / 5 * 2),
            )
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord failed", e)
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            Log.w(TAG, "AudioRecord not initialised")
            return false
        }
        running = true
        thread = Thread({
            val buf = ShortArray(FRAME * 10)
            try {
                record.startRecording()
                while (running) {
                    var filled = 0
                    while (filled < buf.size && running) {
                        val n = record.read(buf, filled, buf.size - filled)
                        if (n < 0) error("Microphone read failed ($n)")
                        if (n == 0) { Thread.sleep(10); continue }
                        filled += n
                    }
                    if (filled < buf.size) continue
                    var sum = 0.0
                    for (s in buf) sum += (s * s).toDouble()
                    level = (sqrt(sum / buf.size) / 6000.0).toFloat().coerceIn(0f, 1f)
                    var off = 0
                    while (running && off + FRAME <= buf.size) {
                        onFrame(buf, off)
                        off += FRAME
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Capture stopped: ${e.message}")
            } finally {
                runCatching { record.stop() }
                record.release()
                level = 0f
                running = false
            }
        }, "audio-capture").apply { priority = Thread.MAX_PRIORITY; start() }
        return true
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
        level = 0f
    }
}
