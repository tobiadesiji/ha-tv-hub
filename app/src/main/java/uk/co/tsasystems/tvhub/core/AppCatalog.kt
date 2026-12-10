package uk.co.tsasystems.tvhub.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Log

data class AppEntry(
    val packageName: String,
    val label: String,
    val component: ComponentName,
)

/** Lists launchable apps and opens them. */
object AppCatalog {
    private const val TAG = "AppCatalog"

    fun list(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val result = LinkedHashMap<String, AppEntry>()
        for (category in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
            for (ri in query(pm, intent)) {
                val pkg = ri.activityInfo.packageName
                if (pkg == context.packageName || result.containsKey(pkg)) continue
                result[pkg] = AppEntry(
                    packageName = pkg,
                    label = ri.loadLabel(pm).toString(),
                    component = ComponentName(pkg, ri.activityInfo.name),
                )
            }
        }
        return result.values.sortedBy { it.label.lowercase() }
    }

    private fun query(pm: PackageManager, intent: Intent): List<ResolveInfo> =
        if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }

    /** Returns the app's TV banner if it has one (true), otherwise its icon (false). */
    fun loadArt(context: Context, entry: AppEntry): Pair<Drawable?, Boolean> {
        val pm = context.packageManager
        return try {
            @Suppress("DEPRECATION")
            val ai = pm.getActivityInfo(entry.component, 0)
            val banner = ai.loadBanner(pm) ?: ai.applicationInfo.loadBanner(pm)
            if (banner != null) banner to true else ai.loadIcon(pm) to false
        } catch (e: Exception) {
            null to false
        }
    }

    fun launch(context: Context, packageName: String): Boolean {
        val pm = context.packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(packageName)
            ?: pm.getLaunchIntentForPackage(packageName)
            ?: return false.also { Log.w(TAG, "No launch intent for $packageName") }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Launch failed for $packageName", e)
            false
        }
    }

    /** Finds an app by package name, or by label (case-insensitive). */
    fun find(context: Context, query: String): AppEntry? {
        val apps = list(context)
        return apps.firstOrNull { it.packageName == query }
            ?: apps.firstOrNull { it.label.equals(query, ignoreCase = true) }
    }

    fun labelFor(context: Context, packageName: String?): String? {
        if (packageName.isNullOrBlank()) return null
        return try {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(packageName, 0).loadLabel(pm).toString()
        } catch (e: Exception) {
            packageName
        }
    }
}
