package uk.co.tsasystems.tvhub.mqtt

import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.BuildConfig
import uk.co.tsasystems.tvhub.core.Prefs

/**
 * Builds the Home Assistant MQTT discovery messages that turn the TV into an HA device.
 *
 * Topics (base = `tvhub/<node_id>`):
 * - `<base>/availability`   online / offline (LWT)
 * - `<base>/state`          JSON with foreground app, screen, screensaver, volume
 * - `<base>/event`          JSON events (notification button presses, dismissals)
 * - `<base>/set/<thing>`    simple entity commands
 * - `<base>/cmd`            JSON commands for everything (see README)
 * - `<base>/launcher/config` retained launcher layout JSON
 */
class Discovery(private val base: String) {

    data class Message(val topic: String, val payload: String)

    private val node get() = Prefs.nodeId

    private fun device() = JSONObject()
        .put("identifiers", JSONArray().put("tvhub_$node"))
        .put("name", Prefs.deviceName)
        .put("manufacturer", "TSA Systems")
        .put("model", "HA TV Hub on ${Build.MANUFACTURER} ${Build.MODEL}")
        .put("sw_version", BuildConfig.VERSION_NAME)

    private fun entity(component: String, objectId: String, name: String, extra: JSONObject.() -> Unit): Message {
        val cfg = JSONObject()
            .put("name", name)
            .put("unique_id", "tvhub_${node}_$objectId")
            .put("default_entity_id", "$component.${node}_$objectId")
            .put("availability_topic", "$base/availability")
            .put("device", device())
        cfg.extra()
        return Message("homeassistant/$component/tvhub_$node/$objectId/config", cfg.toString())
    }

    fun messages(appLabels: List<String>, dashboardNames: List<String>): List<Message> = listOf(
        entity("sensor", "foreground_app", "Foreground app") {
            put("state_topic", "$base/state")
            put("value_template", "{{ value_json.foreground_label }}")
            put("json_attributes_topic", "$base/state")
            put("json_attributes_template", "{{ {'package': value_json.foreground_app} | tojson }}")
            put("icon", "mdi:application")
        },
        entity("binary_sensor", "screen", "Screen") {
            put("state_topic", "$base/state")
            put("value_template", "{{ value_json.screen }}")
            put("payload_on", "ON")
            put("payload_off", "OFF")
            put("device_class", "power")
        },
        entity("switch", "screensaver", "Screensaver") {
            put("state_topic", "$base/state")
            put("value_template", "{{ value_json.screensaver }}")
            put("command_topic", "$base/set/screensaver")
            put("payload_on", "ON")
            put("payload_off", "OFF")
            put("icon", "mdi:fireplace")
        },
        entity("number", "volume", "Volume") {
            put("state_topic", "$base/state")
            put("value_template", "{{ value_json.volume if value_json.volume is not none else 0 }}")
            put("command_topic", "$base/set/volume")
            put("min", 0)
            put("max", 100)
            put("step", 1)
            put("unit_of_measurement", "%")
            put("icon", "mdi:volume-high")
        },
        entity("select", "launch_app", "Launch app") {
            put("command_topic", "$base/set/launch_app")
            put("options", JSONArray(appLabels.ifEmpty { listOf("Home") }))
            put("optimistic", true)
            put("icon", "mdi:apps")
        },
        entity("select", "dashboard", "Dashboard") {
            put("command_topic", "$base/set/dashboard")
            put("options", JSONArray(dashboardNames.ifEmpty { listOf("Home Assistant") }))
            put("optimistic", true)
            put("icon", "mdi:view-dashboard")
        },
        entity("text", "open_url", "Open URL") {
            put("command_topic", "$base/set/open_url")
            put("mode", "text")
            put("max", 255)
            put("icon", "mdi:web")
        },
        entity("notify", "notify", "Notify") {
            put("command_topic", "$base/set/notify")
        },
        entity("event", "notification_action", "Notification action") {
            put("state_topic", "$base/event")
            put("event_types", JSONArray(listOf("action", "dismissed")))
            put("icon", "mdi:gesture-tap-button")
        },
        button("home", "Home", "mdi:home"),
        button("back", "Back", "mdi:arrow-left"),
        button("reload", "Reload web view", "mdi:refresh"),
        button("close_overlays", "Close pop-ups", "mdi:close-box-multiple"),
    )

    private fun button(id: String, name: String, icon: String) = entity("button", id, name) {
        put("command_topic", "$base/set/button")
        put("payload_press", id)
        put("icon", icon)
    }
}
