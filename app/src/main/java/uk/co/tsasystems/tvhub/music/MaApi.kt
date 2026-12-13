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
 * and jumping to a song in it.
 *
 * When Music Assistant runs as a Home Assistant add-on, the TV reaches it through Home Assistant's
 * ingress with the sign-in it already has (Music Assistant trusts users who come through ingress).
 * Otherwise Music Assistant 2.7 and newer need a token, entered on the TV's admin page. Without
 * either, the TV shows only the next song. Network calls block; use them off the main thread.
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

    // ---------------------------------------------------------------- through Home Assistant

    /** The add-on's ingress path ("/api/hassio_ingress/…"), "" if Music Assistant isn't an add-on. */
    @Volatile private var ingressEntry: String? = null
    @Volatile private var ingressSession: Pair<String, Long>? = null

    private fun ws(msg: JSONObject): Any? = runCatching { uk.co.tsasystems.tvhub.ha.HaAuth.wsAll(listOf(msg)).first() }
        .onFailure { Log.w(TAG, "${msg.optString("type")} ${msg.optString("endpoint")}: ${it.message}") }.getOrNull()

    private fun ingressEntry(): String? {
        ingressEntry?.let { return it.ifBlank { null } }
        val panels = ws(JSONObject().put("type", "get_panels")) as? JSONObject ?: return null
        var slug: String? = null
        for (key in panels.keys()) {
            val addon = panels.optJSONObject(key)?.optJSONObject("config")?.optString("addon").orEmpty()
            if (addon.endsWith("music_assistant") || addon.endsWith("music_assistant_beta")) slug = addon
        }
        if (slug == null) { ingressEntry = ""; return null }
        val info = ws(JSONObject().put("type", "supervisor/api").put("endpoint", "/addons/$slug/info").put("method", "get")) as? JSONObject
        val entry = info?.optString("ingress_entry").orEmpty()
        ingressEntry = entry
        return entry.ifBlank { null }
    }

    /** An ingress session for the TV's Home Assistant user (they last 15 minutes; renewed at 10). */
    private fun ingressSession(renew: Boolean = false): String? {
        val now = System.currentTimeMillis()
        ingressSession?.let { (id, at) -> if (!renew && now - at < 10 * 60_000) return id }
        val res = ws(JSONObject().put("type", "supervisor/api").put("endpoint", "/ingress/session").put("method", "post")) as? JSONObject
        val id = res?.optString("session")?.ifBlank { null } ?: return null
        ingressSession = id to now
        return id
    }

    private fun viaIngress(body: JSONObject, retried: Boolean = false): Any? {
        if (!Prefs.haConfigured) return null
        val entry = ingressEntry() ?: return null
        val session = ingressSession(renew = retried) ?: return null
        val req = Request.Builder().url(Prefs.haUrl.trimEnd('/') + entry.trimEnd('/') + "/api")
            .header("Cookie", "ingress_session=$session")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return runCatching {
            HaApi.http.newCall(req).execute().use { r ->
                when {
                    r.code == 401 && !retried -> null.also { ingressSession = null }
                    !r.isSuccessful -> { Log.w(TAG, "ingress ${body.optString("command")}: HTTP ${r.code}"); null }
                    else -> parse(r.body?.string().orEmpty())
                }
            }
        }.onFailure { Log.w(TAG, "ingress ${body.optString("command")} failed: ${it.message}") }.getOrNull()
            ?: if (!retried && ingressSession == null) viaIngress(body, retried = true) else null
    }

    /** True when the TV reaches Music Assistant through Home Assistant (no token needed). */
    val viaHomeAssistant: Boolean get() = !ingressEntry.isNullOrBlank()

    private fun parse(text0: String): Any {
        val text = text0.trim()
        return when {
            text.startsWith("{") -> JSONObject(text).let { o -> if (o.has("result")) o.opt("result") ?: "" else o }
            text.startsWith("[") -> JSONArray(text)
            else -> text // an empty 2xx reply still counts as success
        }
    }

    private fun call(command: String, args: JSONObject): Any? {
        val body0 = JSONObject().put("message_id", System.nanoTime().toString()).put("command", command).put("args", args)
        viaIngress(body0)?.let { return it }
        return viaToken(command, body0)
    }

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
        val body = JSONObject().put("message_id", "test").put("command", "info").put("args", JSONObject())
        val v = { r: Any? -> (r as? JSONObject)?.optString("server_version").orEmpty().let { if (it.isBlank()) "" else " $it" } }
        viaIngress(body)?.let { return "Connected to Music Assistant${v(it)} through Home Assistant: no token needed" }
        if (!hasToken) {
            return if (ingressEntry().isNullOrBlank()) "Music Assistant isn't a Home Assistant add-on here, so the TV needs a token for the whole queue"
            else "Home Assistant didn't let the TV through to Music Assistant (its user may need to be an administrator). A token works instead."
        }
        val base = baseUrl() ?: return "Music Assistant's address isn't known yet"
        val r = viaToken("info", body) ?: return "Couldn't reach Music Assistant at $base with this token"
        return "Connected to Music Assistant${v(r)} with the token"
    }
}
