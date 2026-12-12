package uk.co.tsasystems.tvhub.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Request
import org.json.JSONObject
import uk.co.tsasystems.tvhub.BuildConfig
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.esphome.EspHomeServer
import uk.co.tsasystems.tvhub.ha.HaApi
import java.io.File
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Updates from GitHub releases. Stable = the latest release; Beta = the rolling "dev" pre-release.
 * Each release carries version.json (version code, file name, SHA-256). A download is installed only if
 * its SHA-256 matches and it is signed with the same key as the installed app.
 */
object Updater {
    private const val TAG = "Updater"
    private const val REPO = "tobiadesiji/ha-tv-hub"
    const val ACTION_INSTALL_RESULT = "uk.co.tsasystems.tvhub.INSTALL_RESULT"

    data class Remote(
        val versionCode: Int,
        val versionName: String,
        val channel: String,
        val apkUrl: String,
        val sha256: String,
        val notes: String,
        val pageUrl: String,
    )

    data class State(
        val checking: Boolean = false,
        val latest: Remote? = null,
        val lastChecked: Long = 0,
        val downloading: Boolean = false,
        val progress: Int = 0,
        val error: String = "",
    ) {
        val available: Boolean get() = latest != null && latest.channel == Prefs.updateChannel && latest.versionCode > BuildConfig.VERSION_CODE
        val busy: Boolean get() = checking || downloading
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private lateinit var app: Context

    fun init(context: Context) {
        app = context.applicationContext
    }

    private fun update(f: (State) -> State) {
        _state.value = f(_state.value)
        EspHomeServer.current?.pushStates()
    }

    private fun get(url: String): okhttp3.Response = HaApi.http.newCall(
        Request.Builder().url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "ha-tv-hub/${BuildConfig.VERSION_NAME}")
            .build(),
    ).execute()

    private fun json(url: String): JSONObject = get(url).use { r ->
        if (!r.isSuccessful) error(if (r.code == 404) "No ${Prefs.updateChannel} release published yet" else "GitHub answered ${r.code}")
        JSONObject(r.body!!.string())
    }

    /** Looks for a newer build on the chosen channel. Blocking. */
    fun check(): State {
        update { it.copy(checking = true, error = "") }
        return try {
            val release = if (Prefs.updateChannel == "stable") {
                json("https://api.github.com/repos/$REPO/releases/latest")
            } else {
                json("https://api.github.com/repos/$REPO/releases/tags/dev")
            }
            val assets = release.optJSONArray("assets")
            val byName = HashMap<String, String>()
            if (assets != null) for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                byName[a.optString("name")] = a.optString("browser_download_url")
            }
            val versionUrl = byName["version.json"] ?: error("This release has no version.json (it's older than the updater)")
            val v = JSONObject(get(versionUrl).use { it.body!!.string() })
            val apkUrl = byName[v.optString("apk")] ?: byName.entries.firstOrNull { it.key.endsWith(".apk") }?.value
                ?: error("This release has no APK")
            val remote = Remote(
                versionCode = v.getInt("versionCode"),
                versionName = v.optString("versionName"),
                channel = v.optString("channel"),
                apkUrl = apkUrl,
                sha256 = v.optString("sha256").lowercase(),
                notes = release.optString("body").trim(),
                pageUrl = release.optString("html_url"),
            )
            update { it.copy(checking = false, latest = remote, lastChecked = System.currentTimeMillis()) }
            Log.i(TAG, "Checked ${Prefs.updateChannel}: ${remote.versionName} (${remote.versionCode}), installed ${BuildConfig.VERSION_CODE}")
            _state.value
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed: ${e.message}")
            update { it.copy(checking = false, latest = null, error = e.message ?: "Update check failed", lastChecked = System.currentTimeMillis()) }
            _state.value
        }
    }

    fun canInstall(): Boolean = app.packageManager.canRequestPackageInstalls()

    /** Downloads, verifies and installs the latest build in the background. */
    fun install() {
        if (_state.value.busy) return
        thread(name = "update-install", isDaemon = true) {
            try {
                val remote = _state.value.latest?.takeIf { _state.value.available } ?: check().latest
                    ?.takeIf { _state.value.available } ?: error("Already up to date")
                if (!canInstall()) {
                    error("Allow HA TV Hub to install apps: Settings, Apps, Special app access, Install unknown apps")
                }
                update { it.copy(downloading = true, progress = 0, error = "") }
                val file = File(app.cacheDir, "update.apk")
                download(remote.apkUrl, file)
                val sha = sha256(file)
                if (sha != remote.sha256) error("The download is damaged (checksum mismatch)")
                verifySignature(file)
                installApk(file)
            } catch (e: Exception) {
                Log.w(TAG, "Update failed: ${e.message}")
                update { it.copy(downloading = false, error = e.message ?: "Update failed") }
            }
        }
    }

    private fun download(url: String, to: File) {
        get(url).use { r ->
            if (!r.isSuccessful) error("Download failed (${r.code})")
            val body = r.body!!
            val total = body.contentLength().takeIf { it > 0 }
            body.byteStream().use { input ->
                to.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total != null) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                update { it.copy(progress = pct) }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("DEPRECATION")
    private fun signerDigests(pkgSigs: Array<android.content.pm.Signature>?): Set<String> =
        pkgSigs.orEmpty().map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()

    @Suppress("DEPRECATION")
    private fun verifySignature(apk: File) {
        val pm = app.packageManager
        val (mine, theirs) = if (Build.VERSION.SDK_INT >= 28) {
            val flag = PackageManager.GET_SIGNING_CERTIFICATES
            val installed = pm.getPackageInfo(app.packageName, flag).signingInfo
            val archive = pm.getPackageArchiveInfo(apk.path, flag)?.signingInfo ?: error("The download isn't a valid app")
            signerDigests(installed?.apkContentsSigners) to signerDigests(archive.apkContentsSigners)
        } else {
            signerDigests(pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNATURES).signatures) to
                signerDigests(pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)?.signatures)
        }
        val pkg = pm.getPackageArchiveInfo(apk.path, 0)?.packageName
        if (pkg != app.packageName) error("The download is a different app")
        if (mine.isEmpty() || mine != theirs) {
            error("This build is signed with a different key than the installed app, so Android won't update it. Reinstall from GitHub instead.")
        }
    }

    private fun installApk(apk: File) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(app, InstallResultReceiver::class.java).setAction(ACTION_INSTALL_RESULT)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            session.commit(PendingIntent.getBroadcast(app, id, intent, flags).intentSender)
        }
        update { it.copy(progress = 100) }
        Log.i(TAG, "Install session $id committed")
    }

    internal fun onInstallResult(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // First self-update (or older Android): Android asks the user to confirm on the TV.
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { runCatching { context.startActivity(it) } }
            }
            PackageInstaller.STATUS_SUCCESS -> Log.i(TAG, "Update installed")
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Install failed ($status)"
                Log.w(TAG, "Install failed: $msg")
                update { it.copy(downloading = false, error = msg) }
            }
        }
    }

    /** For the ESPHome update entity and the admin page. */
    fun toJson(): JSONObject {
        val s = _state.value
        return JSONObject()
            .put("current", BuildConfig.VERSION_NAME)
            .put("current_code", BuildConfig.VERSION_CODE)
            .put("channel", Prefs.updateChannel)
            .put("auto", Prefs.autoUpdate)
            .put("checking", s.checking)
            .put("downloading", s.downloading)
            .put("progress", s.progress)
            .put("available", s.available)
            .put("latest", s.latest?.versionName ?: "")
            .put("latest_code", s.latest?.versionCode ?: 0)
            .put("notes", s.latest?.notes ?: "")
            .put("url", s.latest?.pageUrl ?: "https://github.com/$REPO/releases")
            .put("last_checked", s.lastChecked)
            .put("error", s.error)
            .put("can_install", runCatching { canInstall() }.getOrDefault(false))
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updater.onInstallResult(context, intent)
}
