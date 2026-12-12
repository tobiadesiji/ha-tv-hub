package uk.co.tsasystems.tvhub.settings

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import uk.co.tsasystems.tvhub.BuildConfig
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.core.DeviceState
import uk.co.tsasystems.tvhub.core.Net
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.mqtt.MqttBridge
import uk.co.tsasystems.tvhub.setup.PairActivity

/**
 * On-TV settings. Typing with a remote is slow, so the usual route is scripts/setup-tv.sh,
 * which sets everything over ADB; this screen is for checking and small edits.
 * Tip: the Google TV app on a phone can type into these fields.
 */
class SettingsActivity : Activity() {

    private data class Field(val key: String, val label: String, val hint: String, val secret: Boolean = false)

    private val fields = listOf(
        Field(Prefs.DEVICE_NAME, "TV name", "Living Room TV"),
        Field(Prefs.MQTT_HOST, "MQTT broker host", "Blank = same host as Home Assistant"),
        Field(Prefs.MQTT_PORT, "MQTT port", "1883"),
        Field(Prefs.MQTT_USER, "MQTT username", ""),
        Field(Prefs.MQTT_PASS, "MQTT password", "", secret = true),
        Field(Prefs.MQTT_TLS, "MQTT over TLS (true/false)", "false"),
        Field(Prefs.NODE_ID, "Node id (MQTT topics)", "living_room_tv"),
        Field(Prefs.CAMERA_URL_TEMPLATE, "Camera URL template", "rtsp://{ha_host}:8554/{stream}"),
        Field(Prefs.LAUNCHER_CONFIG_URL, "Launcher config URL (optional)", "/local/tvhub/living_room.json"),
        Field(Prefs.SCREENSAVER_MODE, "Screensaver mode (clock/url/dashboard)", "clock"),
        Field(Prefs.SCREENSAVER_URL, "Screensaver URL or dashboard path", "https://... or /lovelace/xmas"),
        Field(Prefs.WEATHER_ENTITY, "Weather entity", "weather.home"),
        Field(Prefs.HOME_OVERRIDE, "Catch the Home button (true/false)", "false"),
        Field(Prefs.INTEGRATION, "Home Assistant link (esphome / mqtt / both / none)", "esphome"),
        Field(Prefs.ADMIN_PORT, "Admin page port (0 = off)", "8124"),
    )

    private val inputs = mutableMapOf<String, EditText>()
    private lateinit var status: TextView

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(28), dp(48), dp(28))
        }
        column.addView(TextView(this).apply {
            text = "HA TV Hub settings  ·  v${BuildConfig.VERSION_NAME}"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
        })
        status = TextView(this).apply {
            setTextColor(Color.argb(200, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(8), 0, dp(16))
        }
        column.addView(status)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun button(label: String, action: () -> Unit) = buttons.addView(Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })
        button("Save") { save() }
        button("Pair with phone") { PairActivity.open(this) }
        button("Run setup") { uk.co.tsasystems.tvhub.setup.SetupActivity.open(this) }
        button("Panel shortcut") {
            val choices = arrayOf("Off", "Blue", "Green", "Yellow", "Red", "Menu")
            android.app.AlertDialog.Builder(this)
                .setTitle("Quick controls · requires accessibility")
                .setItems(choices) { _, i ->
                    Prefs.setInternal("panel_key", choices[i].lowercase())
                }.show()
        }
        button("Test pop-up") {
            CommandRouter.run(this, JSONObject()
                .put("action", "notify")
                .put("title", "HA TV Hub")
                .put("message", "Pop-ups are working on this TV.")
                .put("duration", 6))
        }
        button("Re-send to HA") {
            MqttBridge.current?.publishDiscovery()
            Toast.makeText(this, "Discovery re-sent", Toast.LENGTH_SHORT).show()
        }
        button("Home app settings") { openSettings(Settings.ACTION_HOME_SETTINGS) }
        button("Accessibility") { uk.co.tsasystems.tvhub.setup.Permissions.requestAccessibility(this) }
        column.addView(android.widget.HorizontalScrollView(this).apply { addView(buttons) })

        for (f in fields) {
            column.addView(TextView(this).apply {
                text = f.label
                setTextColor(Color.argb(220, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(0, dp(14), 0, dp(2))
            })
            val input = EditText(this).apply {
                setText(currentValue(f.key))
                hint = f.hint
                setTextColor(Color.WHITE)
                setHintTextColor(Color.argb(110, 255, 255, 255))
                isSingleLine = true
                inputType = if (f.secret) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
            }
            inputs[f.key] = input
            column.addView(input)
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(11, 20, 36))
            addView(column)
        }
        setContentView(scroll)
        refreshStatus()
    }

    private fun currentValue(key: String): String = Prefs.effective(key)

    private fun save() {
        for ((key, input) in inputs) {
            val value = input.text.toString()
            if (value != currentValue(key)) Prefs.setRaw(key, value)
        }
        Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        refreshStatus()
    }

    private fun openSettings(action: String) {
        try {
            startActivity(Intent(action))
        } catch (e: Exception) {
            Toast.makeText(this, "Not available on this TV - use scripts/setup-tv.sh", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshStatus() {
        fun mark(ok: Boolean) = if (ok) "✓" else "✗"
        status.text = listOf(
            "${mark(Prefs.haConfigured)} Home Assistant",
            "${mark(Prefs.esphomeEnabled)} ESPHome (port 6053)",
            "${mark(Prefs.adminPort > 0)} Admin page: http://${Net.localIp(this) ?: "<tv-ip>"}:${Prefs.adminPort}",
            "${mark(DeviceState.mqttConnected.value)} MQTT (tvhub/${Prefs.nodeId})",
            "${mark(DeviceState.accessibilityActive.value)} Accessibility service",
            "${mark(Settings.canDrawOverlays(this))} Overlay permission",
        ).joinToString("     ")
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) refreshStatus()
    }
}
