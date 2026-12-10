package uk.co.tsasystems.tvhub.setup

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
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

        fun open(context: Context) {
            context.startActivity(Intent(context, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private var tick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { SetupScreen(tick) { finishSetup() } }
    }

    override fun onResume() {
        super.onResume()
        tick++ // re-check permissions after coming back from a settings screen
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        tick++
    }

    private fun finishSetup() {
        Prefs.setInternal(DONE, "1")
        startActivity(Intent(this, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
}

private val Bg = Color(0xFF151311)
private val Panel = Color(0xFF221F1B)
private val Raised = Color(0xFF2F2A25)
private val Amber = Color(0xFFF0A64A)
private val Muted = Color(0xFFB3AA9E)
private val Ok = Color(0xFF7FC77F)
private val Warn = Color(0xFFE4A15A)

private val STEPS = listOf("Welcome", "Home Assistant", "Permissions", "Finish")

@Composable
private fun SetupScreen(tick: Int, onFinish: () -> Unit) {
    var step by remember { mutableIntStateOf(0) }
    Row(Modifier.fillMaxSize().background(Bg).padding(56.dp)) {
        Column(Modifier.width(260.dp).fillMaxHeight()) {
            Text("HA TV Hub", color = Amber, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text("Setup", color = Muted, fontSize = 16.sp)
            Spacer(Modifier.height(36.dp))
            STEPS.forEachIndexed { i, name ->
                Row(Modifier.padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(30.dp).background(if (i <= step) Amber else Raised, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("${i + 1}", color = if (i <= step) Color(0xFF2A1A05) else Muted, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(14.dp))
                    Text(name, color = if (i == step) Color.White else Muted, fontSize = 18.sp)
                }
            }
            Spacer(Modifier.weight(1f))
            Text("Unofficial. Not affiliated with or endorsed by Home Assistant or the Open Home Foundation.", color = Muted, fontSize = 12.sp)
            Text("Version ${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 12.sp)
        }
        Spacer(Modifier.width(48.dp))
        Box(Modifier.fillMaxSize()) {
            when (step) {
                0 -> WelcomeStep { step = 1 }
                1 -> HomeAssistantStep(tick, back = { step = 0 }) { step = 2 }
                2 -> PermissionsStep(tick, back = { step = 1 }) { step = 3 }
                else -> FinishStep(back = { step = 2 }, onFinish)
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
            containerColor = if (primary) Amber.copy(alpha = 0.85f) else Raised,
            contentColor = if (primary) Color(0xFF2A1A05) else Color.White,
            focusedContainerColor = if (primary) Amber else Color.White,
            focusedContentColor = Color(0xFF1B1815),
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
private fun WelcomeStep(next: () -> Unit) {
    Column {
        Heading(
            "Welcome",
            "HA TV Hub turns this TV into part of your smart home: a home screen with your rooms and apps, " +
                "camera and doorbell pop-ups, a screensaver, voice control with Assist, and full control from Home Assistant.\n\n" +
                "Setup takes a few minutes. You can skip any step and come back to it from Settings.",
        )
        Nav(null, "Start", next = next)
    }
}

@Composable
private fun StatusLine(ok: Boolean, text: String, detail: String = "") {
    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 7.dp).size(12.dp).background(if (ok) Ok else Warn, CircleShape))
        Spacer(Modifier.width(14.dp))
        Column {
            Text(text, color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Medium)
            if (detail.isNotBlank()) Text(detail, color = Muted, fontSize = 15.sp, lineHeight = 21.sp, modifier = Modifier.widthIn(max = 720.dp))
        }
    }
}

@Composable
private fun HomeAssistantStep(tick: Int, back: () -> Unit, next: () -> Unit) {
    fun read() = Triple(Prefs.haToken.isNotBlank(), (EspHomeServer.current?.clientCount ?: 0) > 0, EncryptionKey.get() != null)
    var status by remember { mutableStateOf(read()) }
    LaunchedEffect(tick) { while (true) { status = read(); delay(2000) } }
    val (signedIn, connected, encrypted) = status
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Column {
        Heading(
            "Connect to Home Assistant",
            "Sign in with your phone, then add the TV in Home Assistant. It appears there by itself as a discovered ESPHome device.",
        )
        StatusLine(
            signedIn,
            if (signedIn) "Signed in to ${Prefs.haUrl}" else "Not signed in",
            if (signedIn) "" else "Choose Sign in with phone and scan the code. You need a Home Assistant administrator account.",
        )
        StatusLine(
            connected,
            if (connected) "Home Assistant is connected" else "Waiting for Home Assistant",
            if (connected) {
                if (encrypted) "The connection is encrypted." else "Home Assistant will set up encryption by itself shortly."
            } else {
                "In Home Assistant open Settings, Devices and services. Under Discovered, add \"${Prefs.deviceName}\" (ESPHome) and choose its area."
            },
        )
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            val fr = remember { FocusRequester() }
            Button(if (signedIn) "Continue" else "Skip for now", Modifier.focusRequester(fr), primary = signedIn, onClick = next)
            Button(if (signedIn) "Sign in again" else "Sign in with phone", primary = !signedIn) { PairActivity.open(ctx) }
            Button("Back", onClick = back)
            LaunchedEffect(Unit) { runCatching { fr.requestFocus() } }
        }
    }
}

@Composable
private fun PermissionsStep(tick: Int, back: () -> Unit, next: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val activity = ctx as android.app.Activity
    var missing by remember { mutableStateOf<String?>(null) }
    // Re-read each permission whenever the activity resumes (tick changes).
    val grantedNow = remember(tick) { Permissions.all.associate { it.id to runCatching { it.granted(ctx) }.getOrDefault(false) } }
    Row {
        Column(Modifier.weight(1f)) {
            Heading(
                "Permissions",
                "Each one adds features; the app works without them. Some TVs hide these settings: then the screen shows the command to run from a computer.",
            )
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                items(Permissions.all, key = { it.id }) { p ->
                    val granted = grantedNow[p.id] == true
                    Surface(
                        onClick = { if (!granted && !p.request(activity)) missing = p.id },
                        modifier = Modifier.fillMaxWidth(),
                        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
                        colors = ClickableSurfaceDefaults.colors(
                            containerColor = Panel, contentColor = Color.White,
                            focusedContainerColor = Raised, focusedContentColor = Color.White,
                        ),
                        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
                    ) {
                        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(12.dp).background(if (granted) Ok else Warn, CircleShape))
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                Text(p.title, fontSize = 19.sp, fontWeight = FontWeight.Medium)
                                Text(p.unlocks, color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
                                if (missing == p.id && !granted) {
                                    Spacer(Modifier.height(6.dp))
                                    Text("This TV has no screen for it. From a computer with ADB:", color = Warn, fontSize = 14.sp)
                                    Text(p.adb, color = Color.White, fontSize = 14.sp)
                                }
                            }
                            Spacer(Modifier.width(16.dp))
                            Text(if (granted) "On" else "Turn on", color = if (granted) Ok else Amber, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            Nav(back, "Continue", focusNext = false, next = next)
        }
    }
}

@Composable
private fun FinishStep(back: () -> Unit, onFinish: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val ip = remember { Net.localIp(ctx) }
    val url = if (ip != null && Prefs.adminPort > 0) "http://$ip:${Prefs.adminPort}" else null
    val qr = remember(url) { url?.let { qrBitmap(it, 360) } }
    Row {
        Column(Modifier.weight(1f)) {
            Heading(
                "All set",
                "Customise the home screen, screensaver, voice and pop-ups from your phone or computer on the admin page" +
                    (if (url != null) ":\n$url" else ".") +
                    "\n\nUpdates install from GitHub; choose Stable or Beta on the admin page's Device tab.",
            )
            Nav(back, "Go to the home screen", next = onFinish)
        }
        if (qr != null) {
            Spacer(Modifier.width(32.dp))
            Box(Modifier.background(Color.White, RoundedCornerShape(16.dp)).padding(16.dp)) {
                Image(qr.asImageBitmap(), contentDescription = "Admin page address", modifier = Modifier.size(220.dp))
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
