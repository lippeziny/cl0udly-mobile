package app.ocmobile.ui.screens

import android.app.Activity
import android.content.ContextWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import app.ocmobile.Graph
import app.ocmobile.data.Report
import app.ocmobile.ui.Nav
import app.ocmobile.ui.components.IconBtn
import app.ocmobile.ui.components.OcSwitch
import app.ocmobile.ui.components.OcTextField
import app.ocmobile.ui.components.SmallButton
import app.ocmobile.ui.components.TopBar
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.openLink
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import app.ocmobile.ui.theme.screenBackdrop
import kotlinx.coroutines.launch

/** Report a problem: description + screenshot + collected logs go into an issue on the fork. */
@Composable
fun ReportScreen(nav: Nav) {
    val c = Oc.c
    val ctx = LocalContext.current
    val activity = ctx as? Activity ?: (ctx as? ContextWrapper)?.baseContext as? Activity
    val scope = rememberCoroutineScope()
    var what by remember { mutableStateOf("") }
    var shot by remember { mutableStateOf(Report.lastShot?.takeIf { it.isFile }) }
    var includeMessages by remember { mutableStateOf(true) }
    var includeShot by remember { mutableStateOf(shot != null) }
    var busy by remember { mutableStateOf(false) }
    var step by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var url by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().screenBackdrop("Report")) {
        TopBar("Report a problem", left = { IconBtn(Ic.Back, { nav.pop() }) })
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(top = 4.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Txt(
                "Describe what you did and what happened. The report also carries the device, server state and log, WARP routes, sessions running or not, and the last messages of up to 3 chats.",
                size = 14.sp, color = c.textDim, lineHeight = 20.sp,
            )
            OcTextField(
                what, { what = it }, Modifier.fillMaxWidth(),
                placeholder = "What you did and what happened", singleLine = false, minLines = 3, maxLines = 6,
            )

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Txt("Screenshot", size = 15.sp, color = c.text, weight = FontWeight.Medium)
                SmallButton(if (shot != null) "Retake" else "Take screenshot", {
                    scope.launch { Report.capture(activity)?.let { shot = it; includeShot = true } }
                })
            }
            if (shot != null) {
                key(shot) {
                    AsyncImage(
                        model = shot,
                        contentDescription = "Screenshot attached to the report",
                        modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp).clip(Oc.round(14.dp)).border(1.dp, c.border, Oc.round(14.dp)).background(c.surfaceHigh),
                        contentScale = ContentScale.Fit,
                    )
                }
                Row(Modifier.fillMaxWidth().clickable { includeShot = !includeShot }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Txt("Include screenshot", size = 15.sp, color = c.text)
                        Txt("Committed to the reports branch of ${Report.repo()}", size = 12.sp, color = c.textDim)
                    }
                    OcSwitch(includeShot) { includeShot = it }
                }
            } else {
                Txt("No screenshot yet.", size = 13.sp, color = c.textDim)
            }

            Row(Modifier.fillMaxWidth().clickable { includeMessages = !includeMessages }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Txt("Include last messages", size = 15.sp, color = c.text)
                    Txt("Last 8 messages of the chat in view and of 2 recent chats", size = 12.sp, color = c.textDim)
                }
                OcSwitch(includeMessages) { includeMessages = it }
            }

            Txt("Issue goes to: ${Report.repo()} (change it in Settings → Log doctor)", size = 12.sp, color = c.textDim, family = Oc.mono)

            SmallButton(if (busy) "Working…" else "Open issue on the fork", {
                if (busy) return@SmallButton
                busy = true; error = null; url = null; step = "Collecting logs…"
                scope.launch {
                    try {
                        url = Report.send(what, includeMessages, includeShot) { step = it }
                    } catch (e: Exception) {
                        error = e.message ?: "Could not open the issue"
                    } finally {
                        busy = false
                    }
                }
            }, filled = true, modifier = Modifier.fillMaxWidth())

            if (busy) Txt(step, size = 13.sp, color = c.textDim)
            error?.let { Txt(it, size = 13.sp, color = c.danger, lineHeight = 18.sp) }
            url?.let { u ->
                Box(Modifier.fillMaxWidth().clip(Oc.round(14.dp)).background(c.surfaceHigh).border(1.dp, c.border, Oc.round(14.dp)).padding(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Txt("Issue opened", size = 15.sp, color = c.text, weight = FontWeight.SemiBold)
                        Txt(u, size = 12.sp, color = c.textDim, family = Oc.mono)
                        SmallButton("Open in browser", { ctx.openLink(u) }, filled = true)
                    }
                }
            }
        }
    }
}
