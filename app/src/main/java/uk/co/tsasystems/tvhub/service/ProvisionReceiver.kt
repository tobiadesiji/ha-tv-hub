package uk.co.tsasystems.tvhub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import uk.co.tsasystems.tvhub.core.Prefs

/**
 * Lets scripts/setup-tv.sh configure the app over ADB:
 *
 * ```
 * adb shell am broadcast -n uk.co.tsasystems.tvhub/.service.ProvisionReceiver \
 *   -a uk.co.tsasystems.tvhub.PROVISION --es ha_url http://192.168.1.128:8123 --es ha_token XXX
 * ```
 *
 * Protected by the DUMP permission, so only the ADB shell or the system can send it.
 */
class ProvisionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val applied = mutableListOf<String>()
        for (key in Prefs.EDITABLE_KEYS) {
            val value = intent.getStringExtra(key) ?: continue
            Prefs.setRaw(key, value)
            applied += key
        }
        Log.i("ProvisionReceiver", "Applied: $applied")
        HubService.start(context)
    }
}
