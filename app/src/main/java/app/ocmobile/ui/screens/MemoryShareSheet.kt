package app.ocmobile.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.data.MemorySync
import app.ocmobile.data.PairedPhones
import app.ocmobile.data.RemoteChats
import app.ocmobile.ui.components.OcSheet
import app.ocmobile.ui.components.OcSwitch
import app.ocmobile.ui.components.SmallButton
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.theme.Oc
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MemoryShareSheet(onDismiss: () -> Unit) {
    val c = Oc.c
    val scope = rememberCoroutineScope()
    val peers by PairedPhones.peers.collectAsState()
    val sync by MemorySync.state.collectAsState()
    val auto = if (Graph.isPrefsReady()) Graph.prefs.memorySyncAuto else false
    var busy by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var fail by remember { mutableStateOf(false) }
    val clock = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    OcSheet(onDismiss, "Share memory", skipHalf = false) {
        Column(
            Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Txt(
                "Memory files (/root/memory) stay in sync with your paired phones by themselves: new notes go both ways and edits to the same file are merged.",
                size = 15.sp, color = c.textDim, lineHeight = 21.sp,
            )

            // automatic sync: switch + live status
            Column(
                Modifier.fillMaxWidth().clip(Oc.round(18.dp)).background(c.surfaceHigh).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Txt("Sync automatically", size = 17.sp, color = c.text, weight = FontWeight.Medium)
                        Txt(
                            if (peers.isEmpty()) "Pair a phone to start syncing." else "Every 45 seconds, and when memory changes.",
                            size = 14.sp, color = c.textDim, lineHeight = 19.sp,
                        )
                    }
                    OcSwitch(auto) { MemorySync.toggleAuto(it) }
                }

                val status: Pair<String, Boolean> = when {
                    !auto -> "Automatic sync is off" to false
                    peers.isEmpty() -> "No paired phones yet" to false
                    sync.syncing -> "Syncing…" to false
                    sync.peers.isNotEmpty() -> {
                        val failed = sync.peers.filter { !it.ok }
                        val done = sync.peers.filter { it.ok }
                        when {
                            done.isEmpty() && failed.isNotEmpty() -> "${failed.first().name}: ${failed.first().message}" to true
                            done.isNotEmpty() -> {
                                val when_ = clock.format(Date(done.maxOf { it.at }))
                                val text = "Synced with " + done.joinToString(", ") { it.name } + " · " + when_
                                if (failed.isEmpty()) text to false
                                else text + " · " + failed.first().name + " not reachable" to false
                            }
                            sync.lastAt > 0L -> "Last synced with " + sync.peers.joinToString(", ") { it.name } + " · " + clock.format(Date(sync.lastAt)) to false
                            else -> "Waiting for the first sync…" to false
                        }
                    }
                    sync.lastAt > 0L -> "Last synced · " + clock.format(Date(sync.lastAt)) to false
                    else -> if (auto) "Waiting for the first sync…" to false else "Automatic sync is off" to false
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Txt(status.first, size = 14.sp, color = if (status.second) c.danger else c.textDim, modifier = Modifier.weight(1f), lineHeight = 19.sp)
                    SmallButton("Sync now", { MemorySync.kick() }, filled = auto && !sync.syncing)
                }
                sync.peers.forEach { p ->
                    val line = (if (p.ok) "✓ " else "✗ ") + p.name + " · " + clock.format(Date(p.at)) + " · " + p.message
                    Txt(line, size = 13.sp, color = if (p.ok) c.textDim else c.danger, lineHeight = 18.sp)
                }
            }

            // manual controls stay available as the advanced path
            Txt("Manual transfer", size = 15.sp, color = c.text, weight = FontWeight.Medium)
            Txt(
                "Send or pull all memory files by hand. Files with the same name are overwritten on the other phone.",
                size = 14.sp, color = c.textDim, lineHeight = 20.sp,
            )
            if (peers.isEmpty()) {
                Txt("No paired phones yet. Pair one in Remote devices → Add a phone.", size = 15.sp, color = c.textDim)
            }
            peers.forEach { peer ->
                Column(
                    Modifier.fillMaxWidth().clip(Oc.round(18.dp)).background(c.surfaceHigh).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Txt(peer.label, size = 17.sp, color = c.text, weight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SmallButton("Send memory", {
                            if (busy.isNotBlank()) return@SmallButton
                            busy = peer.id + "s"; fail = false; result = ""
                            scope.launch {
                                runCatching { RemoteChats.sendMemory(peer) }
                                    .onSuccess { result = "Sent $it files to ${peer.label}"; fail = false }
                                    .onFailure { result = it.message ?: it.toString(); fail = true }
                                busy = ""
                            }
                        })
                        SmallButton("Pull from ${peer.label}", {
                            if (busy.isNotBlank()) return@SmallButton
                            busy = peer.id + "p"; fail = false; result = ""
                            scope.launch {
                                runCatching { RemoteChats.pullMemory(peer) }
                                    .onSuccess { result = "Pulled $it files from ${peer.label}"; fail = false }
                                    .onFailure { result = it.message ?: it.toString(); fail = true }
                                busy = ""
                            }
                        })
                    }
                }
            }
            if (busy.isNotBlank()) {
                Txt(if (busy.endsWith("s")) "Sending..." else "Pulling...", size = 14.sp, color = c.textDim)
            }
            if (result.isNotBlank()) {
                Txt(result, size = 15.sp, color = if (fail) c.danger else c.textDim)
            }
        }
    }
}
