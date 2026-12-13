package uk.co.tsasystems.tvhub.launcher

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import uk.co.tsasystems.tvhub.ha.HaApi

/**
 * Artwork for cards, decoded at the size it is shown and kept in a small memory cache.
 *
 * Music services hand out 1000×1000 or larger covers. Decoding those full size for every card
 * costs about 4 MB each, which makes slower TVs (such as the Chromecast with Google TV) stutter
 * and collect garbage constantly while a row scrolls.
 */
object ArtCache {
    private val cache = object : LruCache<String, Bitmap>(maxBytes()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    /** Only a few downloads at once, so a fast scroll doesn't queue dozens of decodes. */
    private val gate = Semaphore(3)

    private fun maxBytes(): Int {
        val heap = Runtime.getRuntime().maxMemory()
        return (heap / 8).coerceIn(8L * 1024 * 1024, 32L * 1024 * 1024).toInt()
    }

    /** Asks image services that support it for a smaller picture. */
    internal fun sized(url: String, px: Int): String =
        // Apple Music: .../1000x1000bb.jpg
        Regex("/(\\d{3,4})x(\\d{3,4})(bb|SC[^/]*)\\.(jpg|png|webp)").find(url)?.let { m ->
            val n = maxOf(px, 120)
            url.replaceRange(m.range, "/${n}x${n}bb.${m.groupValues[4]}")
        } ?: url

    fun cached(url: String, px: Int): ImageBitmap? = cache.get("$px|$url")?.asImageBitmap()

    suspend fun load(url: String, px: Int): ImageBitmap? {
        val key = "$px|$url"
        cache.get(key)?.let { return it.asImageBitmap() }
        return withContext(Dispatchers.IO) {
            gate.withPermit {
                cache.get(key)?.let { return@withPermit it }
                runCatching {
                    HaApi.http.newCall(HaApi.resource(sized(url, px)).build()).execute().use { r ->
                        if (!r.isSuccessful) return@use null
                        val bytes = r.body?.bytes() ?: return@use null
                        decode(bytes, px)
                    }
                }.getOrNull()?.also { cache.put(key, it) }
            }?.asImageBitmap()
        }
    }

    private fun decode(bytes: ByteArray, px: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= px && bounds.outHeight / (sample * 2) >= px) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565 // covers have no transparency; half the memory
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }
}
