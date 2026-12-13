package uk.co.tsasystems.tvhub.update

import uk.co.tsasystems.tvhub.BuildConfig
import uk.co.tsasystems.tvhub.core.Prefs

data class Remote(
    val versionCode: Int,
    val versionName: String,
    val channel: String,
    val apkUrl: String,
    val sha256: String,
    val notes: String,
    val pageUrl: String,
) {
    fun eligible(selectedChannel: String, installedCode: Int): Boolean =
        channel == selectedChannel && versionCode > installedCode && sha256.matches(Regex("[a-f0-9]{64}"))
}

data class State(
    val checking: Boolean = false,
    val latest: Remote? = null,
    val lastChecked: Long = 0,
    val downloading: Boolean = false,
    val progress: Int = 0,
    val error: String = "",
) {
    val available: Boolean get() = latest?.eligible(Prefs.updateChannel, BuildConfig.VERSION_CODE) == true
    val busy: Boolean get() = checking || downloading
}
