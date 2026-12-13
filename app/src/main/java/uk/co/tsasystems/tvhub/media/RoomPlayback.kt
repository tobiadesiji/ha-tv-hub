package uk.co.tsasystems.tvhub.media

import android.content.Context
import android.media.AudioManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi

/**
 * Decides whether what the TV's media session reports is worth showing on screen.
 *
 * Music apps such as Spotify keep a session open on the TV that mirrors the account's playback
 * anywhere in the house, playing or paused. The home screen and the screensaver should only show
 * music that is actually playing, and only when it plays here: on this TV, or on a speaker in the
 * TV's room in Home Assistant.
 */
object RoomPlayback {
    private const val TAG = "RoomPlayback"

    /** After a pause, the card stays this long so it can be resumed from the remote. */
    private const val PAUSE_GRACE_MS = 10_000L
    private const val ROOM_CHECK_MS = 10_000L

    private val _shown = MutableStateFlow<NowPlaying?>(null)
    /** What the home screen and screensaver show, or null for nothing. */
    val shown: StateFlow<NowPlaying?> = _shown

    /** The TV's room and its media players, from the last check. */
    data class Room(val area: String, val name: String, val players: Set<String>, val speakerNames: Set<String>)
    @Volatile var room: Room? = null
        private set

    private var started = false

    fun start(scope: CoroutineScope, context: Context) {
        if (started) return
        started = true
        val audio = context.applicationContext.getSystemService(AudioManager::class.java)
        scope.launch {
            MediaWatcher.now.collectLatest { np -> follow(np, context.packageName, audio) }
        }
    }

    private suspend fun follow(np: NowPlaying, ownPackage: String, audio: AudioManager?) {
        if (np.title.isBlank() || np.state == NowPlaying.State.IDLE) {
            _shown.value = null
            return
        }
        if (np.state == NowPlaying.State.PAUSED) {
            // Keep a card that was showing for a moment, so a pause from the card can be undone.
            val was = _shown.value
            if (was == null || was.app != np.app || was.title != np.title) {
                _shown.value = null
                return
            }
            _shown.value = np.copy(local = was.local)
            delay(PAUSE_GRACE_MS)
            _shown.value = null
            return
        }
        // Playing. Re-check regularly: the TV may start or stop sending audio, or the speaker may change.
        while (true) {
            // Music Assistant over Sendspin, or an app whose sound comes out of this TV.
            val onTv = np.app == ownPackage || (np.local && audio?.isMusicActive != false)
            val here = onTv || withContext(Dispatchers.IO) { playingInRoom(np) }
            _shown.value = if (here) np.copy(local = onTv) else null
            delay(ROOM_CHECK_MS)
        }
    }

    /** True when a speaker in the TV's room is playing [np]. */
    internal fun playingInRoom(np: NowPlaying): Boolean {
        if (!Prefs.haConfigured) return false
        val cfg = LauncherConfigStore.config.value
        val candidates = listOfNotNull(cfg.roomArea, cfg.title, Prefs.deviceName, Prefs.deviceName.removeSuffix(" TV"))
            .filter { it.isNotBlank() }.distinct()
        val json = HaApi.templateBlocking(template(candidates)) ?: return false
        return runCatching {
            val o = JSONObject(json)
            val area = o.optString("area")
            if (area.isBlank()) {
                room = null
                Log.i(TAG, "No Home Assistant area for this TV, so music elsewhere isn't shown")
                return false
            }
            val players = o.optJSONArray("players").strings().toSet()
            val names = o.optJSONArray("names").strings().map(::norm).filter { it.isNotBlank() }.toSet()
            room = Room(area, o.optString("name"), players, names)
            val roomName = norm(o.optString("name"))
            val title = norm(np.title)
            val appWord = norm(np.appLabel).substringBefore(' ')
            val playing = o.optJSONArray("playing") ?: JSONArray()
            (0 until playing.length()).any { i ->
                val p = playing.getJSONObject(i)
                val pTitle = norm(p.optString("title"))
                val sameSong = pTitle.isNotBlank() && pTitle == title
                val viaApp = appWord.isNotBlank() &&
                    listOf("app", "source", "content").any { norm(p.optString(it)).contains(appWord) }
                if (p.optString("entity") in players) {
                    sameSong || (pTitle.isBlank() && viaApp)
                } else {
                    // A whole-house player, such as Spotify itself, naming the speaker it plays on.
                    val source = norm(p.optString("source"))
                    val onRoomSpeaker = source.isNotBlank() &&
                        (source in names || (roomName.isNotBlank() && (source == roomName || source.startsWith("$roomName "))))
                    onRoomSpeaker && (sameSong || pTitle.isBlank())
                }
            }
        }.getOrElse {
            Log.w(TAG, "Couldn't check the room: ${it.message}")
            false
        }
    }

    private fun template(candidates: List<String>): String {
        val list = JSONArray(candidates).toString()
        return """
            {% set ns = namespace(a=none) %}
            {% for c in $list %}{% if not ns.a %}{% set ns.a = c if c in areas() else area_id(c) %}{% endif %}{% endfor %}
            {% set a = ns.a %}
            {% set players = (area_entities(a) | select('match', 'media_player[.]') | list) if a else [] %}
            {% set ns2 = namespace(names=[]) %}
            {% for p in players %}
              {% set ns2.names = ns2.names + [state_attr(p, 'friendly_name') or '', device_attr(p, 'name') or '', device_attr(p, 'name_by_user') or ''] %}
            {% endfor %}
            {% for d in (area_devices(a) if a else []) %}
              {% set ns2.names = ns2.names + [device_attr(d, 'name') or '', device_attr(d, 'name_by_user') or ''] %}
            {% endfor %}
            {% set ns3 = namespace(rows=[]) %}
            {% for s in states.media_player | selectattr('state', 'eq', 'playing') %}
              {% set ns3.rows = ns3.rows + [dict(entity=s.entity_id, title=s.attributes.media_title | default('', true),
                 app=s.attributes.app_name | default('', true), source=s.attributes.source | default('', true),
                 content=s.attributes.media_content_id | default('', true) | string)] %}
            {% endfor %}
            {{ dict(area=a or '', name=(area_name(a) if a else ''), players=players, names=ns2.names, playing=ns3.rows) | tojson }}
        """.trimIndent()
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { optString(it) }
}
