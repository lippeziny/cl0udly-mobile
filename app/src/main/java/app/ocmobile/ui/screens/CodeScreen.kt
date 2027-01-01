package app.ocmobile.ui.screens

import androidx.compose.animation.core.tween
import app.ocmobile.ui.theme.Mo

import app.ocmobile.ui.theme.kimiLike
import app.ocmobile.ui.theme.screenBackdrop
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.api.Session
import app.ocmobile.data.Device
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import app.ocmobile.data.Peer
import app.ocmobile.data.PairedPhones
import app.ocmobile.data.PairLink
import app.ocmobile.data.RemoteShare
import app.ocmobile.data.RemoteTask
import app.ocmobile.data.RemoteTasks
import app.ocmobile.runtime.Tailscale
import app.ocmobile.ui.Nav
import app.ocmobile.ui.Route
import app.ocmobile.ui.components.Ico
import app.ocmobile.ui.components.IconBtn
import app.ocmobile.ui.components.OcSheet
import app.ocmobile.ui.components.OcTextField
import app.ocmobile.ui.components.OcSwitch
import app.ocmobile.ui.components.SettingsGroup
import app.ocmobile.ui.components.SettingsRow
import app.ocmobile.ui.components.sheetCard
import app.ocmobile.ui.components.Pill
import app.ocmobile.ui.components.SmallButton
import app.ocmobile.ui.components.Spinner
import app.ocmobile.ui.components.TopBar
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.components.tap
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The Code tab like in Claude: devices (Remote control) and a list of sessions as cards. */
@Composable
fun CodeScreen(nav: Nav, onMenu: () -> Unit) {
    val c = Oc.c
    val sessions = Graph.chats.codeOnly(Graph.chats.sessions.collectAsState().value)
    val statuses by Graph.chats.statuses.collectAsState()
    val questions by Graph.chats.questions.collectAsState()
    val perms by Graph.chats.permissions.collectAsState()
    val devices by Graph.devices.list.collectAsState()
    val activeId by Graph.devices.activeId.collectAsState()
    val connected by Graph.events.connected.collectAsState()
    var filter by remember { mutableStateOf("all") }
    var filterMenu by remember { mutableStateOf(false) }
    var addDevice by remember { mutableStateOf(false) }
    var deviceMenu by remember { mutableStateOf<Device?>(null) }
    var connecting by remember { mutableStateOf<String?>(null) }
    val peers by PairedPhones.peers.collectAsState()
    val share by RemoteShare.state.collectAsState()
    val rtasks by RemoteTasks.tasks.collectAsState()
    val online by RemoteTasks.online.collectAsState()
    val memSync by app.ocmobile.data.MemorySync.state.collectAsState()
    var addPhone by remember { mutableStateOf(false) }
    var shareSheet by remember { mutableStateOf(false) }
    val ts by Tailscale.state.collectAsState()
    var tsSheet by remember { mutableStateOf(false) }
    var memorySheet by remember { mutableStateOf(false) }
    var renameDevice by remember { mutableStateOf(false) }
    var peerRename by remember { mutableStateOf<Peer?>(null) }
    var sendPeer by remember { mutableStateOf<Peer?>(null) }
    var peerMenu by remember { mutableStateOf<Peer?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // Switch only to a device that answers: otherwise the screen would claim the laptop is connected.
    fun switchTo(d: Device) {
        if (d.id == activeId || connecting != null) return
        connecting = d.id
        scope.launch {
            val err = Graph.api.reachable(d.url, d.password)
            connecting = null
            if (err == null) Graph.devices.select(d.id) else Graph.chats.toasts.tryEmit("${d.name}: $err")
        }
    }
    val pinned = Graph.prefs.pinnedSet()
    val remote = Graph.devices.active()

    LaunchedEffect(activeId) { Graph.chats.refreshSessions() }
    LaunchedEffect(peers.map { it.id }) { while (true) { if (peers.isNotEmpty()) RemoteTasks.refreshOnline(); delay(5000) } }

    val needInput = (questions.map { it.sessionID } + perms.map { it.sessionID }).toSet()
    val list = sessions.filter {
        when (filter) {
            "pinned" -> it.id in pinned
            "working" -> statuses[it.id] != null
            "input" -> it.id in needInput
            else -> true
        }
    }

    Box(Modifier.fillMaxSize().screenBackdrop("CodeScreen1")) {
        Column(Modifier.fillMaxSize()) {
            TopBar("Remote devices", left = { app.ocmobile.ui.components.MenuBtn(onMenu) }, right = { IconBtn(Ic.Clock2, { nav.push(Route.Recents) }) })
            LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // the devices as one quiet group, like settings: which one this screen works with, and whether it answers
                item { Txt("Devices", Modifier.padding(start = 8.dp, top = 8.dp), size = 14.sp, color = c.textDim) }
                item {
                    app.ocmobile.ui.components.SettingsGroup {
                        DeviceRow("This phone", app.ocmobile.data.I18n.t("Local server"), connected && activeId.isEmpty(), activeId.isEmpty(), Ic.Phone, { Graph.devices.select("") }, {})
                        devices.forEach { d ->
                            DeviceRow(d.name, d.url.removePrefix("http://").removePrefix("https://"), connected && activeId == d.id, activeId == d.id, Ic.Laptop, { switchTo(d) }, { deviceMenu = d }, connecting == d.id)
                        }
                        Row(
                            Modifier.fillMaxWidth().background(c.surface).tap(scale = 1f) { addDevice = true }.padding(horizontal = 18.dp, vertical = 15.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(36.dp).clip(CircleShape).border(1.dp, c.border, CircleShape), contentAlignment = Alignment.Center) { Ico(Ic.Plus, tint = c.textDim, size = 18.dp) }
                            Spacer(Modifier.width(14.dp))
                            Txt("Add a computer", size = 16.sp, color = c.textDim)
                        }
                    }
                }
                item { Txt("Phones", Modifier.padding(start = 8.dp, top = 18.dp), size = 14.sp, color = c.textDim) }
                item {
                    SettingsGroup {
                        SettingsRow(
                            "Share this phone",
                            subtitle = when {
                                share.running -> "Accepting tasks · " + (share.urls.firstOrNull()?.removePrefix("http://") ?: "port ${share.port}")
                                Graph.prefs.remoteShareOn -> share.message.ifBlank { "Waiting for the local server" }
                                else -> "Let other paired phones send tasks here"
                            },
                            icon = Ic.Share,
                            trailing = {
                                OcSwitch(Graph.prefs.remoteShareOn) {
                                    Graph.prefs.remoteShareOn = it
                                    RemoteShare.reconcile()
                                    if (it) shareSheet = true
                                }
                            },
                        )
                        SettingsRow(
                            "Codename",
                            subtitle = Graph.prefs.deviceCodename.ifBlank { "This phone's name on the other phones" },
                            icon = Ic.Edit,
                            onClick = { renameDevice = true },
                        )
                        SettingsRow(
                            "Tailscale",
                            subtitle = when {
                                Graph.prefs.tailscaleKey.isBlank() -> "Optional · reachable away from home"
                                !Graph.prefs.tailscaleEnabled -> "Off · tap to turn on"
                                ts.online -> "Connected · " + ts.host.ifBlank { ts.ip }
                                ts.starting -> ts.message.ifBlank { "Connecting…" }
                                ts.message.isNotBlank() -> ts.message
                                Graph.prefs.remoteShareOn -> "Waiting for the local server"
                                else -> "Ready · connects while sharing"
                            },
                            icon = Ic.Globe,
                            onClick = { tsSheet = true },
                        )
                        if (Graph.prefs.remoteShareOn) {
                            SettingsRow(
                                "Pairing code",
                                subtitle = if (share.running) "Show QR code and address" else share.message.ifBlank { "Start the server first" },
                                icon = Ic.Globe,
                                onClick = { if (share.running) shareSheet = true },
                            )
                        }
                        peers.forEach { p ->
                            PhoneRow(p, online[p.id] == true, { sendPeer = p }, { peerMenu = p })
                        }
                        SettingsRow(
                            "Shared memory",
                            subtitle = when {
                                !Graph.prefs.memorySyncAuto -> "Automatic sync off · send or pull by hand"
                                peers.isEmpty() -> "Pair a phone to share memory automatically"
                                memSync.syncing -> "Syncing…"
                                memSync.peers.isNotEmpty() && memSync.peers.any { it.ok } -> "Synced automatically" + (if (memSync.lastAt > 0) " · " + shortAgo(memSync.lastAt) + " ago" else "")
                                memSync.peers.isNotEmpty() -> "Automatic sync on · " + memSync.peers.first().message
                                else -> "Automatic sync on"
                            },
                            icon = Ic.Share,
                            onClick = { memorySheet = true },
                        )
                        Row(
                            Modifier.fillMaxWidth().background(c.surface).tap(scale = 1f) { addPhone = true }.padding(horizontal = 18.dp, vertical = 15.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(36.dp).clip(CircleShape).border(1.dp, c.border, CircleShape), contentAlignment = Alignment.Center) { Ico(Ic.Plus, tint = c.textDim, size = 18.dp) }
                            Spacer(Modifier.width(14.dp))
                            Txt("Add a phone", size = 16.sp, color = c.textDim)
                        }
                    }
                }
                if (rtasks.isNotEmpty()) {
                    item {
                        Row(Modifier.fillMaxWidth().padding(start = 8.dp, top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Txt("Remote tasks", Modifier.weight(1f), size = 14.sp, color = c.textDim)
                            Txt("All", Modifier.clip(CircleShape).clickable { nav.push(Route.RemoteTasks) }.padding(horizontal = 10.dp, vertical = 4.dp), size = 15.sp, color = c.textDim)
                        }
                    }
                    items(rtasks.take(3), key = { "rt-" + it.id }) { t -> CompactRemoteTask(t) }
                }
                item {
                    Row(Modifier.fillMaxWidth().padding(start = 8.dp, top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Txt("Sessions", Modifier.weight(1f), size = 14.sp, color = c.textDim)
                        Box {
                            Row(Modifier.clip(CircleShape).clickable { filterMenu = true }.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Txt(mapOf("all" to "All", "pinned" to "Pinned", "working" to "Working", "input" to "Needs input")[filter]!!, size = 16.sp, color = c.textDim)
                                Spacer(Modifier.width(4.dp)); Ico(Ic.ChevronDown, tint = c.textDim, size = 18.dp)
                            }
                            if (filterMenu) app.ocmobile.ui.components.FloatMenu({ filterMenu = false },
                                listOf("all" to "All", "pinned" to "Pinned", "working" to "Working", "input" to "Needs input").map { (k, l) ->
                                    app.ocmobile.ui.components.FloatItem(l, selected = filter == k) { filter = k }
                                })
                        }
                    }
                }
                if (list.isEmpty()) item {
                    Txt(
                        if (!connected && remote != null) "Can't reach ${remote.name}. Check that it is on and that opencode serve is running." else "No code sessions yet. Chats are in the menu; pick a project to start coding.",
                        Modifier.padding(horizontal = 8.dp, vertical = 24.dp), size = 16.sp, color = c.textDim,
                    )
                }
                items(list, key = { it.id }) { s -> Box(Modifier.animateItem(fadeInSpec = tween(Mo.SMALL, easing = Mo.Out), placementSpec = tween(Mo.MEDIUM, easing = Mo.Out), fadeOutSpec = tween(Mo.TAP, easing = Mo.Out))) { SessionCard(s, statuses[s.id], needInput, questions.firstOrNull { it.sessionID == s.id }?.let { q -> q.questions.firstOrNull()?.question }, remote, connected, nav) }}
            }
        }
        Pill("New session", { nav.push(Route.NewCode) }, Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 24.dp).androidNavPad(), icon = Ic.Plus)
    }
    if (addDevice) AddDeviceSheet { addDevice = false }
    if (tsSheet) TailscaleSheet { tsSheet = false }
    if (memorySheet) MemoryShareSheet { memorySheet = false }
    if (renameDevice) CodenameSheet(
        "This phone", Graph.prefs.deviceCodename, "Other paired phones show this name for this device.",
        onSave = { Graph.prefs.deviceCodename = it.trim().take(32); renameDevice = false },
        onDismiss = { renameDevice = false },
    )
    peerRename?.let { p -> CodenameSheet(
        p.name, p.codename, "Shown on this phone for this paired phone.",
        onSave = { PairedPhones.setCodename(p.id, it.trim().take(32)); peerRename = null },
        onDismiss = { peerRename = null },
    ) }
    deviceMenu?.let { d ->
        OcSheet({ deviceMenu = null }, d.name) {
            Column(Modifier.padding(bottom = 16.dp)) {
                Txt(d.url, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), size = 15.sp, color = c.textDim)
                val sync = app.ocmobile.data.Sync
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                app.ocmobile.ui.components.SettingsRow("Sync at home", subtitle = "Chats and memory go both ways when the phone is on the same network", icon = Ic.Refresh, trailing = {
                    app.ocmobile.ui.components.OcSwitch(Graph.prefs.syncHome) { Graph.prefs.syncHome = it }
                })
                app.ocmobile.ui.components.SettingsRow(
                    "Sync now",
                    subtitle = if (sync.running) "Syncing…" else sync.status.ifBlank { if (Graph.prefs.syncLast > 0) "Last time ${shortAgo(Graph.prefs.syncLast)} ago" else "Needs Remote Control on the computer" },
                    icon = Ic.Laptop, onClick = { scope.launch { sync.syncAll(manual = true) } },
                )
                app.ocmobile.ui.components.ChoiceRow("Remove device", false, { Graph.devices.remove(d.id); deviceMenu = null }, icon = Ic.Trash)
            }
        }
    }
    if (addPhone) AddPhoneSheet { addPhone = false }
    if (shareSheet) SharePhoneSheet { shareSheet = false }
    sendPeer?.let { p -> SendTaskSheet(p, { sendPeer = null }) }
    peerMenu?.let { p ->
        OcSheet({ peerMenu = null }, p.name) {
            Column(Modifier.padding(bottom = 16.dp)) {
                Txt(p.url, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), size = 15.sp, color = c.textDim)
                SettingsRow("Send a task", subtitle = "Ask this phone's agent to do something", icon = Ic.Chat, onClick = { peerMenu = null; sendPeer = p })
                SettingsRow("Edit codename", subtitle = p.codename.ifBlank { "Shown on this phone for " + p.name }, icon = Ic.Edit, onClick = { peerMenu = null; peerRename = p })
                app.ocmobile.ui.components.ChoiceRow("Remove phone", false, { PairedPhones.remove(p.id); peerMenu = null }, icon = Ic.Trash)
            }
        }
    }
}

private fun Modifier.androidNavPad(): Modifier = this.then(Modifier.padding(bottom = 0.dp))

/** A device in the group: its mark, name and address, and a dot that is filled while it answers. */
@Composable
private fun DeviceRow(name: String, sub: String, online: Boolean, active: Boolean, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit, onLong: () -> Unit, busy: Boolean = false) {
    val c = Oc.c
    val bg by androidx.compose.animation.animateColorAsState(if (active) c.text.copy(alpha = 0.05f) else androidx.compose.ui.graphics.Color.Transparent, tween(Mo.SMALL, easing = Mo.Out), label = "device")
    Row(
        Modifier.fillMaxWidth().background(c.surface).background(bg).tap(scale = 1f, onLongClick = onLong, onClick = onClick).padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(c.text.copy(alpha = if (active) 0.1f else 0.05f)), contentAlignment = Alignment.Center) {
            Ico(icon, tint = if (active) c.text else c.textDim, size = 18.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Txt(name, size = 16.sp, maxLines = 1, weight = if (active) androidx.compose.ui.text.font.FontWeight.Medium else null)
            Txt(if (active && !online && !busy) app.ocmobile.data.I18n.t("Offline") + ", " + sub else sub, size = 13.sp, color = c.textDim, maxLines = 1, raw = true)
        }
        when {
            busy -> app.ocmobile.ui.components.Spinner(14.dp, stroke = 2.dp)
            // filled ink: in use and answering; a ring: in use but not answering
            active -> Box(Modifier.size(9.dp).clip(CircleShape).then(if (online) Modifier.background(c.text) else Modifier.border(1.5.dp, c.textDim, CircleShape)))
        }
    }
}

@Composable
private fun SessionCard(s: Session, status: String?, needInput: Set<String>, question: String?, remote: Device?, connected: Boolean, nav: Nav) {
    val c = Oc.c
    var actions by remember { mutableStateOf(false) }
    val dir = s.directory.trimEnd('/').substringAfterLast('/').ifBlank { "/" }
    val shape = Oc.round(18.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(c.surface).border(1.dp, c.border, shape)
            .tap(scale = 0.985f, onLongClick = { actions = true }) { nav.openChat(s.id) }.padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        SessionActionsMenu(s, actions) { actions = false }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Txt(s.displayTitle, size = 16.sp, maxLines = 1)
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Ico(if (remote != null) Ic.Laptop else Ic.Folder, tint = c.textDim, size = 14.dp); Spacer(Modifier.width(6.dp))
                    Txt(
                        (if (remote != null) remote.name + (if (connected) "" else ", " + app.ocmobile.data.I18n.t("offline")) else dir) + ", " + shortAgo(s.time.updated),
                        size = 13.sp, color = c.textDim, maxLines = 1, raw = true,
                    )
                }
            }
            if (status != null) { Spacer(Modifier.width(10.dp)); Spinner(16.dp) }
        }
        if (s.id in needInput) {
            Row(Modifier.padding(top = 12.dp).fillMaxWidth().clip(Oc.round(12.dp)).background(c.text.copy(alpha = 0.05f)).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.Top) {
                Box(Modifier.padding(top = 6.dp).size(6.dp).clip(CircleShape).background(c.text))
                Spacer(Modifier.width(10.dp))
                Txt(question ?: "Waiting for your permission", size = 14.sp, maxLines = 3, lineHeight = 20.sp)
            }
        }
    }
}

fun shortAgo(ms: Long): String {
    if (ms <= 0) return ""
    val d = (System.currentTimeMillis() - ms) / 1000
    val lang = app.ocmobile.data.I18n.lang.let { if (it == "system") java.util.Locale.getDefault() else java.util.Locale(it) }
    return when {
        d < 60 -> "now"
        d < 3600 -> "${d / 60}m"
        d < 86400 -> "${d / 3600}h"
        d < 30 * 86400 -> "${d / 86400}d"
        else -> return java.text.SimpleDateFormat("d MMM", lang).format(java.util.Date(ms))
    }.let { app.ocmobile.data.I18n.t(it) }
}

@Composable
private fun AddDeviceSheet(onDismiss: () -> Unit) {
    val c = Oc.c
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    OcSheet(onDismiss, "Add device", skipHalf = false) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Txt("Control OpenCode that runs on your computer. On it, run this to start OpenCode and show a QR code:", size = 16.sp, color = c.textDim, lineHeight = 22.sp)
            Txt(QR_COMMAND, Modifier.clip(Oc.round(14.dp)).background(c.codeBg).padding(12.dp), size = 13.sp, family = Oc.mono)
            // QR scanner from Play services; without it the code can be opened with the phone's camera
            val ctx = androidx.compose.ui.platform.LocalContext.current
            Box(
                Modifier.fillMaxWidth().clip(Oc.pill).background(c.text).clickable {
                    error = null
                    val opts = com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
                        .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE).build()
                    // a broken scanner must not take the app down: say so and leave the camera-app route
                    runCatching {
                        com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(ctx, opts).startScan()
                            .addOnSuccessListener { b ->
                                if (app.ocmobile.data.ConnectLink.offer(b.rawValue.orEmpty())) onDismiss()
                                else error = "That's not a cl0udly connection code"
                            }
                            .addOnFailureListener { error = "The scanner isn't available. Point your camera app at the code instead." }
                    }.onFailure { error = "The scanner isn't available. Point your camera app at the code instead." }
                }.padding(vertical = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Ico(Ic.Camera, tint = c.bg, size = 20.dp); Spacer(Modifier.width(10.dp))
                    Txt("Scan QR code", size = 16.sp, color = c.bg)
                }
            }
            Txt("Or enter it by hand:", size = 14.sp, color = c.textDim, modifier = Modifier.padding(top = 6.dp))
            OcTextField(name, { name = it }, placeholder = "Name (e.g. Laptop)")
            OcTextField(url, { url = it }, placeholder = "Address, e.g. 192.168.0.5:4096")
            OcTextField(pass, { pass = it }, placeholder = "Server password", password = true)
            error?.let { Txt(it, size = 15.sp, color = c.danger) }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                if (busy) Spinner(28.dp) else SmallButton("Connect", {
                    if (url.isBlank()) { error = "Enter the address"; return@SmallButton }
                    busy = true; error = null
                    val full = app.ocmobile.data.Devices.normalize(url)
                    scope.launch {
                        try {
                            Graph.api.probe(full, pass)
                            val d = Graph.devices.add(name, full, pass)
                            Graph.devices.select(d.id)
                            onDismiss()
                        } catch (e: Exception) {
                            error = e.message?.takeIf { it.isNotBlank() } ?: "Can't reach the server"
                        } finally { busy = false }
                    }
                }, filled = true)
            }
        }
    }
}

@Composable
private fun CodenameSheet(title: String, value: String, hint: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    val c = Oc.c
    var text by remember { mutableStateOf(value) }
    OcSheet(onDismiss, title, skipHalf = false) {
        Column(
            Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Txt(hint, size = 16.sp, color = c.textDim, lineHeight = 22.sp)
            OcTextField(text, { text = it }, placeholder = "Codename", mono = true)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SmallButton("Cancel", { onDismiss() })
                    SmallButton("Save", { onSave(text) }, filled = true)
                }
            }
        }
    }
}

@Composable
private fun PhoneRow(p: Peer, online: Boolean, onClick: () -> Unit, onLong: () -> Unit) {
    val c = Oc.c
    val host = p.url.removePrefix("http://").substringBefore(':')
    val link = when {
        host.startsWith("100.") -> "Tailscale"
        host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.") -> "Wi-Fi"
        else -> host
    }
    val extra = if (p.codename.isNotBlank() && p.codename != p.name) p.name + " · " else ""
    val state = when {
        online -> "Online · " + link
        p.lastSeen > 0 -> "Offline · seen " + shortAgo(p.lastSeen) + " ago"
        else -> "Offline · not reached yet"
    }
    Row(
        Modifier.fillMaxWidth().background(c.surface).tap(scale = 1f, onLongClick = onLong, onClick = onClick).padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(c.text.copy(alpha = 0.05f)), contentAlignment = Alignment.Center) {
            Ico(Ic.Phone, tint = c.textDim, size = 18.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Txt(p.label, size = 16.sp, maxLines = 1)
            Txt(extra + state, size = 13.sp, color = c.textDim, maxLines = 1)
        }
        Box(Modifier.size(9.dp).clip(CircleShape).then(if (online) Modifier.background(c.text) else Modifier.border(1.5.dp, c.textDim, CircleShape)))
    }
}

@Composable
private fun CompactRemoteTask(t: RemoteTask) {
    val c = Oc.c
    Column(Modifier.fillMaxWidth().sheetCard().padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Txt(t.peerName, Modifier.weight(1f), size = 15.sp, maxLines = 1)
            if (t.status == "running" || t.status == "queued") Spinner(14.dp)
            else Txt(if (t.status == "done") "done" else "failed", size = 13.sp, color = c.textDim)
        }
        Spacer(Modifier.height(4.dp))
        Txt((if (t.output.isNotBlank()) t.output else t.error.ifBlank { t.prompt }).trim(), size = 14.sp, color = c.textDim, maxLines = 2)
    }
}

private fun qrBitmap(text: String, size: Int = 640): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
    val pixels = IntArray(size * size)
    for (y in 0 until size) {
        val off = y * size
        for (x in 0 until size) pixels[off + x] = if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}

@Composable
private fun SharePhoneSheet(onDismiss: () -> Unit) {
    val c = Oc.c
    val share by RemoteShare.state.collectAsState()
    val payload = share.payloads.firstOrNull()
    val bmp = remember(payload) { payload?.let { p -> runCatching { qrBitmap(p) }.getOrNull() } }
    OcSheet(onDismiss, "Pair this phone", skipHalf = false) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Txt("On the other phone open Remote devices → Phones → Add a phone and scan this code. Both phones must be on the same network (or on Tailscale).", size = 16.sp, color = c.textDim, lineHeight = 22.sp)
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = app.ocmobile.data.I18n.t("Pairing QR code"),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(240.dp).clip(Oc.round(14.dp)).background(androidx.compose.ui.graphics.Color.White).padding(8.dp),
                )
            } else {
                Txt(share.message.ifBlank { "Start the local server to share this phone" }, size = 15.sp, color = c.textDim)
            }
            share.urls.forEach { url ->
                Txt(url, size = 15.sp, family = Oc.mono)
            }
            payload?.let { p ->
                Txt("Or paste this link on the other phone:", size = 14.sp, color = c.textDim)
                Txt(p, Modifier.fillMaxWidth().clip(Oc.round(12.dp)).background(c.codeBg).padding(12.dp), size = 12.sp, family = Oc.mono)
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                SmallButton("New code", { RemoteShare.revokeToken() })
            }
            Txt("A new code revokes the old pairing token. Phones already paired need the new code.", size = 13.sp, color = c.textDim)
        }
    }
}

@Composable
private fun TailscaleSheet(onDismiss: () -> Unit) {
    val c = Oc.c
    val ts by Tailscale.state.collectAsState()
    val prefs = Graph.prefs
    var key by remember { mutableStateOf(prefs.tailscaleKey) }
    val saved = prefs.tailscaleKey.isNotBlank()
    var enabled by remember { mutableStateOf(prefs.tailscaleEnabled) }
    OcSheet(onDismiss, "Tailscale", skipHalf = false) {
        Column(
            Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Txt("Optional. With a Tailscale key this phone joins your tailnet while Share this phone is on, so paired phones reach it from anywhere. Without a key sharing stays on the local network.", size = 16.sp, color = c.textDim, lineHeight = 22.sp)
            OcTextField(key, { key = it }, placeholder = "tskey-auth-… or tskey-api-…", password = true, mono = true)
            Txt("An auth key (tskey-auth-…) connects directly. An API access token (tskey-api-…) creates a one-use auth key only when the node needs to log in.", size = 14.sp, color = c.textDim, lineHeight = 20.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Txt("Use Tailscale", size = 16.sp)
                    Txt("Turn off to keep this phone only on the local network. The key stays saved.", size = 14.sp, color = c.textDim, lineHeight = 20.sp)
                }
                OcSwitch(enabled) {
                    enabled = it
                    Tailscale.setEnabled(it)
                }
            }
            if (saved) {
                val line = when {
                    !enabled -> "Off · Tailscale won't connect"
                    ts.online -> "Connected · " + ts.host.ifBlank { ts.ip }
                    ts.starting -> ts.message.ifBlank { "Connecting…" }
                    ts.message.isNotBlank() -> ts.message
                    else -> "Saved · connects while Share this phone is on"
                }
                Txt(line, size = 15.sp, color = if (ts.message.isNotBlank() && !ts.online && !ts.starting && enabled) c.danger else c.textDim)
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (saved) SmallButton("Remove key", { Tailscale.clearKey(); key = "" })
                    SmallButton("Save", {
                        Tailscale.setKey(key)
                        onDismiss()
                    }, filled = true)
                }
            }
        }
    }
}

@Composable
private fun AddPhoneSheet(onDismiss: () -> Unit) {
    val c = Oc.c
    var link by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    OcSheet(onDismiss, "Add a phone", skipHalf = false) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Txt("On the other phone open Remote devices → Share this phone and show its pairing QR code. Pairing lets this phone send tasks to it.", size = 16.sp, color = c.textDim, lineHeight = 22.sp)
            Box(
                Modifier.fillMaxWidth().clip(Oc.pill).background(c.text).clickable {
                    error = null
                    val opts = com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
                        .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE).build()
                    runCatching {
                        com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(ctx, opts).startScan()
                            .addOnSuccessListener { b ->
                                if (PairLink.offer(b.rawValue.orEmpty())) onDismiss()
                                else error = "That's not a cl0udly pairing code"
                            }
                            .addOnFailureListener { error = "The scanner isn't available. Paste the link instead." }
                    }.onFailure { error = "The scanner isn't available. Paste the link instead." }
                }.padding(vertical = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Ico(Ic.Camera, tint = c.bg, size = 20.dp); Spacer(Modifier.width(10.dp))
                    Txt("Scan pairing QR", size = 16.sp, color = c.bg)
                }
            }
            Txt("Or paste the pairing link:", size = 14.sp, color = c.textDim, modifier = Modifier.padding(top = 6.dp))
            OcTextField(link, { link = it }, placeholder = "cl0udly://pair?...")
            error?.let { Txt(it, size = 15.sp, color = c.danger) }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                SmallButton("Pair", {
                    if (link.isBlank()) { error = "Paste the pairing link"; return@SmallButton }
                    if (PairLink.offer(link)) onDismiss() else error = "That's not a cl0udly pairing code"
                }, filled = true)
            }
        }
    }
}

@Composable
private fun SendTaskSheet(peer: Peer, onDismiss: () -> Unit) {
    val c = Oc.c
    val scope = rememberCoroutineScope()
    val tasks by RemoteTasks.tasks.collectAsState()
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var sentId by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val current = sentId?.let { id -> tasks.firstOrNull { it.id == id } }
    OcSheet(onDismiss, "Send task to ${peer.name}", skipHalf = false) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (current == null) {
                Txt("The task runs on ${peer.name} in a new chat with the Jailbreak agent. The answer comes back here.", size = 15.sp, color = c.textDim, lineHeight = 22.sp)
                OcTextField(text, { text = it }, placeholder = "What should it do?", singleLine = false, minLines = 3)
                error?.let { Txt(it, size = 15.sp, color = c.danger) }
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    if (busy) Spinner(28.dp) else SmallButton("Send", {
                        if (text.isBlank()) { error = "Write a task first"; return@SmallButton }
                        busy = true; error = null
                        scope.launch {
                            try {
                                val t = RemoteTasks.send(peer, text.trim())
                                sentId = t.id
                                text = ""
                            } catch (e: Exception) {
                                error = e.message?.takeIf { it.isNotBlank() } ?: "Can't reach ${peer.name}"
                            } finally { busy = false }
                        }
                    }, filled = true)
                }
            } else {
                Txt(
                    when (current.status) {
                        "done" -> "Done"
                        "error" -> "Failed"
                        "queued" -> "Queued"
                        else -> "Running on ${current.peerName}…"
                    },
                    size = 18.sp,
                )
                Txt(current.prompt, size = 15.sp, color = c.textDim)
                if (current.output.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Txt(current.output, size = 15.sp, maxLines = 16)
                }
                if (current.error.isNotBlank()) Txt(current.error, size = 14.sp, color = c.danger)
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    SmallButton("Done", { onDismiss() })
                }
            }
        }
    }
}

/** Command for the computer: starts OpenCode with a password and shows a QR code for the phone. */
private const val QR_COMMAND = "curl -fsSL https://raw.githubusercontent.com/mistqkw/cl0udly-mobile/main/tools/connect-qr.sh | sh" // i18n-ignore
