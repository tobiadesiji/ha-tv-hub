package uk.co.tsasystems.tvhub.core

import org.json.JSONObject
import uk.co.tsasystems.tvhub.esphome.EspHomeServer
import uk.co.tsasystems.tvhub.mqtt.MqttBridge

/** Sends TV events (pop-up button presses, dismissals) to Home Assistant over every active link. */
object HubEvents {
    fun emit(type: String, data: JSONObject) {
        MqttBridge.current?.publishEvent(type, data)
        EspHomeServer.current?.fireEvent(type, data)
    }
}
