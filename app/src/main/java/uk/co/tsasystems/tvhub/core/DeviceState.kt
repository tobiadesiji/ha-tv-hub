package uk.co.tsasystems.tvhub.core

import kotlinx.coroutines.flow.MutableStateFlow

/** Live state of the TV, published to Home Assistant by the MQTT bridge. */
object DeviceState {
    val foregroundPackage = MutableStateFlow<String?>(null)
    val screenOn = MutableStateFlow(true)
    val screensaverActive = MutableStateFlow(false)
    val volumePercent = MutableStateFlow<Int?>(null)
    val mqttConnected = MutableStateFlow(false)
    val accessibilityActive = MutableStateFlow(false)

    /** Last remote key press (SystemClock.elapsedRealtime), for the screensaver idle timer. */
    @Volatile
    var lastInputAt: Long = android.os.SystemClock.elapsedRealtime()
}
