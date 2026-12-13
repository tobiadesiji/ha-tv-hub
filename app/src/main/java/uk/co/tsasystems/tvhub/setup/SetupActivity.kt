package uk.co.tsasystems.tvhub.setup

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.collectAsState
import uk.co.tsasystems.tvhub.core.DeviceState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.compose.BackHandler
import uk.co.tsasystems.tvhub.BuildConfig
import uk.co.tsasystems.tvhub.core.Net
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.esphome.EncryptionKey
import uk.co.tsasystems.tvhub.esphome.EspHomeServer
import uk.co.tsasystems.tvhub.launcher.LauncherActivity

/**
 * First-run setup on the TV: sign in to Home Assistant, add the TV there, and grant what the TV
 * allows. Every step can be skipped; the checklist stays reachable from Settings and the admin page.
 */
class SetupActivity : ComponentActivity() {
    companion object {
        private const val DONE = "setup_done"

        fun needed(): Boolean = Prefs.getRaw(DONE) != "1"

        private const val PERMISSIONS = "permissions"

        fun openPermissions(context: Context) {
            context.startActivity(Intent(context, SetupActivity::class.java).putExtra(PERMISSIONS, true))
        }

        fun open(context: Context) {
            val intent = Intent(context, SetupActivity::class.java)
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    private var tick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            if (intent.getBooleanExtra(PERMISSIONS, false)) {
                Box(Modifier.fillMaxSize().background(Bg).padding(horizontal = 48.dp, vertical = 22.dp)) {
                    PermissionsStep(tick, null) { finish() }
                }
            } else SetupScreen(tick) { finishSetup() }
        }
    }

    override fun onResume() {
        super.onResume()
        tick++ // re-check permissions after coming back from a settings screen
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 41 && grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED)
            uk.co.tsasystems.tvhub.service.HubService.enableMicrophone(this)
        tick++
    }

    private fun finishSetup() {
        Prefs.setInternal(DONE, "1")
        startActivity(Intent(this, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
}

private val Bg = Color(0xFF081221)
private val Panel = Color(0xFF142439)
private val Raised = Color(0xFF233956)
private val Accent = Color(0xFF83D4FF)
private val Muted = Color(0xFFB4C7DB)
private val Ok = Color(0xFF7FC77F)

private val STEPS = listOf("Connect", "Your room", "Ready")

@Composable
private fun SetupScreen(tick: Int, onFinish: () -> Unit) {
    var step by rememberSaveable { mutableIntStateOf(0) }
    BackHandler(step > 0) { step = if (step == 3) 2 else step - 1 }
    Row(Modifier.fillMaxSize().background(Bg).padding(32.dp)) {
        Column(Modifier.width(190.dp).fillMaxHeight()) {
            Text("HA TV Hub", color = Accent, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text("Setup", color = Muted, fontSize = 16.sp)
            Spacer(Modifier.height(36.dp))
            STEPS.forEachIndexed { i, name ->
                Row(Modifier.padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(30.dp).background(if (i <= step) Accent else Raised, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("${i + 1}", color = if (i <= step) Color(0xFF0A2039) else Muted, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(14.dp))
                    Text(name, color = if (i == step) Color.White else Muted, fontSize = 18.sp)
                }
            }
            Spacer(Modifier.weight(1f))
            Text("Unofficial. Not affiliated with or endorsed by Home Assistant or the Open Home Foundation.", color = Muted, fontSize = 12.sp)
            Text("Version ${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 12.sp)
        }
        Spacer(Modifier.width(24.dp))
        Box(Modifier.fillMaxSize()) {
            when (step) {
                0 -> HomeAssistantStep(tick, back = onFinish) { step = 1 }
                1 -> RoomStep(back = { step = 0 }) { step = 2 }
                2 -> FinishStep(back = { step = 1 }, options = { step = 3 }, onFinish = onFinish)
                else -> PermissionsStep(tick, back = { step = 2 }) { step = 2 }
            }
        }
    }
}

@Composable
private fun Heading(title: String, body: String) {
    Text(title, color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(10.dp))
    Text(body, color = Muted, fontSize = 18.sp, lineHeight = 26.sp, modifier = Modifier.widthIn(max = 760.dp))
    Spacer(Modifier.height(28.dp))
}

@Composable
private fun Button(label: String, modifier: Modifier = Modifier, primary: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(52.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(26.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (primary) Accent.copy(alpha = 0.85f) else Raised,
            contentColor = if (primary) Color(0xFF0A2039) else Color.White,
            focusedContainerColor = if (primary) Accent else Color.White,
            focusedContentColor = Color(0xFF09172A),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
    ) {
        Box(Modifier.padding(horizontal = 26.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
            Text(label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun Nav(back: (() -> Unit)?, nextLabel: String, focusNext: Boolean = true, next: () -> Unit) {
    val fr = remember { FocusRequester() }
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Button(nextLabel, Modifier.focusRequester(fr), primary = true, onClick = next)
        if (back != null) Button("Back", onClick = back)
    }
    if (focusNext) LaunchedEffect(Unit) { runCatching { fr.requestFocus() } }
}

@Composable
private fun HomeAssistantStep(tick: Int, back: () -> Unit, next: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val signedIn = remember(tick) { Prefs.haConfigured }
    Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.Center) {
        Heading(
            if (signedIn) "Connected to Home Assistant" else "Welcome to HA TV Hub",
            if (signedIn) Prefs.haUrl else
                "Use your phone on the same network to scan a QR code. Confirm the address on this TV and sign in on your phone.",
        )
        val fr = remember { FocusRequester() }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Button(if (signedIn) "Choose room" else "Pair with phone", Modifier.focusRequester(fr), primary = true) {
                if (signedIn) next() else PairActivity.open(ctx)
            }
            Button(if (signedIn) "Keep my layout" else "Use apps only", onClick = back)
        }
        Spacer(Modifier.height(24.dp))
        Text("You can keep your usual home screen. Run setup again from TV Hub settings at any time.", color = Muted, fontSize = 16.sp)
        LaunchedEffect(tick) { runCatching { fr.requestFocus() } }
    }
}

private data class Room(val id: String, val name: String, val ids: List<String>)

private suspend fun rooms(): List<Room>? = withContext(Dispatchers.IO) {
    val json = HaApi.templateBlocking("""
        {% set ns = namespace(items=[]) %}
        {% for id in areas() %}
          {% set ns.items = ns.items + [dict(id=id, name=area_name(id), entities=area_entities(id) | list)] %}
        {% endfor %}
        {{ ns.items | tojson }}
    """.trimIndent()) ?: return@withContext null
    runCatching {
        val array = JSONArray(json)
        val domains = listOf("light", "climate", "switch", "cover", "fan", "media_player", "scene", "camera")
        (0 until array.length()).map { i ->
            val row = array.getJSONObject(i)
            val entities = row.getJSONArray("entities")
            Room(row.optString("id"), row.getString("name"), (0 until entities.length()).map { entities.getString(it) }
                .filter { it.substringBefore('.') in domains }
                .sortedBy { domains.indexOf(it.substringBefore('.')) })
        }.sortedBy { it.name }
    }.getOrNull()
}

@Composable
private fun RoomStep(back: () -> Unit, next: () -> Unit) {
    var options by remember { mutableStateOf<List<Room>?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        loaded = false
        options = rooms()
        loaded = true
    }
    Column {
        Heading("Choose a room", when {
            !loaded -> "Looking for rooms in Home Assistant…"
            options == null -> "Could not load rooms. Try again or customise the layout later."
            options.isNullOrEmpty() -> "No rooms yet. Add areas in Home Assistant or continue without one."
            else -> "Preview the devices below. Select a room to add up to eight controls. Existing tiles stay in place."
        })
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp)) {
            items(options.orEmpty()) { room ->
                val tiles = room.ids.filterNot { it.startsWith("camera.") }.take(8)
                val cameras = room.ids.filter { it.startsWith("camera.") }
                Column {
                    Button(room.name) {
                        LauncherConfigStore.edit { cfg ->
                            val existing = cfg.optJSONArray("tiles") ?: JSONArray()
                            val used = (0 until existing.length()).map { existing.optJSONObject(it)?.optString("entity") }.toSet()
                            tiles.filterNot { it in used }.forEach { existing.put(JSONObject().put("entity", it)) }
                            if (!cfg.has("sections")) cfg.put("sections", JSONArray(listOf("favourites","tiles","apps","glance","rooms","music","dashboards")))
                            if (!cfg.has("theme")) cfg.put("theme", "dusk")
                            if (!cfg.has("dashboards")) cfg.put("dashboards", JSONArray().put(JSONObject().put("name", "Overview").put("path", "/lovelace")))
                            cfg.put("tiles", existing).put("title", room.name).put("room_area", room.id).put("room_cameras", JSONArray(cameras))
                        }
                        next()
                    }
                    Text((tiles + cameras).joinToString("  ·  ") { it.substringAfter('.').replace('_', ' ') }
                        .ifBlank { "Room name only" }, color = Muted, fontSize = 15.sp, maxLines = 2)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Nav(back, "Skip room", focusNext = false, next = next)
            if (loaded && options == null) Button("Retry") { attempt++ }
        }
    }
}

@Composable
private fun PermissionsStep(tick: Int, back: (() -> Unit)?, next: () -> Unit) {
    val activity = androidx.compose.ui.platform.LocalContext.current as android.app.Activity
    val active by DeviceState.accessibilityActive.collectAsState()
    val grantedNow = remember(tick, active) {
        Permissions.all.associate { it.id to runCatching { it.granted(activity) }.getOrDefault(false) }
    }
    var capture by remember(tick) { mutableStateOf(Prefs.homeOverride) }
    var missing by remember(tick) { mutableStateOf<String?>(null) }
    val first = remember { FocusRequester() }
    Column(Modifier.fillMaxSize()) {
        Text("Permissions", color = Color.White, fontSize = 29.sp, fontWeight = FontWeight.Bold)
        Text("All optional. Use ↑ and ↓ to move, OK to manage and Back to leave.",
            color = Muted, fontSize = 15.sp)
        // Keep the short list and its footer in one focus chain. A fixed footer can take
        // focus before the next off-screen lazy row has been composed on smaller TVs.
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Permissions.all.forEach { p ->
                val granted = grantedNow[p.id] == true
                val service = p.id == "accessibility"
                val viaService = p.id == "overlay" && !granted && active
                val label = when {
                    service && granted && !active -> "Check service"
                    viaService -> "Via service"
                    granted -> "On"
                    else -> "Manage"
                }
                val detail = when {
                    missing == p.id -> "No direct shortcut. Look under Apps → Special app access in TV settings."
                    service && granted && !active -> "Selected but not connected. Check the service in Accessibility."
                    viaService -> "Pop-ups already work through Accessibility. No extra permission is needed."
                    else -> p.unlocks
                }
                PermissionRow(p.title, detail, label, if (service) active else granted || viaService,
                    if (service) Modifier.focusRequester(first) else Modifier) {
                    if (granted && p.id == "microphone") {
                        Permissions.appInfo(activity)
                    } else if (!p.request(activity)) missing = p.id
                }
                if (service) {
                    PermissionRow("Home button", if (active)
                        "Open the hub when you press Home. Some TVs reserve this button."
                    else "Enable Accessibility first. You can also choose Default home app below.",
                        if (!active) "Set up" else if (capture) "On · Disable" else "Off · Enable", active && capture) {
                        if (!active) Permissions.requestAccessibility(activity)
                        else {
                            capture = !capture
                            Prefs.homeOverride = capture
                        }
                    }
                }
            }
            Nav(back, if (back == null) "Done" else "Continue", focusNext = false, next = next)
        }
    }
    LaunchedEffect(Unit) { first.requestFocus() }
}

@Composable
private fun PermissionRow(title: String, detail: String, label: String, enabled: Boolean,
                          modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(14.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Panel, contentColor = Color.White,
            focusedContainerColor = Color(0xFF234D73), focusedContentColor = Color.White,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.01f),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(if (enabled) Ok else Muted, CircleShape))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                Text(detail, color = Muted, fontSize = 14.sp, lineHeight = 19.sp)
            }
            Spacer(Modifier.width(12.dp))
            Text(label, color = if (enabled) Ok else Accent, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun FinishStep(back: () -> Unit, options: () -> Unit, onFinish: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val ip = remember { Net.localIp(ctx) }
    val url = if (ip != null && Prefs.adminPort > 0) "http://$ip:${Prefs.adminPort}" else null
    val qr = remember(url) { url?.let { qrBitmap(it, 360) } }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f)) {
            Heading("Ready to go", "Choose a tile to control it. Hold OK on an app to add it to Favourites." +
                (if (url != null) "\n\nScan to customise this TV from your phone." else ""))
            Nav(back, "Open hub", next = onFinish)
            Spacer(Modifier.height(12.dp))
            Button("Optional features", onClick = options)
        }
        if (qr != null) {
            Box(Modifier.background(Color.White, RoundedCornerShape(16.dp)).padding(14.dp)) {
                Image(qr.asImageBitmap(), "Admin page address", Modifier.size(164.dp))
            }
        }
    }
}

private fun qrBitmap(text: String, size: Int): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
    for (x in 0 until size) for (y in 0 until size) bmp.setPixel(x, y, if (m[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    return bmp
}
