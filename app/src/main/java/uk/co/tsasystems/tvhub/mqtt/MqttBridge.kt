package uk.co.tsasystems.tvhub.mqtt

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.core.AppCatalog
import uk.co.tsasystems.tvhub.core.DeviceState
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import javax.net.ssl.SSLSocketFactory

/** Connects the TV to Home Assistant's MQTT broker and exposes it via MQTT discovery. */
class MqttBridge(
    private val context: Context,
    private val scope: CoroutineScope,
) : MqttCallbackExtended {

    companion object {
        private const val TAG = "MqttBridge"

        @Volatile
        var current: MqttBridge? = null
            private set
    }

    val base: String = "tvhub/${Prefs.nodeId}"
    @Volatile private var client: MqttAsyncClient? = null
    private var lastState: String? = null

    /** When MQTT is turned off but a login exists, connect once to remove the MQTT entities. */
    private var cleanupOnly = false

    fun start() {
        if (Prefs.integration == "none" || !Prefs.mqttConfigured || (Prefs.mqttUser.isBlank() && !Prefs.mqttEnabled)) {
            Log.i(TAG, "MQTT not in use")
            return
        }
        cleanupOnly = !Prefs.mqttEnabled
        current = this
        scope.launch(Dispatchers.IO) { connect() }
    }

    fun stop() {
        if (current === this) current = null
        try {
            client?.let {
                if (it.isConnected) {
                    it.publish("$base/availability", "offline".toByteArray(), 1, true)
                    it.disconnect(2000)
                }
                it.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "stop", e)
        }
        client = null
        DeviceState.mqttConnected.value = false
    }

    private fun connect() {
        if (current !== this || Prefs.integration == "none") return
        val scheme = if (Prefs.mqttTls) "ssl" else "tcp"
        val uri = "$scheme://${Prefs.mqttHost}:${Prefs.mqttPort}"
        val c = MqttAsyncClient(uri, "tvhub_${Prefs.nodeId}", MemoryPersistence())
        c.setCallback(this)
        val opts = MqttConnectOptions().apply {
            isAutomaticReconnect = true
            isCleanSession = true
            keepAliveInterval = 30
            connectionTimeout = 15
            maxReconnectDelay = 60_000
            if (Prefs.mqttUser.isNotBlank()) {
                userName = Prefs.mqttUser
                password = Prefs.mqttPass.toCharArray()
            }
            if (Prefs.mqttTls) socketFactory = SSLSocketFactory.getDefault()
            setWill("$base/availability", "offline".toByteArray(), 1, true)
        }
        if (current !== this || Prefs.integration == "none") {
            runCatching { c.close() }
            return
        }
        client = c
        try {
            c.connect(opts, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {}
                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    Log.w(TAG, "Connect to $uri failed: ${exception?.message}; retrying in 30s")
                    scope.launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(30_000)
                        if (client === c && !c.isConnected) {
                            try {
                                c.connect(opts, null, this@MqttBridge.retryListener(uri))
                            } catch (e: Exception) {
                                Log.w(TAG, "Reconnect failed", e)
                            }
                        }
                    }
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "MQTT connect error", e)
        }
    }

    private fun retryListener(uri: String): IMqttActionListener = object : IMqttActionListener {
        override fun onSuccess(asyncActionToken: IMqttToken?) {}
        override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
            Log.w(TAG, "Retry to $uri failed: ${exception?.message}")
            // Paho's automatic reconnect only kicks in after a first successful connection,
            // so keep trying on our own until then.
            scope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(60_000)
                val c = client ?: return@launch
                if (!c.isConnected) runCatching { c.reconnect() }.onFailure { connect() }
            }
        }
    }

    override fun connectComplete(reconnect: Boolean, serverURI: String?) {
        Log.i(TAG, "Connected to $serverURI (reconnect=$reconnect)")
        val c = client ?: return
        if (current !== this || Prefs.integration == "none") {
            runCatching { c.disconnect() }
            return
        }
        if (cleanupOnly) {
            // MQTT was switched off: remove the retained discovery so HA drops the MQTT entities.
            scope.launch(Dispatchers.IO) {
                for (m in Discovery(base).messages(emptyList(), emptyList())) publish(m.topic, "", retain = true)
                publish("$base/state", "", retain = true)
                publish("$base/availability", "offline", retain = true)
                Log.i(TAG, "Removed MQTT entities (integration = ${Prefs.integration})")
                kotlinx.coroutines.delay(1500)
                runCatching { c.disconnect() }
            }
            return
        }
        DeviceState.mqttConnected.value = true
        try {
            c.subscribe(
                arrayOf("$base/cmd", "$base/set/+", "$base/launcher/config", "homeassistant/status"),
                intArrayOf(1, 1, 1, 1),
            )
        } catch (e: Exception) {
            Log.w(TAG, "subscribe failed", e)
        }
        publish("$base/availability", "online", retain = true)
        publishDiscovery()
        lastState = null
        publishState()
    }

    override fun connectionLost(cause: Throwable?) {
        if (current !== this) return
        Log.w(TAG, "Connection lost: ${cause?.message}")
        DeviceState.mqttConnected.value = false
    }

    override fun messageArrived(topic: String, message: MqttMessage) {
        if (current !== this || !Prefs.mqttEnabled || cleanupOnly) return
        val payload = String(message.payload)
        when {
            topic == "homeassistant/status" -> if (payload == "online") {
                publishDiscovery()
                lastState = null
                publishState()
            }
            topic == "$base/launcher/config" -> if (payload.isNotBlank()) {
                if (LauncherConfigStore.update(payload)) publishDiscovery()
            }
            topic == "$base/cmd" -> CommandRouter.handleJson(context, payload)
            topic.startsWith("$base/set/") -> CommandRouter.handleSet(context, topic.substringAfterLast('/'), payload)
        }
    }

    override fun deliveryComplete(token: IMqttDeliveryToken?) {}

    fun publish(topic: String, payload: String, retain: Boolean = false, qos: Int = 1) {
        if (current !== this || Prefs.integration == "none" || (cleanupOnly && payload.isNotBlank() && payload != "offline")) return
        val c = client ?: return
        if (!c.isConnected) return
        try {
            c.publish(topic, payload.toByteArray(), qos, retain)
        } catch (e: Exception) {
            Log.w(TAG, "publish $topic failed", e)
        }
    }

    fun publishDiscovery() {
        scope.launch(Dispatchers.IO) {
            val apps = AppCatalog.list(context).map { it.label }.distinct()
            val dashboards = LauncherConfigStore.config.value.dashboards.map { it.name }
            for (m in Discovery(base).messages(apps, dashboards)) publish(m.topic, m.payload, retain = true)
        }
    }

    fun publishState() {
        val pkg = DeviceState.foregroundPackage.value
        val json = JSONObject()
            .put("foreground_app", pkg ?: JSONObject.NULL)
            .put("foreground_label", AppCatalog.labelFor(context, pkg) ?: "Unknown")
            .put("screen", if (DeviceState.screenOn.value) "ON" else "OFF")
            .put("screensaver", if (DeviceState.screensaverActive.value) "ON" else "OFF")
            .put("volume", DeviceState.volumePercent.value ?: JSONObject.NULL)
            .toString()
        if (json == lastState) return
        lastState = json
        publish("$base/state", json, retain = true)
    }

    /** Fires the HA event entity, e.g. when a notification button is pressed. */
    fun publishEvent(type: String, data: JSONObject) {
        publish("$base/event", JSONObject(data.toString()).put("event_type", type).toString())
    }
}
