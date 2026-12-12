package uk.co.tsasystems.tvhub.cameras

import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.ha.EntityState
import kotlin.math.ceil

/** Use registry metadata. A renamed HA entity is not necessarily the Frigate stream name. */
data class Feed(val entity: String, val title: String, val instance: String?, val camera: String?) {
    val hasHistory get() = instance != null && camera != null
    val still get() = "/api/camera_proxy/$entity"
}

data class Period(val start: Long, val end: Long) {
    init { require(start >= 0 && end > start) }
}

data class Detection(
    val id: String, val feed: Feed, val label: String, val time: Long,
    val clip: Period?, val snapshot: Boolean,
) {
    val thumbnail get() = "/api/frigate/${feed.instance}/thumbnail/$id"
    val image get() = if (snapshot) "/api/frigate/${feed.instance}/snapshot/$id" else thumbnail
}

object Review {
    // All path components come from HA, but never let them alter a proxy path.
    private val component = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,159}")
    private val entity = Regex("camera\\.[a-z0-9_]+")
    private fun JSONObject.key(name: String) =
        if (isNull(name)) null else optString(name).takeIf { component.matches(it) }

    fun feeds(states: List<EntityState>, preferred: List<String>): List<Feed> = states.mapNotNull { state ->
        if (!entity.matches(state.entityId)) return@mapNotNull null
        Feed(state.entityId, state.friendlyName, state.attributes.key("client_id"), state.attributes.key("camera_name"))
    }.distinctBy { it.entity }.sortedWith(compareBy<Feed> {
        preferred.indexOf(it.entity).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE
    }.thenBy { it.title.lowercase() })

    /** The HA integration returns JSON text in some versions and lists in others. */
    private fun rows(value: Any?): List<JSONObject> {
        val array = when (value) {
            is JSONArray -> value
            is String -> JSONArray(value)
            else -> error("No Frigate data")
        }
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    fun eventsCommand(feeds: List<Feed>, label: String?, period: Period) : JSONObject {
        val first = feeds.first()
        require(feeds.all { it.hasHistory && it.instance == first.instance })
        return JSONObject().put("type", "frigate/events/get").put("instance_id", first.instance)
            .put("cameras", JSONArray(feeds.map { it.camera }.distinct()))
            .put("after", period.start).put("before", period.end).put("limit", 60)
            .apply { if (label != null) put("labels", JSONArray().put(label)) }
    }

    private fun JSONObject.flag(name: String) = optBoolean(name, false) || optInt(name, 0) == 1

    fun events(value: Any?, feeds: List<Feed>, now: Long): List<Detection> {
        val allowed = feeds.filter { it.hasHistory }.associateBy { it.camera }
        return rows(value).mapNotNull { row ->
            val feed = allowed[row.key("camera")] ?: return@mapNotNull null
            val id = row.key("id") ?: return@mapNotNull null
            val start = row.optDouble("start_time").takeIf { it.isFinite() && it >= 1 && it <= now + 1 }?.toLong()
                ?: return@mapNotNull null
            val end = ceil(row.optDouble("end_time", now.toDouble())).toLong().coerceIn(start, now.coerceAtLeast(start))
            val from = (start - 5).coerceAtLeast(0)
            val to = minOf(now, end + 5, from + 300)
            val clip = if (row.flag("has_clip") && to > from) Period(from, to) else null
            Detection(id, feed, row.optString("label").ifBlank { "Activity" }.take(60), start, clip, row.flag("has_snapshot"))
        }.distinctBy { it.id }.sortedByDescending { it.time }
    }

    fun recordingCommand(feed: Feed, period: Period): JSONObject {
        require(feed.hasHistory && period.end - period.start <= 3600)
        return JSONObject().put("type", "frigate/recordings/get").put("instance_id", feed.instance)
            .put("camera", feed.camera).put("after", period.start).put("before", period.end)
    }

    /** Join adjacent segments, preserving gaps. Each MP4 request covers at most five minutes. */
    fun recordings(value: Any?, range: Period): List<Period> {
        require(range.end - range.start <= 3600)
        val parts = rows(value).mapNotNull { row ->
            val a = row.optDouble("start_time")
            val b = row.optDouble("end_time")
            if (!a.isFinite() || !b.isFinite() || a < 0 || b <= a) return@mapNotNull null
            val start = maxOf(range.start, a.toLong())
            val end = minOf(range.end, ceil(b).toLong())
            if (end > start) Period(start, end) else null
        }.sortedBy { it.start }
        val runs = mutableListOf<Period>()
        for (part in parts) {
            val last = runs.lastOrNull()
            if (last != null && part.start <= last.end)
                runs[runs.lastIndex] = Period(last.start, maxOf(part.end, last.end))
            else runs.add(part)
        }
        return runs.flatMap { run ->
            (run.start until run.end step 300L).map { Period(it, minOf(it + 300, run.end)) }
        }
    }

    fun video(feed: Feed, period: Period): String {
        require(feed.hasHistory && component.matches(feed.instance!!) && component.matches(feed.camera!!))
        require(period.end - period.start <= 300)
        return "/api/frigate/${feed.instance}/recording/${feed.camera}/start/${period.start}/end/${period.end}"
    }

    fun grid(feeds: List<Feed>, selected: Feed, count: Int): List<Feed> {
        require(count in listOf(1, 2, 4))
        val index = feeds.indexOf(selected)
        require(index >= 0)
        return List(minOf(count, feeds.size)) { feeds[(index + it) % feeds.size] }
    }
}
