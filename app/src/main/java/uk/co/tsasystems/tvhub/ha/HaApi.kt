package uk.co.tsasystems.tvhub.ha

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs
import java.util.concurrent.TimeUnit

data class EntityState(val entityId: String, val state: String, val attributes: JSONObject) {
    val friendlyName: String get() = attributes.optString("friendly_name").ifBlank { entityId }
    val isOn: Boolean
        get() = state in setOf("on", "open", "playing", "home", "unlocked", "heat", "cool", "heat_cool")
}

/** Small Home Assistant REST client. */
object HaApi {
    private const val TAG = "HaApi"
    private val JSON = "application/json".toMediaType()

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    fun resource(target: String): Request.Builder = synchronized(Prefs) {
        HaOrigin.resource(target, Prefs.haUrl, Prefs.haToken)
    }

    // A WebSocket authenticates after the handshake. Never follow a redirect with that token.
    internal val signInClient = http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    suspend fun callService(domain: String, service: String, data: JSONObject = JSONObject()): Boolean =
        withContext(Dispatchers.IO) {
            if (!Prefs.haConfigured) return@withContext false
            try {
                val req = resource("/api/services/$domain/$service")
                    .post(data.toString().toRequestBody(JSON))
                    .build()
                http.newCall(req).execute().use { it.isSuccessful }
            } catch (e: Exception) {
                Log.w(TAG, "callService $domain.$service failed", e)
                false
            }
        }

    suspend fun getState(entityId: String): EntityState? = withContext(Dispatchers.IO) {
        if (!Prefs.haConfigured || entityId.isBlank()) return@withContext null
        try {
            http.newCall(resource("/api/states/$entityId").get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val o = JSONObject(resp.body?.string() ?: return@use null)
                EntityState(o.getString("entity_id"), o.optString("state"), o.optJSONObject("attributes") ?: JSONObject())
            }
        } catch (e: Exception) {
            Log.w(TAG, "getState $entityId failed", e)
            null
        }
    }

    /** Renders a template in Home Assistant. Blocking; returns null on failure. */
    fun templateBlocking(template: String): String? {
        if (!Prefs.haConfigured) return null
        return try {
            val req = resource("/api/template").post(JSONObject().put("template", template).toString().toRequestBody(JSON)).build()
            http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
        } catch (e: Exception) {
            Log.w(TAG, "template failed: ${e.message}")
            null
        }
    }

    /** Every entity's state, or an empty list if Home Assistant can't be reached. */
    suspend fun allStates(): List<EntityState> = withContext(Dispatchers.IO) {
        if (!Prefs.haConfigured) return@withContext emptyList()
        try {
            http.newCall(resource("/api/states").get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val a = org.json.JSONArray(resp.body?.string() ?: return@use emptyList())
                (0 until a.length()).map { i ->
                    val o = a.getJSONObject(i)
                    EntityState(o.getString("entity_id"), o.optString("state"), o.optJSONObject("attributes") ?: JSONObject())
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "allStates failed", e)
            emptyList()
        }
    }

    /** The service a tile press should call for this entity. */
    suspend fun activate(entityId: String): Boolean {
        val domain = entityId.substringBefore('.')
        val data = JSONObject().put("entity_id", entityId)
        return when (domain) {
            "script" -> callService("script", "turn_on", data)
            "scene" -> callService("scene", "turn_on", data)
            "button" -> callService("button", "press", data)
            "input_button" -> callService("input_button", "press", data)
            "automation" -> callService("automation", "trigger", data)
            "lock" -> callService("lock", if (getState(entityId)?.state == "locked") "unlock" else "lock", data)
            else -> callService("homeassistant", "toggle", data)
        }
    }

    /** Fetches a URL from the HA host (used for launcher config). */
    suspend fun fetchText(url: String): String? = withContext(Dispatchers.IO) {
        try {
            val builder = resource(url)
            http.newCall(builder.build()).execute().use { if (it.isSuccessful) it.body?.string() else null }
        } catch (e: Exception) {
            Log.w(TAG, "fetch $url failed", e)
            null
        }
    }
}
