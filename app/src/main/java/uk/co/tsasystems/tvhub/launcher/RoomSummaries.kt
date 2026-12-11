package uk.co.tsasystems.tvhub.launcher

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi
import kotlin.math.roundToInt

/**
 * Live one-line summaries for room cards ("3 lights on, 21°"), from Home Assistant areas.
 * One template call covers every room. Blocking; call off the main thread.
 */
object RoomSummaries {
    private const val TAG = "RoomSummaries"
    private val _summaries = MutableStateFlow<Map<String, String>>(emptyMap())
    val summaries: StateFlow<Map<String, String>> = _summaries

    fun refresh(areas: Collection<String>) {
        if (areas.isEmpty() || Prefs.haToken.isBlank()) return
        val list = JSONArray(areas.distinct()).toString()
        val template = """
            {% set ns = namespace(d={}) %}
            {% for a in $list %}
              {% set e = area_entities(a) %}
              {% set lights = e | select('match', 'light[.]') | select('is_state', 'on') | list | count %}
              {% set temps = expand(e) | selectattr('attributes.device_class', 'defined')
                   | selectattr('attributes.device_class', 'eq', 'temperature')
                   | map(attribute='state') | reject('in', ['unknown', 'unavailable']) | list %}
              {% set climate = expand(e) | selectattr('domain', 'eq', 'climate')
                   | map(attribute='attributes.current_temperature') | reject('none') | list %}
              {% set t = (temps + climate) | first | default('') %}
              {% set ns.d = dict(ns.d, **{a: {'lights': lights, 'temp': t | string}}) %}
            {% endfor %}
            {{ ns.d | tojson }}
        """.trimIndent()
        try {
            val req = Request.Builder()
                .url(Prefs.haUrl.trimEnd('/') + "/api/template")
                .header("Authorization", "Bearer ${Prefs.haToken}")
                .post(JSONObject().put("template", template).toString().toRequestBody("application/json".toMediaType()))
                .build()
            val text = HaApi.http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) { Log.w(TAG, "Template failed: ${r.code}"); return }
                r.body!!.string()
            }
            val o = JSONObject(text)
            val out = HashMap<String, String>()
            for (a in o.keys()) {
                val d = o.getJSONObject(a)
                val lights = d.optInt("lights")
                val temp = d.optString("temp").toDoubleOrNull()
                out[a] = listOfNotNull(
                    when (lights) { 0 -> "Lights off"; 1 -> "1 light on"; else -> "$lights lights on" },
                    temp?.let { "${it.roundToInt()}°" },
                ).joinToString(", ")
            }
            _summaries.value = out
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't refresh rooms: ${e.message}")
        }
    }
}
