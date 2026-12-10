package uk.co.tsasystems.tvhub.voice

import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaAuth

/**
 * The TV's voice settings that live in Home Assistant: for each of the two wake word slots,
 * which word and which Assist pipeline runs when it's heard, plus "finished speaking" detection.
 *
 * HA keeps these in select entities on the TV's ESPHome device (unique ids `<mac>-wake_word`,
 * `<mac>-wake_word_2`, `<mac>-pipeline`, `<mac>-pipeline_2`, `<mac>-vad_sensitivity`). Changing a
 * wake word select makes HA send the TV its new active wake words; push-to-talk uses slot 1's pipeline.
 * Blocking: call from a background thread.
 */
object AssistSettings {
    private const val NO_WAKE_WORD = "no_wake_word"

    private data class Entities(val wake: List<String?>, val pipeline: List<String?>, val vad: String?)

    private fun entities(registry: JSONArray): Entities {
        val mac = Prefs.getRaw("esphome_mac")
        val byUnique = HashMap<String, String>()
        for (i in 0 until registry.length()) {
            val e = registry.optJSONObject(i) ?: continue
            if (e.optString("platform") != "esphome") continue
            byUnique[e.optString("unique_id")] = e.optString("entity_id")
        }
        fun find(key: String) = byUnique["$mac-$key"]
        return Entities(
            wake = listOf(find("wake_word"), find("wake_word_2")),
            pipeline = listOf(find("pipeline"), find("pipeline_2")),
            vad = find("vad_sensitivity"),
        )
    }

    private fun select(states: Map<String, JSONObject>, entityId: String?): JSONObject? {
        val st = states[entityId ?: return null] ?: return null
        val opts = st.optJSONObject("attributes")?.optJSONArray("options") ?: JSONArray()
        return JSONObject().put("entity_id", entityId).put("value", st.optString("state")).put("options", opts)
    }

    fun load(): JSONObject {
        val token = Prefs.haToken
        require(token.isNotBlank()) { "The TV isn't signed in to Home Assistant" }
        val (pipelineList, registry, statesArr) = HaAuth.wsAll(
            token,
            listOf(
                JSONObject().put("type", "assist_pipeline/pipeline/list"),
                JSONObject().put("type", "config/entity_registry/list"),
                JSONObject().put("type", "get_states"),
            ),
        )
        val states = HashMap<String, JSONObject>()
        (statesArr as? JSONArray)?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { states[it.optString("entity_id")] = it } }
        fun friendly(id: String?): String {
            if (id.isNullOrBlank()) return ""
            if (id == "cloud") return "Home Assistant Cloud"
            return states[id]?.optJSONObject("attributes")?.optString("friendly_name")?.takeIf { it.isNotBlank() } ?: id
        }

        val ents = entities(registry as? JSONArray ?: JSONArray())
        val slots = JSONArray()
        for (i in 0..1) {
            slots.put(
                JSONObject()
                    .put("wake_word", select(states, ents.wake[i]) ?: JSONObject.NULL)
                    .put("pipeline", select(states, ents.pipeline[i]) ?: JSONObject.NULL),
            )
        }

        val pl = pipelineList as? JSONObject ?: JSONObject()
        val preferredId = pl.optString("preferred_pipeline")
        val pipelines = JSONArray()
        var preferredName = ""
        pl.optJSONArray("pipelines")?.let { a ->
            for (i in 0 until a.length()) {
                val p = a.optJSONObject(i) ?: continue
                val preferred = p.optString("id") == preferredId
                if (preferred) preferredName = p.optString("name")
                pipelines.put(
                    JSONObject()
                        .put("id", p.optString("id"))
                        .put("name", p.optString("name"))
                        .put("language", p.optString("language"))
                        .put("agent", friendly(p.optString("conversation_engine")))
                        .put("stt", friendly(p.optString("stt_engine").takeIf { it != "null" }))
                        .put("tts", friendly(p.optString("tts_engine").takeIf { it != "null" }))
                        .put("voice", p.optString("tts_voice").takeIf { it != "null" } ?: "")
                        .put("preferred", preferred),
                )
            }
        }

        val found = ents.wake[0] != null && ents.pipeline[0] != null
        return JSONObject()
            .put("available", found)
            .put("message", if (found) "" else "Home Assistant hasn't set up this TV's voice settings yet. Reload the TV's ESPHome integration once.")
            .put("slots", slots)
            .put("vad", select(states, ents.vad) ?: JSONObject.NULL)
            .put("pipelines", pipelines)
            .put("preferred_name", preferredName)
            .put("no_wake_word", NO_WAKE_WORD)
            .put("assistants_url", Prefs.haUrl.trimEnd('/') + "/config/voice-assistants/assistants")
    }

    /** Applies `{slots: [{wake_word, pipeline}, …], vad}`; only changed selects are touched. */
    fun save(body: JSONObject): JSONObject {
        val current = load()
        require(current.optBoolean("available")) { current.optString("message") }
        val calls = ArrayList<JSONObject>()
        fun change(sel: JSONObject?, value: String?) {
            if (sel == null || value.isNullOrBlank() || value == sel.optString("value")) return
            val opts = sel.optJSONArray("options") ?: return
            require((0 until opts.length()).any { opts.optString(it) == value }) { "“$value” isn't an option for ${sel.optString("entity_id")}" }
            calls += JSONObject()
                .put("type", "call_service")
                .put("domain", "select")
                .put("service", "select_option")
                .put("target", JSONObject().put("entity_id", sel.optString("entity_id")))
                .put("service_data", JSONObject().put("option", value))
        }
        val want = body.optJSONArray("slots") ?: JSONArray()
        val ww = (0 until want.length()).map { want.optJSONObject(it)?.optString("wake_word") }
        require(!(ww.size == 2 && ww[0] == ww[1] && ww[0] != NO_WAKE_WORD && !ww[0].isNullOrBlank())) {
            "Choose two different wake words"
        }
        val slots = current.optJSONArray("slots") ?: JSONArray()
        for (i in 0 until minOf(want.length(), slots.length())) {
            val w = want.optJSONObject(i) ?: continue
            val s = slots.optJSONObject(i) ?: continue
            change(s.optJSONObject("wake_word"), w.optString("wake_word"))
            change(s.optJSONObject("pipeline"), w.optString("pipeline"))
        }
        change(current.optJSONObject("vad"), body.optString("vad"))
        if (calls.isNotEmpty()) HaAuth.wsAll(Prefs.haToken, calls)
        return load()
    }
}
