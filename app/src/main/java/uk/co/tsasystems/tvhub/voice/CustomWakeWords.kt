package uk.co.tsasystems.tvhub.voice

import android.content.Context
import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
import uk.co.tsasystems.tvhub.ha.HaApi
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Custom wake words offered by Home Assistant: microWakeWord models placed in HA's
 * config/custom_wake_words folder are announced to satellites with a download URL.
 * The TV downloads a model only when it's chosen, and checks it against HA's SHA-256.
 */
object CustomWakeWords {
    private const val TAG = "CustomWakeWords"

    data class Offer(
        val id: String,
        val phrase: String,
        val languages: List<String>,
        val type: String,
        val size: Int,
        val hash: String,
        val url: String,
    )

    /** What Home Assistant offered in its last configuration request. */
    val offers = ConcurrentHashMap<String, Offer>()
    private val downloading = ConcurrentHashMap.newKeySet<String>()

    fun offer(list: List<Offer>) {
        offers.clear()
        for (o in list) if (o.type == "micro" && o.id.matches(Regex("[A-Za-z0-9_.-]+"))) offers[o.id] = o
    }

    private fun isCurrent(context: Context, o: Offer): Boolean {
        val f = File(WakeWordModel.customDir(context), "${o.id}.tflite")
        return f.exists() && File(WakeWordModel.customDir(context), "${o.id}.json").exists() &&
            (o.hash.isBlank() || sha256(f.readBytes()).equals(o.hash, ignoreCase = true))
    }

    /** Downloads any of [ids] that HA offered and the TV doesn't have yet, then calls [done] once if anything changed. */
    fun ensure(context: Context, ids: List<String>, done: () -> Unit) {
        val needed = ids.mapNotNull { offers[it] }.filter { !isCurrent(context, it) && downloading.add(it.id) }
        if (needed.isEmpty()) return
        thread(name = "wakeword-download", isDaemon = true) {
            var changed = false
            for (o in needed) {
                try {
                    download(context, o)
                    changed = true
                    Log.i(TAG, "Downloaded custom wake word ${o.id} (${o.phrase})")
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't download wake word ${o.id}: ${e.message}")
                } finally {
                    downloading.remove(o.id)
                }
            }
            if (changed) done()
        }
    }

    private fun get(url: String): ByteArray {
        HaApi.http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) error("HTTP ${r.code} for $url")
            return r.body?.bytes() ?: error("Empty response")
        }
    }

    private fun download(context: Context, o: Offer) {
        val json = String(get(o.url), Charsets.UTF_8)
        val config = JSONObject(json)
        require(config.has("micro")) { "Not a microWakeWord model" }
        val modelName = config.optString("model").ifBlank { "${o.id}.tflite" }
        val modelUrl = o.url.toHttpUrlOrNull()?.resolve(modelName)?.toString() ?: error("Bad model URL")
        val model = get(modelUrl)
        if (o.size > 0 && model.size != o.size) error("Size mismatch (${model.size} vs ${o.size})")
        if (o.hash.isNotBlank() && !sha256(model).equals(o.hash, ignoreCase = true)) error("Checksum mismatch")
        val dir = WakeWordModel.customDir(context)
        // Keep the phrase HA showed, so the options match on both sides.
        config.put("wake_word", o.phrase)
        File(dir, "${o.id}.tflite.part").apply { writeBytes(model); renameTo(File(dir, "${o.id}.tflite")) }
        File(dir, "${o.id}.json").writeText(config.toString())
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
