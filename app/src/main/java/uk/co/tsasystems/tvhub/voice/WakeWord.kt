package uk.co.tsasystems.tvhub.voice

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** TensorFlow's micro audio frontend (native, see app/src/main/cpp). 10 ms in, 40 features out. */
class MicroFrontend : AutoCloseable {
    companion object {
        init {
            System.loadLibrary("microfrontend")
        }

        @JvmStatic private external fun nativeCreate(): Long
        @JvmStatic private external fun nativeFree(ptr: Long)
        @JvmStatic private external fun nativeReset(ptr: Long)
        @JvmStatic private external fun nativeProcess(ptr: Long, samples: ShortArray, offset: Int, count: Int, out: IntArray): Int
    }

    private var ptr = nativeCreate()
    private val out = IntArray(64)

    /** Returns 40 features (as the models expect, already divided by 25.6) or null. */
    fun process(samples: ShortArray, offset: Int): FloatArray? {
        if (ptr == 0L) return null
        val n = nativeProcess(ptr, samples, offset, 160, out)
        if (n <= 0) return null
        return FloatArray(n) { out[it] * 0.0390625f }
    }

    fun reset() {
        if (ptr != 0L) nativeReset(ptr)
    }

    override fun close() {
        if (ptr != 0L) nativeFree(ptr)
        ptr = 0
    }
}

/**
 * A microWakeWord model: bundled (assets/wakeword/<id>.json + .tflite) or a custom one that
 * Home Assistant offered from its custom_wake_words folder (downloaded to files/wakeword/).
 */
data class WakeWordModel(
    val id: String,
    val phrase: String,
    val probabilityCutoff: Float,
    val slidingWindow: Int,
    val languages: List<String>,
    /** Downloaded model file; null for bundled models. */
    val file: java.io.File? = null,
) {
    fun readModel(context: Context): ByteArray =
        file?.readBytes() ?: context.assets.open("wakeword/$id.tflite").use { it.readBytes() }

    companion object {
        val IDS = listOf("okay_nabu", "hey_jarvis", "hey_mycroft", "alexa")

        fun customDir(context: Context) = java.io.File(context.filesDir, "wakeword").apply { mkdirs() }

        private fun parse(id: String, json: String, file: java.io.File?): WakeWordModel {
            val o = JSONObject(json)
            val micro = o.getJSONObject("micro")
            val langs = o.optJSONArray("trained_languages")
            return WakeWordModel(
                id = id,
                phrase = o.optString("wake_word", id),
                probabilityCutoff = micro.optDouble("probability_cutoff", 0.97).toFloat(),
                slidingWindow = micro.optInt("sliding_window_size", 5),
                languages = if (langs == null) listOf("en") else (0 until langs.length()).map { langs.optString(it) },
                file = file,
            )
        }

        fun load(context: Context, id: String): WakeWordModel? = runCatching {
            if (id in IDS) {
                parse(id, context.assets.open("wakeword/$id.json").bufferedReader().use { it.readText() }, null)
            } else {
                val dir = customDir(context)
                val model = java.io.File(dir, "$id.tflite")
                parse(id, java.io.File(dir, "$id.json").readText(), model.takeIf { it.exists() } ?: return null)
            }
        }.getOrNull()

        /** Bundled models plus custom models already downloaded. */
        fun all(context: Context): List<WakeWordModel> {
            val custom = customDir(context).listFiles { f -> f.name.endsWith(".json") }
                ?.map { it.name.removeSuffix(".json") }?.sorted().orEmpty()
            return (IDS + custom.filter { it !in IDS }).mapNotNull { load(context, it) }
        }
    }
}

/**
 * Streaming microWakeWord detector, following the reference implementation (rhasspy/pymicro-wakeword
 * and ESPHome's micro_wake_word): features are quantised with the model's input scale, fed `stride`
 * frames at a time, and the output probability is averaged over the model's sliding window.
 */
class WakeWordDetector(private val context: Context, val model: WakeWordModel, sensitivity: Int = 0) : AutoCloseable {

    companion object {
        private const val TAG = "WakeWord"
    }

    private val modelBytes: ByteBuffer = run {
        val bytes = model.readModel(context)
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply { put(bytes); rewind() }
    }

    private var interpreter: Interpreter = Interpreter(modelBytes, Interpreter.Options().setNumThreads(1))
    private val stride: Int
    private val inScale: Float
    private val inZero: Int
    private val outScale: Float
    private val outZero: Int
    private val input: ByteBuffer
    private val output: ByteBuffer
    private val frames = ArrayList<FloatArray>()
    private val probs = ArrayDeque<Float>()

    /** Sensitivity -10..+10 moves the model's cutoff in small steps (positive = triggers more easily). */
    private val cutoff: Float = (model.probabilityCutoff - sensitivity * 0.005f).coerceIn(0.5f, 0.995f)

    /** Last averaged probability, for the admin page's meter. */
    @Volatile
    var lastProbability = 0f
        private set

    init {
        val inT = interpreter.getInputTensor(0)
        val outT = interpreter.getOutputTensor(0)
        stride = inT.shape().getOrElse(1) { 3 }
        inScale = inT.quantizationParams().scale
        inZero = inT.quantizationParams().zeroPoint
        outScale = outT.quantizationParams().scale
        outZero = outT.quantizationParams().zeroPoint
        input = ByteBuffer.allocateDirect(inT.numBytes()).order(ByteOrder.nativeOrder())
        output = ByteBuffer.allocateDirect(outT.numBytes()).order(ByteOrder.nativeOrder())
        Log.i(TAG, "Loaded ${model.id}: stride=$stride cutoff=$cutoff")
    }

    /** Feeds one 40-feature frame; returns true when the wake word is detected. */
    fun process(features: FloatArray): Boolean {
        frames += features
        if (frames.size < stride) return false

        input.clear()
        for (f in frames) for (v in f) {
            val q = (v / inScale + inZero).roundToInt().coerceIn(-128, 127)
            input.put(q.toByte())
        }
        frames.clear()
        input.rewind()
        output.clear()
        interpreter.run(input, output)
        output.rewind()
        val raw = output.get().toInt() and 0xFF // uint8 output
        val p = (raw - outZero) * outScale

        probs.addLast(p)
        while (probs.size > model.slidingWindow) probs.removeFirst()
        if (probs.size < model.slidingWindow) return false
        val mean = probs.sum() / probs.size
        lastProbability = mean
        return mean > cutoff
    }

    /** Clears the model's internal state (it streams), e.g. after a detection. */
    fun reset() {
        frames.clear()
        probs.clear()
        lastProbability = 0f
        interpreter.close()
        modelBytes.rewind()
        interpreter = Interpreter(modelBytes, Interpreter.Options().setNumThreads(1))
    }

    override fun close() {
        interpreter.close()
    }
}
