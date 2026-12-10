package uk.co.tsasystems.tvhub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs
import java.io.File

/**
 * Lets scripts configure the app over ADB:
 *
 * ```
 * adb shell am broadcast -n uk.co.tsasystems.tvhub/.service.ProvisionReceiver \
 *   -a uk.co.tsasystems.tvhub.PROVISION --es ha_url http://192.168.1.128:8123
 * ```
 *
 * BACKUP writes every setting (Home Assistant identity, encryption key and sign-in included) to
 * Android/data/<package>/files/migration.json for `adb pull`; RESTORE reads that file back after a
 * reinstall (for example when moving from the dev key to the release key) and deletes it.
 *
 * Protected by the DUMP permission, so only the ADB shell or the system can send it.
 */
class ProvisionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val file = File(context.getExternalFilesDir(null), "migration.json")
        when (intent.action) {
            ACTION_BACKUP -> {
                file.writeText(Prefs.dumpAll().toString())
                Log.i(TAG, "Backup written for migration")
                resultCode = 1
                return
            }
            ACTION_RESTORE -> {
                if (!file.exists()) {
                    Log.w(TAG, "No migration file to restore")
                    resultCode = 0
                    return
                }
                Prefs.restoreAll(JSONObject(file.readText()))
                file.delete()
                Log.i(TAG, "Settings restored from migration file")
                resultCode = 1
                HubService.start(context)
                return
            }
        }
        val applied = mutableListOf<String>()
        for (key in Prefs.EDITABLE_KEYS) {
            val value = intent.getStringExtra(key) ?: continue
            Prefs.setRaw(key, value)
            applied += key
        }
        Log.i(TAG, "Applied: $applied")
        HubService.start(context)
    }

    companion object {
        private const val TAG = "ProvisionReceiver"
        const val ACTION_BACKUP = "uk.co.tsasystems.tvhub.BACKUP"
        const val ACTION_RESTORE = "uk.co.tsasystems.tvhub.RESTORE"
    }
}
