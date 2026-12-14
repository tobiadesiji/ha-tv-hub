package uk.co.tsasystems.tvhub.music

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi

/**
 * Music Assistant's own API, for what Home Assistant doesn't pass on: the whole queue of a player
 * and jumping to a song in it. Music Assistant 2.7 and newer need a token for this, created in
 * Music Assistant and entered on the TV's admin page, where it can be removed at any time. The TV
 * never uses its Home Assistant sign-in for Music Assistant. Without a token, the TV shows only the
 * next song. Network calls block; use them off the main thread.
 */
object MaApi {
    private const val TAG = "MaApi"
    const val KEY_TOKEN = "ma_api_token"
    const val KEY_URL = "ma_url" // shared with opening Music Assistant's web app
    private val JSON = "application/json".toMediaType()

    data class QueueItem(
        val index: Int,
        val id: String,
        val title: String,
        val artist: String,
        val image: String?,
        val durationS: Int,
    )

    val hasToken: Boolean get() = Prefs.getRaw(KEY_TOKEN).isNotBlank()

    /** The server's address: set on the admin page, else the host the TV's speaker connection uses. */
    fun baseUrl(): String? {
        Prefs.getRaw(KEY_URL).trim().trimEnd('/').takeIf { it.startsWith("http") }?.let { return it }
        val ws = Prefs.getRaw("sendspin_last_server_url").ifBlank { Prefs.getRaw("sendspin_server_url") }
        val host = Regex("^wss?://([^/:]+)").find(ws)?.groupValues?.get(1) ?: return null
        return "http://$host:8095"
    }

    private fun parse(text0: String): Any {
        val text = text0.trim()
        return when {
            text.startsWith("{") -> JSONObject(text).let { o -> if (o.has("result")) o.opt("result") ?: "" else o }
            text.startsWith("[") -> JSONArray(text)
            else -> text // an empty 2xx reply still counts as success
        }
    }

    private fun call(command: String, args: JSONObject): Any? =
        viaToken(command, JSONObject().put("message_id", System.nanoTime().toString()).put("command", command).put("args", args))

    // ---------------------------------------------------------------- with a token

    private fun viaToken(command: String, body: JSONObject): Any? {
        val token = Prefs.getRaw(KEY_TOKEN).trim()
        val base = baseUrl()
        if (token.isBlank() || base == null) return null
        val req = Request.Builder().url("$base/api")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return runCatching {
            HaApi.http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    Log.w(TAG, "$command: HTTP ${r.code}")
                    return@use null
                }
                parse(r.body?.string().orEmpty())
            }
        }.onFailure { Log.w(TAG, "$command failed: ${it.message}") }.getOrNull()
    }

    /** A page of a player's queue, or null when the API can't be reached (no token, offline). */
    fun queueItems(queueId: String, offset: Int = 0, limit: Int = 100): List<QueueItem>? {
        val res = call("player_queues/items", JSONObject().put("queue_id", queueId).put("limit", limit).put("offset", offset))
        val arr = res as? JSONArray ?: (res as? JSONObject)?.optJSONArray("items") ?: return null
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val media = o.optJSONObject("media_item")
            val artists = media?.optJSONArray("artists")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name") } }
            val fullName = o.optString("name")
            val title = media?.optString("name")?.ifBlank { null } ?: fullName.substringAfter(" - ", fullName)
            val image = media?.optString("image")?.takeIf { it.startsWith("http") }
                ?: media?.optJSONObject("album")?.optString("image")?.takeIf { it.startsWith("http") }
                ?: o.optJSONObject("image")?.optString("path")?.takeIf { it.startsWith("http") }
            QueueItem(
                index = offset + i,
                id = o.optString("queue_item_id"),
                title = title,
                artist = artists?.joinToString(", ").orEmpty().ifBlank { fullName.substringBefore(" - ", "") },
                image = image,
                durationS = o.optInt("duration"),
            )
        }
    }

    /** Plays the song at [index] (or with [itemId]) in the queue. */
    fun playIndex(queueId: String, index: Int, itemId: String? = null): Boolean {
        val args = JSONObject().put("queue_id", queueId)
        if (!itemId.isNullOrBlank()) args.put("index", itemId) else args.put("index", index)
        return call("player_queues/play_index", args) != null // an empty 2xx reply counts as success
    }

    /** Checks the token and address (for the admin page). */
    fun test(): String {
        if (!hasToken) return "No token: the queue shows only the next song."
        val base = baseUrl() ?: return "Music Assistant's address isn't known yet"
        val body = JSONObject().put("message_id", "test").put("command", "info").put("args", JSONObject())
        val r = viaToken("info", body) ?: return "Couldn't reach Music Assistant at $base with this token"
        val version = (r as? JSONObject)?.optString("server_version").orEmpty()
        return "Connected to Music Assistant" + (if (version.isNotBlank()) " $version" else "") + " with the token"
    }

}
