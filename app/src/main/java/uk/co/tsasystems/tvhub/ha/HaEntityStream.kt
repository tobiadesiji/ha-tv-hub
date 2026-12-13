package uk.co.tsasystems.tvhub.ha

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs

/**
 * Live entity states over the HA WebSocket API (`subscribe_entities`), for the launcher tiles.
 * Only the entities passed to [watch] are subscribed, so traffic stays small.
 */
class HaEntityStream {
    private val TAG = "HaEntityStream"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _states = MutableStateFlow<Map<String, EntityState>>(emptyMap())
    val states: StateFlow<Map<String, EntityState>> = _states

    private var socket: WebSocket? = null
    private var watched: Set<String> = emptySet()
    private var reconnectJob: Job? = null
    private var active = false
    private var generation = 0

    @Synchronized
    fun watch(entityIds: Set<String>) {
        val ids = entityIds.filter { it.contains('.') }.toSet()
        if (ids == watched && socket != null) return
        watched = ids
        active = true
        reconnect(0)
    }

    @Synchronized
    fun stop() {
        active = false
        generation++
        _states.value = emptyMap()
        reconnectJob?.cancel()
        socket?.close(1000, null)
        socket = null
    }

    @Synchronized
    private fun reconnect(delayMs: Long) {
        reconnectJob?.cancel()
        socket?.close(1000, null)
        socket = null
        val gen = ++generation
        _states.value = emptyMap()
        if (!active || watched.isEmpty() || !Prefs.haConfigured) return
        reconnectJob = scope.launch {
            delay(delayMs)
            open(gen)
        }
    }

    @Synchronized
    private fun open(gen: Int) {
        if (gen != generation || !active) return
        val (base, token) = synchronized(Prefs) { Prefs.haUrl to Prefs.haToken }
        if (base.isBlank() || token.isBlank()) return
        val wsUrl = base.replaceFirst("http", "ws") + "/api/websocket"
        val req = Request.Builder().url(wsUrl).build()
        val ids = watched
        socket = HaApi.signInClient.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                synchronized(this@HaEntityStream) {
                if (gen != generation) return
                try {
                    handle(webSocket, JSONObject(text), ids, token)
                } catch (e: Exception) {
                    Log.w(TAG, "Bad message", e)
                }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WebSocket failed: ${t.message}")
                synchronized(this@HaEntityStream) { if (gen == generation && active) reconnect(10_000) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(this@HaEntityStream) { if (gen == generation && active) reconnect(10_000) }
            }
        })
    }

    private fun handle(ws: WebSocket, msg: JSONObject, ids: Set<String>, token: String) {
        when (msg.optString("type")) {
            "auth_required" -> ws.send(JSONObject().put("type", "auth").put("access_token", token).toString())
            "auth_ok" -> ws.send(
                JSONObject()
                    .put("id", 1)
                    .put("type", "subscribe_entities")
                    .put("entity_ids", JSONArray(ids.toList()))
                    .toString()
            )
            "auth_invalid" -> Log.w(TAG, "HA rejected the token")
            "event" -> applyEvent(msg.optJSONObject("event") ?: return)
        }
    }

    /** Applies HA's compressed state format: a = added, c = changed (+/-), r = removed. */
    private fun applyEvent(ev: JSONObject) {
        val next = _states.value.toMutableMap()
        ev.optJSONObject("a")?.let { added ->
            for (id in added.keys()) {
                val s = added.getJSONObject(id)
                next[id] = EntityState(id, s.optString("s"), s.optJSONObject("a") ?: JSONObject())
            }
        }
        ev.optJSONObject("c")?.let { changed ->
            for (id in changed.keys()) {
                val diff = changed.getJSONObject(id)
                val cur = next[id] ?: EntityState(id, "", JSONObject())
                var state = cur.state
                val attrs = JSONObject(cur.attributes.toString())
                diff.optJSONObject("+")?.let { plus ->
                    if (plus.has("s")) state = plus.optString("s")
                    plus.optJSONObject("a")?.let { a -> for (k in a.keys()) attrs.put(k, a.get(k)) }
                }
                diff.optJSONObject("-")?.optJSONArray("a")?.let { removed ->
                    for (i in 0 until removed.length()) attrs.remove(removed.optString(i))
                }
                next[id] = EntityState(id, state, attrs)
            }
        }
        ev.optJSONArray("r")?.let { removed ->
            for (i in 0 until removed.length()) next.remove(removed.optString(i))
        }
        _states.value = next
    }
}
