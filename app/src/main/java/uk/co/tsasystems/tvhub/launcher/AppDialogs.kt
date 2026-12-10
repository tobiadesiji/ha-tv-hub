@file:OptIn(ExperimentalTvMaterial3Api::class)

package uk.co.tsasystems.tvhub.launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import uk.co.tsasystems.tvhub.core.AppEntry

@Composable
private fun Panel(title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
            Column(
                Modifier
                    .widthIn(min = 460.dp, max = 820.dp)
                    .heightIn(max = 640.dp)
                    .background(Color(0xF0121A2B), RoundedCornerShape(24.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(title, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                content()
                Text("Back to close", fontSize = 13.sp, color = Color.White.copy(alpha = 0.45f), modifier = Modifier.align(Alignment.End))
            }
        }
    }
}

/** Opened by holding OK on an app: favourite, reorder, hide, app info. */
@Composable
fun AppOptionsDialog(
    app: AppEntry,
    favouriteIndex: Int,
    favouriteCount: Int,
    onFavourite: () -> Unit,
    onMove: (Int) -> Unit,
    onHide: () -> Unit,
    onAppInfo: () -> Unit,
    onDismiss: () -> Unit,
) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(100); runCatching { first.requestFocus() } }
    val isFavourite = favouriteIndex >= 0
    Panel(app.label, onDismiss) {
        DetailSection("Home screen") {
            ChipButton(if (isFavourite) "Remove from favourites" else "Add to favourites", Modifier.focusRequester(first), active = isFavourite) {
                onFavourite()
            }
            ChipButton("Hide app") { onHide() }
        }
        if (isFavourite && favouriteCount > 1) {
            DetailSection("Position in favourites · ${favouriteIndex + 1} of $favouriteCount") {
                ChipButton("Move left") { onMove(-1) }
                ChipButton("Move right") { onMove(1) }
                ChipButton("Move to start") { onMove(-favouriteIndex) }
            }
        }
        DetailSection("App") {
            ChipButton("App info") { onAppInfo() }
        }
    }
}

/** Lists hidden apps so they can be brought back. */
@Composable
fun HiddenAppsDialog(apps: List<AppEntry>, onShow: (AppEntry) -> Unit, onOpen: (AppEntry) -> Unit, onDismiss: () -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(apps.size) { delay(100); runCatching { first.requestFocus() } }
    Panel("Hidden apps", onDismiss) {
        if (apps.isEmpty()) {
            Text("No hidden apps.", color = Color.White.copy(alpha = 0.7f), fontSize = 16.sp)
        }
        apps.forEachIndexed { i, app ->
            DetailSection(app.label) {
                ChipButton("Show on home screen", if (i == 0) Modifier.focusRequester(first) else Modifier) { onShow(app) }
                ChipButton("Open") { onOpen(app) }
            }
        }
    }
}
