package app.ocmobile.ui.screens

import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.data.RemoteTask
import app.ocmobile.data.RemoteTasks
import app.ocmobile.ui.Nav
import app.ocmobile.ui.components.EmptyState
import app.ocmobile.ui.components.IconBtn
import app.ocmobile.ui.components.Spinner
import app.ocmobile.ui.components.TopBar
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.components.sheetCard
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Mo
import app.ocmobile.ui.theme.Oc
import app.ocmobile.ui.theme.screenBackdrop

/** History of tasks sent to paired phones, with live status and the answer each one gave. */
@Composable
fun RemoteTasksScreen(nav: Nav) {
    val c = Oc.c
    val tasks by RemoteTasks.tasks.collectAsState()
    Box(Modifier.fillMaxSize().screenBackdrop("RemoteTasksScreen1")) {
        Column(Modifier.fillMaxSize()) {
            TopBar(
                "Remote tasks",
                left = { IconBtn(Ic.Back, { nav.pop() }) },
                right = { IconBtn(Ic.Refresh, { tasks.forEach { if (it.status == "running") { /* poll already runs; UI refreshes from StateFlow */ } } }) },
            )
            if (tasks.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    EmptyState(Ic.Phone, "No remote tasks yet", "Pair a phone in Remote devices → Phones, then send it a task.")
                }
            } else LazyColumn(contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 120.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(tasks, key = { it.id }) { t ->
                    Box(Modifier.animateItem(fadeInSpec = tween(Mo.SMALL, easing = Mo.Out), placementSpec = tween(Mo.MEDIUM, easing = Mo.Out), fadeOutSpec = tween(Mo.TAP, easing = Mo.Out))) {
                        RemoteTaskCard(t)
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteTaskCard(t: RemoteTask) {
    val c = Oc.c
    Column(Modifier.fillMaxWidth().sheetCard().padding(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Txt(t.peerName, size = 18.sp, maxLines = 1)
                Spacer(Modifier.height(3.dp))
                Txt(
                    when (t.status) {
                        "done" -> "done"
                        "error" -> "failed"
                        "queued" -> "queued"
                        else -> "running"
                    } + " · " + shortAgo(t.updatedAt),
                    size = 13.sp, color = c.textDim, raw = true,
                )
            }
            if (t.status == "running" || t.status == "queued") Spinner(16.dp)
        }
        Spacer(Modifier.height(10.dp))
        Txt(t.prompt, size = 15.sp, color = c.textDim, maxLines = 4)
        if (t.output.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Txt(t.output, size = 15.sp, maxLines = 12)
        }
        if (t.error.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Txt(t.error, size = 14.sp, color = c.danger, maxLines = 6)
        }
    }
}
