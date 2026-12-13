package uk.co.tsasystems.tvhub.update

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import uk.co.tsasystems.tvhub.BuildConfig

/** Google Play owns updates. No network polling, downloads or package installation. */
object Updater {
    val state = MutableStateFlow(State())
    fun init(context: Context) = Unit
    fun check(): State = state.value
    fun install() = Unit
    fun toJson() = JSONObject().put("channel", "play").put("current", BuildConfig.VERSION_NAME)
}
