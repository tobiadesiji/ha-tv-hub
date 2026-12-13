package uk.co.tsasystems.tvhub.service

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import uk.co.tsasystems.tvhub.R
import uk.co.tsasystems.tvhub.core.DeviceState
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.admin.AdminServer
import uk.co.tsasystems.tvhub.esphome.EspHomeServer
import uk.co.tsasystems.tvhub.mqtt.MqttBridge
import uk.co.tsasystems.tvhub.screensaver.ScreensaverActivity
import uk.co.tsasystems.tvhub.screensaver.ScreensaverConfig
import android.os.SystemClock
import kotlin.math.roundToInt

private val MUSIC_APPS = listOf(
    "com.spotify", "com.google.android.apps.youtube.music", "com.amazon.mp3", "com.apple.android.music",
    "com.aspiro.tidal", "deezer.android", "com.soundcloud", "tv.plex.labs.plexamp", "com.qobuz",
    "io.music_assistant", "com.pandora", "com.tunein", "radio.garden", "com.audials", "com.sonos",
)

/**
 * Foreground service that keeps the MQTT bridge alive and watches the TV's state
 * (screen, volume, foreground app).
 */
@OptIn(FlowPreview::class)
class HubService : LifecycleService() {

    companion object {
        private const val TAG = "HubService"
        private const val CHANNEL = "hub"
        private const val NOTIFICATION_ID = 1

        const val ACTION_MICROPHONE = "uk.co.tsasystems.tvhub.MICROPHONE"

        /**
         * Re-declares the service with the microphone type. Android only allows that while the app is
         * in front, so the launcher calls this when it becomes visible.
         */
        fun enableMicrophone(context: Context) {
            if (!uk.co.tsasystems.tvhub.voice.AudioCapture.hasPermission(context)) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, HubService::class.java).setAction(ACTION_MICROPHONE))
            } catch (e: Exception) {
                Log.w(TAG, "Could not enable microphone: ${e.message}")
            }
        }

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, HubService::class.java))
            } catch (e: Exception) {
                // Android 12+ refuses foreground-service starts from the background in some cases.
                // The launcher, boot receiver or accessibility service will start it again later.
                Log.w(TAG, "Could not start service now: ${e.message}")
            }
        }
    }

    private var bridge: MqttBridge? = null
    private var esphome: EspHomeServer? = null
    private var admin: AdminServer? = null
    private var pollJob: Job? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> {
                    DeviceState.screenOn.value = true
                    PowerControl.onScreen(context, true)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    DeviceState.screenOn.value = false
                    PowerControl.onScreen(context, false)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startAsForeground()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        startBridge()
        startEspHome()
        uk.co.tsasystems.tvhub.voice.VoiceAssistant.init(applicationContext)
        startAdmin()
        uk.co.tsasystems.tvhub.media.RoomPlayback.start(lifecycleScope, applicationContext)

        // Restart the bridge when connection settings change.
        lifecycleScope.launch {
            Prefs.changes
                .filter { it in setOf(Prefs.MQTT_HOST, Prefs.MQTT_PORT, Prefs.MQTT_USER, Prefs.MQTT_PASS, Prefs.MQTT_TLS, Prefs.NODE_ID, Prefs.DEVICE_NAME, Prefs.HA_URL, Prefs.INTEGRATION, Prefs.ADMIN_PORT, Prefs.VOICE_ENABLED) }
                .debounce(1500)
                .collect {
                    restartBridge()
                    restartEspHome()
                    uk.co.tsasystems.tvhub.voice.VoiceAssistant.refresh()
                    if (admin?.listeningPort != Prefs.adminPort) {
                        admin?.stopServer()
                        admin = null
                        startAdmin()
                    }
                }
        }

        // Music Assistant playing to this TV over Sendspin: show the now-playing screen when the
        // home screen (or nothing) is in front.
        lifecycleScope.launch {
            var was = false
            uk.co.tsasystems.tvhub.sendspin.Sendspin.state.collect { st ->
                val now = st.streaming && st.playing
                if (now && !was) {
                    delay(1500)
                    val fg = DeviceState.foregroundPackage.value.orEmpty()
                    if (uk.co.tsasystems.tvhub.music.MusicAssistant.onTv == "player" &&
                        DeviceState.screenOn.value && !uk.co.tsasystems.tvhub.kiosk.Kiosk.locked && (fg.isBlank() || fg == packageName)
                    ) {
                        uk.co.tsasystems.tvhub.music.NowPlayingActivity.open(this@HubService)
                    }
                }
                was = now
            }
        }

        // Music Assistant playing to this TV through Home Assistant's media player: the same.
        lifecycleScope.launch {
            uk.co.tsasystems.tvhub.media.UrlPlayer.state.collect { st ->
                if (st != uk.co.tsasystems.tvhub.media.UrlPlayer.State.PLAYING) return@collect
                delay(2500)
                if (uk.co.tsasystems.tvhub.media.UrlPlayer.state.value != uk.co.tsasystems.tvhub.media.UrlPlayer.State.PLAYING) return@collect
                withContext(Dispatchers.IO) { uk.co.tsasystems.tvhub.music.MusicAssistant.refreshNow() }
                val fg = DeviceState.foregroundPackage.value.orEmpty()
                if (uk.co.tsasystems.tvhub.music.MusicAssistant.onTv == "player" &&
                    uk.co.tsasystems.tvhub.music.MusicAssistant.now.value != null && DeviceState.screenOn.value &&
                    !uk.co.tsasystems.tvhub.kiosk.Kiosk.locked && (fg.isBlank() || fg == packageName)
                ) {
                    uk.co.tsasystems.tvhub.music.NowPlayingActivity.open(this@HubService)
                }
            }
        }

        // Kiosk mode: other apps lead back to the dashboard.
        lifecycleScope.launch {
            DeviceState.foregroundPackage.collect { uk.co.tsasystems.tvhub.kiosk.Kiosk.onForeground(this@HubService, it.orEmpty()) }
        }

        // Publish state changes.
        lifecycleScope.launch {
            combine(
                DeviceState.foregroundPackage,
                DeviceState.screenOn,
                DeviceState.screensaverActive,
                DeviceState.volumePercent,
            ) { _, _, _, _ -> Unit }
                .debounce(300)
                .collect {
                    bridge?.publishState()
                    esphome?.pushStates()
                }
        }

        // Wake word settings take effect without reconnecting anything.
        lifecycleScope.launch {
            Prefs.changes
                .filter { it in setOf(Prefs.WAKE_WORD_ENABLED, Prefs.WAKE_WORD, Prefs.WAKE_WORDS, Prefs.WAKE_SENSITIVITY) }
                .debounce(500)
                .collect {
                    uk.co.tsasystems.tvhub.voice.VoiceAssistant.forceReload()
                    esphome?.pushStates()
                }
        }

        // Launcher config from a URL, refreshed every 15 minutes.
        lifecycleScope.launch {
            while (true) {
                val url = Prefs.launcherConfigUrl
                if (url.isNotBlank()) {
                    val full = if (url.startsWith("/")) Prefs.haUrl + url else url
                    HaApi.fetchText(full)?.let { text ->
                        if (text != Prefs.launcherConfigJson && LauncherConfigStore.update(text)) bridge?.publishDiscovery()
                    }
                }
                delay(15 * 60_000L)
            }
        }

        // Updates: check shortly after start, then every 6 hours. With automatic updates on, install
        // only while nobody is using the TV (screen off or screensaver showing, nothing playing).
        uk.co.tsasystems.tvhub.update.Updater.init(applicationContext)
        uk.co.tsasystems.tvhub.media.UrlPlayer.init(applicationContext)
        // Keep the "Show camera" options in step with Home Assistant's cameras.
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            while (true) {
                delay(10 * 60_000L)
                if (uk.co.tsasystems.tvhub.overlay.CameraCatalog.refresh(force = true)) esphome?.refreshEntities()
            }
        }
        if (!uk.co.tsasystems.tvhub.BuildConfig.PLAY_STORE) lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            delay(90_000L)
            while (true) {
                val st = uk.co.tsasystems.tvhub.update.Updater.check()
                if (st.available && Prefs.autoUpdate) {
                    val am = getSystemService(AudioManager::class.java)
                    val idle = (!DeviceState.screenOn.value || DeviceState.screensaverActive.value) && am?.isMusicActive != true
                    if (idle) uk.co.tsasystems.tvhub.update.Updater.install()
                }
                delay(6 * 60 * 60_000L)
            }
        }

        pollJob = lifecycleScope.launch { pollLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_MICROPHONE) {
            val first = !micDeclared
            startAsForeground(withMicrophone = true)
            if (first && micDeclared) uk.co.tsasystems.tvhub.voice.VoiceAssistant.restartCapture()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        uk.co.tsasystems.tvhub.overlay.QuickControls.close()
        runCatching { unregisterReceiver(screenReceiver) }
        uk.co.tsasystems.tvhub.voice.VoiceAssistant.shutdown()
        uk.co.tsasystems.tvhub.sendspin.Sendspin.stop()
        esphome?.stop()
        esphome = null
        admin?.stopServer()
        admin = null
        bridge?.stop()
        bridge = null
        super.onDestroy()
    }

    private var micDeclared = false

    private fun startAsForeground(withMicrophone: Boolean = false) {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.service_channel), NotificationManager.IMPORTANCE_MIN)
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.service_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
        val base = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val mic = if (Build.VERSION.SDK_INT >= 30 && (withMicrophone || micDeclared)) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, base or mic)
            if (mic != 0) micDeclared = true
        } catch (e: Exception) {
            // Not allowed from the background: run without the microphone type for now.
            Log.w(TAG, "Microphone type refused: ${e.message}")
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, base)
        }
    }

    private fun startBridge() {
        bridge = MqttBridge(applicationContext, lifecycleScope).also { it.start() }
    }

    private fun startAdmin() {
        val port = Prefs.adminPort
        if (port <= 0) return
        try {
            admin = AdminServer(applicationContext, port).also { it.startServer() }
        } catch (e: Exception) {
            Log.w(TAG, "Admin page couldn't start on port $port: ${e.message}")
        }
    }

    private fun startEspHome() {
        // Sendspin first, so the ESPHome capabilities can carry its client id.
        uk.co.tsasystems.tvhub.sendspin.Sendspin.start(applicationContext)
        if (Prefs.esphomeEnabled) esphome = EspHomeServer(applicationContext).also { it.start() }
    }

    private fun restartEspHome() {
        esphome?.stop()
        esphome = null
        startEspHome()
    }

    private fun restartBridge() {
        Log.i(TAG, "Settings changed, restarting MQTT bridge")
        bridge?.stop()
        startBridge()
    }

    /** Polls things that have no reliable broadcast on TVs: volume, screen, foreground app. */
    private suspend fun pollLoop() {
        val pm = getSystemService(PowerManager::class.java)
        val am = getSystemService(AudioManager::class.java)
        while (true) {
            DeviceState.screenOn.value = pm.isInteractive
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            DeviceState.volumePercent.value =
                (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100.0 / max).roundToInt()
            idleScreensaver(am)
            // The accessibility service reports the foreground app instantly; usage stats are the fallback.
            if (!DeviceState.accessibilityActive.value) inputFromUsageStats()
            if (!DeviceState.accessibilityActive.value) foregroundFromUsageStats()?.let {
                DeviceState.foregroundPackage.value = it
            }
            delay(3000)
        }
    }

    /** True when what's playing is just music (a music app, or audio sent from Home Assistant), not video. */
    private fun musicOnly(): Boolean {
        if (uk.co.tsasystems.tvhub.sendspin.Sendspin.state.value.streaming) return true
        if (uk.co.tsasystems.tvhub.media.UrlPlayer.state.value == uk.co.tsasystems.tvhub.media.UrlPlayer.State.PLAYING) return true
        val np = uk.co.tsasystems.tvhub.media.MediaWatcher.now.value
        val pkg = np.app.lowercase()
        return np.state == uk.co.tsasystems.tvhub.media.NowPlaying.State.PLAYING &&
            MUSIC_APPS.any { pkg.startsWith(it) }
    }

    /** Starts the screensaver after the configured idle time, unless something is playing. */
    private fun idleScreensaver(am: AudioManager) {
        val cfg = ScreensaverConfig.load()
        // Button presses come from the accessibility service, or from usage access as a fallback.
        if (cfg.idleMinutes <= 0 || (!DeviceState.accessibilityActive.value && !hasUsageAccess())) return
        if (!DeviceState.screenOn.value || DeviceState.screensaverActive.value) return
        val now = SystemClock.elapsedRealtime()
        if (cfg.skipWhenPlaying && am.isMusicActive && !musicOnly()) {
            DeviceState.lastInputAt = now // playback counts as activity
            return
        }
        if (now - DeviceState.lastInputAt >= cfg.idleMinutes * 60_000L) {
            DeviceState.lastInputAt = now
            ScreensaverActivity.start(this)
        }
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(AppOpsManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** Without the accessibility service: any user interaction Android logged counts as input for the idle timer. */
    private fun inputFromUsageStats() {
        if (!hasUsageAccess()) return
        val usm = getSystemService(UsageStatsManager::class.java) ?: return
        val end = System.currentTimeMillis()
        val events = usm.queryEvents(end - 30_000, end)
        val e = UsageEvents.Event()
        var latest = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            if (e.eventType == 7 /* USER_INTERACTION */ || e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) latest = maxOf(latest, e.timeStamp)
        }
        if (latest > 0) {
            val ago = end - latest
            val at = SystemClock.elapsedRealtime() - ago
            if (at > DeviceState.lastInputAt) DeviceState.lastInputAt = at
        }
    }

    private fun foregroundFromUsageStats(): String? {
        if (!hasUsageAccess()) return null
        val usm = getSystemService(UsageStatsManager::class.java) ?: return null
        val end = System.currentTimeMillis()
        val events = usm.queryEvents(end - 60_000, end)
        val e = UsageEvents.Event()
        var last: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            @Suppress("DEPRECATION")
            if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) last = e.packageName
        }
        return last
    }
}
