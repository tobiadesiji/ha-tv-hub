package uk.co.tsasystems.tvhub.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.core.AppCatalog
import uk.co.tsasystems.tvhub.core.AppEntry
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.ha.HaEntityStream
import uk.co.tsasystems.tvhub.mqtt.MqttBridge
import uk.co.tsasystems.tvhub.service.HubService
import uk.co.tsasystems.tvhub.settings.SettingsActivity
import uk.co.tsasystems.tvhub.setup.PairActivity
import uk.co.tsasystems.tvhub.web.WebActivity

/** The home screen. Registered as HOME so it can replace the TV's launcher. */
class LauncherActivity : ComponentActivity() {

    companion object {
        fun bringToFront(context: Context) {
            val intent = Intent(context, LauncherActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            CommandRouter.startActivity(context, intent)
        }
    }

    private val stream = HaEntityStream()
    private val apps = MutableStateFlow<List<AppEntry>>(emptyList())

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            reloadApps()
            MqttBridge.current?.publishDiscovery()
        }
    }

    override fun onResume() {
        super.onResume()
        if (uk.co.tsasystems.tvhub.kiosk.Kiosk.locked) {
            // Kiosk mode: Home leads to the dashboard.
            uk.co.tsasystems.tvhub.kiosk.Kiosk.goToDashboard(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HubService.start(this)

        // First run, or the token is missing: show the phone pairing screen.
        if (savedInstanceState == null && uk.co.tsasystems.tvhub.setup.SetupActivity.needed()) {
            // New installs get the setup wizard; TVs that were already signed in skip it.
            if (Prefs.haToken.isBlank()) uk.co.tsasystems.tvhub.setup.SetupActivity.open(this)
            else Prefs.setInternal("setup_done", "1")
        }

        onBackPressedDispatcher.addCallback(this) {
            if (!uk.co.tsasystems.tvhub.setup.Permissions.isDefaultHome(this@LauncherActivity)) finish()
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(this, packageReceiver, filter, ContextCompat.RECEIVER_EXPORTED)

        // Live tile states while the home screen is visible; re-subscribes when the config changes.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    LauncherConfigStore.config.collect { cfg ->
                        val weather = cfg.weatherEntity ?: Prefs.weatherEntity.ifBlank { null }
                        stream.watch(
                            cfg.tiles.map { it.entity }.toSet() + cfg.glance.map { it.entity } + listOfNotNull(weather)
                        )
                    }
                } finally {
                    stream.stop()
                }
            }
        }

        setContent {
            val config by LauncherConfigStore.config.collectAsState()
            val appList by apps.collectAsState()
            val states by stream.states.collectAsState()

            TvHubTheme {
                LauncherScreen(
                    title = config.title ?: Prefs.deviceName.removeSuffix(" TV Hub"),
                    config = config,
                    apps = appList,
                    states = states,
                    onApp = { AppCatalog.launch(this, it.packageName) },
                    onTile = { entity -> lifecycleScope.launch { HaApi.activate(entity) } },
                    onService = { domain, service, data ->
                        lifecycleScope.launch { HaApi.callService(domain, service, data) }
                    },
                    onDashboard = { path -> WebActivity.open(this, Prefs.haUrl + path) },
                    onSettings = { startActivity(Intent(this, SettingsActivity::class.java)) },
                    onQuickControls = { uk.co.tsasystems.tvhub.overlay.QuickControls.toggle(this) },
                    onCameras = { startActivity(Intent(this, uk.co.tsasystems.tvhub.cameras.CamerasActivity::class.java)) },
                    onRoomSetup = { uk.co.tsasystems.tvhub.setup.SetupActivity.open(this) },
                    onSystemSettings = {
                        CommandRouter.startActivity(this, Intent(Settings.ACTION_SETTINGS))
                    },
                    onToggleFavourite = { pkg -> lifecycleScope.launch(Dispatchers.IO) { LauncherConfigStore.toggleFavourite(pkg) } },
                    onMoveFavourite = { pkg, d -> lifecycleScope.launch(Dispatchers.IO) { LauncherConfigStore.moveFavourite(pkg, d) } },
                    onSetHidden = { pkg, h -> lifecycleScope.launch(Dispatchers.IO) { LauncherConfigStore.setHidden(pkg, h) } },
                    onAppInfo = { pkg ->
                        CommandRouter.startActivity(
                            this,
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$pkg")),
                        )
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        reloadApps()
        HubService.enableMicrophone(this)
        // Home Assistant's default entity icons (cached; refreshed daily).
        kotlin.concurrent.thread(isDaemon = true) { HaIcons.refresh() }
    }

    override fun onStop() {
        uk.co.tsasystems.tvhub.overlay.QuickControls.closeFor(this)
        super.onStop()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(packageReceiver) }
        super.onDestroy()
    }

    private fun reloadApps() {
        lifecycleScope.launch {
            apps.value = withContext(Dispatchers.IO) { AppCatalog.list(this@LauncherActivity) }
        }
    }
}
