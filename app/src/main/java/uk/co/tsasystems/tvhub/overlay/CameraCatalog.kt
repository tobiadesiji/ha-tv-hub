package uk.co.tsasystems.tvhub.overlay

import android.util.Log
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.esphome.EspHomeServer
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.ha.HaAuth
import java.util.concurrent.TimeUnit

/**
 * Home Assistant's cameras, for the "Show camera" select and the `entity` field of the camera
 * command. Each camera plays from go2rtc over RTSP when go2rtc has a stream with the same name
 * (Frigate setups; low delay), otherwise from Home Assistant's own HLS stream.
 * Blocking calls: use from a background thread.
 */
object CameraCatalog {
    private const val TAG = "CameraCatalog"
    const val NONE = "None"

    data class Camera(val entityId: String, val name: String)

    @Volatile var cameras: List<Camera> = emptyList()
        private set
    @Volatile private var loadedAt = 0L

    /** Name of the camera showing on the TV ("None" when closed), for the select's state. */
    @Volatile var showing: String = NONE
        private set

    private val quick = HaApi.http.newBuilder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()

    /** Refreshes the list from Home Assistant; returns true if it changed. */
    fun refresh(force: Boolean = false): Boolean {
        if (!force && System.currentTimeMillis() - loadedAt < 10 * 60_000L && cameras.isNotEmpty()) return false
        if (Prefs.haToken.isBlank()) return false
        return try {
            val req = Request.Builder().url(Prefs.haUrl.trimEnd('/') + "/api/states")
                .header("Authorization", "Bearer ${Prefs.haToken}").build()
            val list = HaApi.http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return false
                val arr = JSONArray(r.body!!.string())
                (0 until arr.length()).mapNotNull { i ->
                    val s = arr.getJSONObject(i)
                    val id = s.optString("entity_id")
                    if (!id.startsWith("camera.") || s.optString("state") == "unavailable") return@mapNotNull null
                    val name = s.optJSONObject("attributes")?.optString("friendly_name")?.takeIf { it.isNotBlank() } ?: id
                    Camera(id, name)
                }.sortedBy { it.name.lowercase() }
            }
            loadedAt = System.currentTimeMillis()
            val changed = list != cameras
            cameras = list
            changed
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't list cameras: ${e.message}")
            false
        }
    }

    /** Names as select options, made unique. */
    fun options(): List<String> {
        val seen = HashMap<String, Int>()
        return listOf(NONE) + cameras.map { c ->
            val n = (seen[c.name] ?: 0) + 1
            seen[c.name] = n
            if (n == 1) c.name else "${c.name} ($n)"
        }
    }

    fun byOption(option: String): Camera? {
        val idx = options().indexOf(option)
        return if (idx > 0) cameras.getOrNull(idx - 1) else cameras.firstOrNull { it.entityId == option }
    }

    private fun go2rtcStreams(): Set<String> = try {
        val req = Request.Builder().url("http://${Prefs.haHost}:1984/api/streams").build()
        quick.newCall(req).execute().use { r ->
            if (!r.isSuccessful) emptySet() else JSONObject(r.body!!.string()).keys().asSequence().toSet()
        }
    } catch (e: Exception) {
        emptySet()
    }

    /** A playable URL for a camera entity, or null. */
    fun streamUrl(entityId: String): String? {
        val objectId = entityId.removePrefix("camera.")
        val streams = go2rtcStreams()
        val match = listOf(objectId, objectId.removeSuffix("_main"), objectId.removeSuffix("_sub"))
            .firstOrNull { it in streams }
        if (match != null) {
            return Prefs.cameraUrlTemplate.replace("{stream}", match).replace("{ha_host}", Prefs.haHost)
        }
        return try {
            val res = HaAuth.wsAll(
                Prefs.haToken,
                listOf(JSONObject().put("type", "camera/stream").put("entity_id", entityId).put("format", "hls")),
            ).first() as? JSONObject
            res?.optString("url")?.takeIf { it.isNotBlank() }?.let { if (it.startsWith("http")) it else Prefs.haUrl.trimEnd('/') + it }
        } catch (e: Exception) {
            Log.w(TAG, "No stream for $entityId: ${e.message}")
            null
        }
    }

    /** Shows a camera by select option or entity id, in the background. */
    fun show(context: android.content.Context, option: String, duration: Int = 0) {
        if (option == NONE || option.isBlank()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post { OverlayManager.closeCamera() }
            return
        }
        kotlin.concurrent.thread(name = "camera-resolve", isDaemon = true) {
            refresh()
            val cam = byOption(option) ?: Camera(option, option)
            val url = streamUrl(cam.entityId)
            if (url == null) {
                Log.w(TAG, "Can't play ${cam.entityId}")
                return@thread
            }
            Prefs.setInternal("last_camera", cam.entityId)
            val cmd = JSONObject().put("action", "camera").put("url", url).put("title", cam.name).put("duration", duration)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                OverlayManager.showCamera(context, cmd)
                showing = options().getOrNull(cameras.indexOf(cam) + 1) ?: NONE
                EspHomeServer.current?.pushStates()
            }
        }
    }

    /** Called when the camera pop-up closes. */
    fun closed() {
        if (showing != NONE) {
            showing = NONE
            EspHomeServer.current?.pushStates()
        }
    }
}
