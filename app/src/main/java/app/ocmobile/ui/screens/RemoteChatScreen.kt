package app.ocmobile.ui.screens

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.data.Attachment
import app.ocmobile.data.Attachments
import app.ocmobile.data.CHAT_DIR
import app.ocmobile.data.PairedPhones
import app.ocmobile.data.RemoteChats
import app.ocmobile.data.RemoteMessage
import app.ocmobile.data.RemoteMeta
import app.ocmobile.data.RemotePart
import app.ocmobile.data.RemoteSession
import app.ocmobile.ui.Nav
import app.ocmobile.ui.NavMemory
import app.ocmobile.ui.Route
import app.ocmobile.ui.components.Ico
import app.ocmobile.ui.components.IconBtn
import app.ocmobile.ui.components.OcDialog
import app.ocmobile.ui.components.OcSheet
import app.ocmobile.ui.components.OcTextField
import app.ocmobile.ui.components.OutFiles
import app.ocmobile.ui.components.SmallButton
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.components.tap
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Tabs above the drawer chat list: this phone plus each paired phone, when there is one. */
@Composable
fun RemoteTabRow(tab: String, modifier: Modifier = Modifier, onTab: (String) -> Unit) {
    val peers by PairedPhones.peers.collectAsState()
    if (peers.isEmpty()) return
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TabChip("This phone", tab.isEmpty()) { onTab("") }
        peers.forEach { p -> TabChip(p.label, tab == p.id) { onTab(p.id) } }
    }
}

@Composable
private fun TabChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val c = Oc.c
    Box(
        Modifier.clip(Oc.pill).background(if (selected) c.text else c.surfaceHigh)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Txt(text, size = 14.sp, color = if (selected) c.bg else c.text, maxLines = 1)
    }
}

/** One chat that lives on a paired phone, shown in the drawer under that phone's tab. */
@Composable
fun RemoteSessionRow(s: RemoteSession, reachable: Boolean?, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = Oc.c
    var menu by remember { mutableStateOf(false) }
    val pinned = s.peerId + "|" + s.id in Graph.prefs.remotePinnedSet()
    val hint = buildString {
        append(s.peerCodename)
        if (s.busy) append(" · working")
        if (reachable == false) append(" · offline")
    }
    if (menu) RemoteRowSheet(s, { menu = false })
    Row(
        modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(12.dp))
            .tap(scale = 1f, onLongClick = { menu = true }) { onClick() }.padding(horizontal = 12.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Ico(Ic.Phone, tint = c.textDim, size = 20.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Txt(s.title.ifBlank { "Untitled" }, size = 16.sp, maxLines = 1)
            Txt(hint, size = 12.sp, color = if (reachable == false) c.danger else c.textDim, maxLines = 1)
        }
        if (pinned) Ico(Ic.Pin, tint = c.textDim, size = 15.dp)
    }
}

private fun toast(ctx: android.content.Context, msg: String) {
    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
}

@Composable
private fun ActionRow(icon: ImageVector, label: String, tint: Color = Oc.c.text, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().tap(scale = 0.98f, onClick = onClick).padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Ico(icon, tint = tint, size = 22.dp)
        Spacer(Modifier.width(18.dp))
        Txt(label, size = 18.sp, color = tint)
    }
}

/** Long-press actions for a chat that lives on a paired phone. */
@Composable
private fun RemoteRowSheet(s: RemoteSession, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pinKey = s.peerId + "|" + s.id
    var pinned by remember { mutableStateOf(pinKey in Graph.prefs.remotePinnedSet()) }
    var rename by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val dir = s.directory.ifBlank { CHAT_DIR }

    if (rename) {
        var t by remember { mutableStateOf(s.title) }
        val done = { rename = false; onDismiss() }
        OcDialog("Rename chat", done, "Save", {
            scope.launch {
                runCatching { RemoteChats.rename(s.peerId, s.id, dir, t.trim()) }
                    .onSuccess { RemoteChats.refresh() }
                    .onFailure { toast(ctx, it.message ?: "Couldn't rename") }
                done()
            }
        }) { OcTextField(t, { t = it }) }
    }
    if (confirmDelete) {
        val done = { confirmDelete = false; onDismiss() }
        OcDialog("Delete this chat?", done, "Delete", {
            scope.launch {
                runCatching { RemoteChats.remove(s.peerId, s.id, dir); RemoteChats.refresh() }
                    .onFailure { toast(ctx, it.message ?: "Couldn't delete") }
                done()
            }
        }, danger = true) { Txt("It is removed from ${s.peerName.ifBlank { "the other phone" }} too. This can't be undone.") }
    }
    if (rename || confirmDelete) return

    OcSheet(onDismiss, s.title.ifBlank { "Chat on " + s.peerName }) {
        ActionRow(Ic.Pin, if (pinned) "Unpin" else "Pin") {
            RemoteChats.togglePin(s.peerId, s.id)
            pinned = !pinned
            onDismiss()
            scope.launch { runCatching { RemoteChats.refresh() } }
        }
        ActionRow(Ic.Edit, "Rename") { rename = true }
        ActionRow(Ic.Share, "Save as a file") {
            onDismiss()
            scope.launch {
                runCatching { OutFiles.share(ctx, RemoteChats.export(ctx, s.peerId, s.id, dir)) }
                    .onFailure { toast(ctx, it.message ?: "Couldn't export the chat") }
            }
        }
        ActionRow(Ic.Phone, "Continue on this phone") {
            onDismiss()
            scope.launch {
                if (Graph.devices.isRemote || !Graph.paths.localSupported) {
                    toast(ctx, "Chats can't be created on this phone right now")
                    return@launch
                }
                runCatching { RemoteChats.handoffToLocal(ctx, s.peerId, s.id, dir) }
                    .onSuccess { NavMemory.nav.openChatInstant(it.id) }
                    .onFailure { toast(ctx, it.message ?: "Couldn't continue on this phone") }
            }
        }
        ActionRow(Ic.Archive, "Archive") {
            onDismiss()
            scope.launch {
                runCatching { RemoteChats.archive(s.peerId, s.id, dir); RemoteChats.refresh() }
                    .onFailure { toast(ctx, it.message ?: "Couldn't archive") }
            }
        }
        ActionRow(Ic.Trash, "Delete", Oc.c.danger) { confirmDelete = true }
    }
}

@Composable
fun RemoteChatScreen(r: Route.RemoteChat, nav: Nav, open: () -> Unit) {
    val c = Oc.c
    val ctx = LocalContext.current
    val peers by PairedPhones.peers.collectAsState()
    val reach by RemoteChats.reachable.collectAsState()
    val peer = peers.firstOrNull { it.id == r.peerId }
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var directory by remember { mutableStateOf("") }
    var messages by remember { mutableStateOf<List<RemoteMessage>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(0) }
    var memoryEnabled by remember { mutableStateOf(true) }
    var memoryOn by remember { mutableStateOf(true) }
    var meta by remember { mutableStateOf<RemoteMeta?>(null) }
    var agent by remember { mutableStateOf("") }
    var providerID by remember { mutableStateOf("") }
    var modelID by remember { mutableStateOf("") }
    var variant by remember { mutableStateOf("") }
    var agentInit by remember { mutableStateOf(false) }
    var modelInit by remember { mutableStateOf(false) }
    var pickAgent by remember { mutableStateOf(false) }
    var pickModel by remember { mutableStateOf(false) }
    var pickEffort by remember { mutableStateOf(false) }
    var pickSkill by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showMemory by remember { mutableStateOf(false) }
    var memFiles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var memSel by remember { mutableStateOf<String?>(null) }
    var memDraft by remember { mutableStateOf("") }
    var memBusy by remember { mutableStateOf(false) }
    val atts = remember { mutableStateListOf<Attachment>() }
    val listState = rememberLazyListState()
    val currentModel = meta?.providers?.firstOrNull { it.id == providerID }?.models?.firstOrNull { it.id == modelID }

    LaunchedEffect(r.peerId) {
        runCatching { RemoteChats.meta(r.peerId) }
            .onSuccess { m ->
                meta = m
                if (agent.isBlank()) agent = m.agent
                if (providerID.isBlank() && modelID.isBlank()) {
                    providerID = m.providerID
                    modelID = m.modelID
                    if (!modelInit) variant = m.variant
                }
            }
    }

    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(5)) { uris ->
        uris.forEach { u -> runCatching { atts.add(Attachments.describe(ctx, u)) } }
    }
    val docs = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            runCatching { atts.add(Attachments.describe(ctx, u)) }
        }
    }

    LaunchedEffect(r.peerId, r.sessionId, tick) {
        var dir = directory.ifBlank { CHAT_DIR }
        while (isActive) {
            try {
                val t = RemoteChats.transcript(r.peerId, r.sessionId, dir)
                dir = t.directory.ifBlank { dir }
                directory = dir
                if (t.title.isNotBlank()) title = t.title
                busy = t.busy
                messages = t.messages
                memoryEnabled = t.memoryEnabled
                memoryOn = t.memoryOn
                if (t.agent.isNotBlank() && !agentInit) { agent = t.agent; agentInit = true }
                if (t.model.isNotBlank() && !modelInit) {
                    val pid = t.model.substringBefore('/')
                    val mid = if ('/' in t.model) t.model.substringAfter('/') else t.model
                    if (pid.isNotBlank() && mid.isNotBlank()) { providerID = pid; modelID = mid; modelInit = true }
                }
                error = null
            } catch (e: Exception) {
                error = e.message ?: "Can't reach that phone"
            }
            delay(if (busy) 1000 else 3000)
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) runCatching { listState.animateScrollToItem(messages.lastIndex) }
    }

    LaunchedEffect(showMemory) {
        if (!showMemory) return@LaunchedEffect
        val p = PairedPhones.peers.value.firstOrNull { it.id == r.peerId } ?: return@LaunchedEffect
        memBusy = true
        runCatching { RemoteChats.memoryFiles(p) }
            .onSuccess { memFiles = it; memSel = it.keys.firstOrNull(); memDraft = memSel?.let { k -> it[k].orEmpty() }.orEmpty() }
            .onFailure { toast(ctx, it.message ?: "Couldn't load memory") }
        memBusy = false
    }

    fun send() {
        val text = input.trim()
        if ((text.isEmpty() && atts.isEmpty()) || sending) return
        val files = atts.toList()
        val had = input
        val md = currentModel
        sending = true
        input = ""
        atts.clear()
        scope.launch {
            runCatching {
                RemoteChats.promptWithAttachments(
                    ctx, r.peerId, r.sessionId, directory.ifBlank { CHAT_DIR }, text, files,
                    agent = agent.ifBlank { null }, providerID = providerID.ifBlank { null }, modelID = modelID.ifBlank { null },
                    variant = variant, allowImages = md?.images ?: true, allowPdf = md?.pdf == true,
                )
            }
                .onFailure {
                    error = it.message
                    input = had
                    atts.addAll(files)
                }
            sending = false
            tick++
        }
    }

    if (renaming) {
        var t by remember { mutableStateOf(title) }
        val done = { renaming = false }
        OcDialog("Rename chat", done, "Save", {
            scope.launch {
                runCatching { RemoteChats.rename(r.peerId, r.sessionId, directory.ifBlank { CHAT_DIR }, t.trim()) }
                    .onSuccess { title = t.trim(); RemoteChats.refresh() }
                    .onFailure { toast(ctx, it.message ?: "Couldn't rename") }
                done()
            }
        }) { OcTextField(t, { t = it }) }
    }
    if (confirmDelete) {
        val done = { confirmDelete = false }
        OcDialog("Delete this chat?", done, "Delete", {
            scope.launch {
                runCatching {
                    RemoteChats.remove(r.peerId, r.sessionId, directory.ifBlank { CHAT_DIR })
                    RemoteChats.refresh()
                }.onSuccess { done(); nav.pop() }.onFailure { toast(ctx, it.message ?: "Couldn't delete") }
            }
        }, danger = true) { Txt("It is removed from ${peer?.label?.ifBlank { "the other phone" } ?: "the other phone"} too. This can't be undone.") }
    }

    Column(Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconBtn(Ic.Back, { nav.pop() })
            Column(Modifier.weight(1f)) {
                Txt(title.ifBlank { "Chat on " + (peer?.label ?: "phone") }, size = 17.sp, weight = FontWeight.SemiBold, maxLines = 1)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Ico(Ic.Phone, tint = c.textDim, size = 12.dp)
                    Spacer(Modifier.width(4.dp))
                    Txt(peer?.label ?: r.peerId.take(8), size = 12.sp, color = c.textDim, maxLines = 1)
                }
            }
            IconBtn(Ic.More, { menu = true })
        }
        val offline = error != null || (peer != null && reach[peer.id] == false)
        if (offline) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(Oc.round(12.dp))
                    .background(c.surfaceHigh).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Txt(error ?: "Phone offline", Modifier.weight(1f), size = 13.sp, color = c.danger, maxLines = 2)
                SmallButton("Retry", { tick++ })
            }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed(messages) { _, m -> MessageCard(m) }
            if (busy) item {
                Txt("Working…", Modifier.padding(start = 6.dp), size = 13.sp, color = c.textDim)
            }
        }
        if (meta != null) Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp).padding(bottom = 4.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolChip(agent.ifBlank { "Agent" }) { pickAgent = true }
            ToolChip((currentModel?.name ?: modelID.ifBlank { "Model" }).take(28)) { pickModel = true }
            if (currentModel != null && (currentModel.variants.isNotEmpty() || currentModel.reasoning)) {
                ToolChip("Effort: " + app.ocmobile.data.Levels.title(variant)) { pickEffort = true }
            }
            ToolChip("/ Skills") { pickSkill = true }
        }
        if (atts.isNotEmpty()) Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            atts.forEachIndexed { i, a ->
                Row(
                    Modifier.clip(Oc.pill).background(c.surfaceHigh).padding(start = 12.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Ico(if (a.mime.startsWith("image/")) Ic.Image else Ic.FileUp, tint = c.textDim, size = 15.dp)
                    Spacer(Modifier.width(6.dp))
                    Txt(a.name, Modifier.widthIn(max = 150.dp), size = 13.sp, maxLines = 1)
                    IconBtn(Ic.Close, { atts.removeAt(i) }, size = 34.dp, iconSize = 14.dp)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().imePadding().navigationBarsPadding().padding(horizontal = 6.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconBtn(Ic.Image, {
                photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }, size = 42.dp)
            IconBtn(Ic.FileUp, { docs.launch(arrayOf("*/*")) }, size = 42.dp)
            OcTextField(
                input, { input = it }, modifier = Modifier.weight(1f),
                placeholder = "Message " + (peer?.label ?: "phone"), singleLine = false, minLines = 1,
            )
            if (busy) {
                SmallButton("Stop", {
                    scope.launch {
                        runCatching { RemoteChats.abort(r.peerId, r.sessionId, directory.ifBlank { CHAT_DIR }) }
                            .onFailure { error = it.message }
                        tick++
                    }
                }, danger = true)
            } else {
                SmallButton("Send", { send() }, filled = true)
            }
        }
    }

    if (menu) OcSheet({ menu = false }, title.ifBlank { "Chat" }) {
        val dir = directory.ifBlank { CHAT_DIR }
        ActionRow(Ic.Pin, if (RemoteChats.isPinned(r.peerId, r.sessionId)) "Unpin" else "Pin") {
            RemoteChats.togglePin(r.peerId, r.sessionId)
            menu = false
            scope.launch { runCatching { RemoteChats.refresh() } }
        }
        ActionRow(Ic.Edit, "Rename") { menu = false; renaming = true }
        ActionRow(Ic.Sparkle, "View memory") { menu = false; showMemory = true }
        if (memoryEnabled) ActionRow(Ic.Sparkle, if (memoryOn) "Memory off for this chat" else "Memory on for this chat") {
            val on = !memoryOn
            menu = false
            scope.launch {
                runCatching { RemoteChats.setMemory(r.peerId, r.sessionId, on) }
                    .onSuccess { memoryOn = on; tick++ }
                    .onFailure { toast(ctx, it.message ?: "Couldn't change memory") }
            }
        }
        if (memoryEnabled && memoryOn) ActionRow(Ic.Sparkle, "Save to memory") {
            menu = false
            scope.launch {
                runCatching {
                    RemoteChats.prompt(
                        r.peerId, r.sessionId, dir,
                        "Update my memory from this conversation: save what is lasting and worth remembering about me and my projects, briefly. Don't save what is already there.",
                        agent = agent.ifBlank { null }, providerID = providerID.ifBlank { null }, modelID = modelID.ifBlank { null }, variant = variant,
                    )
                }.onSuccess { tick++ }.onFailure { toast(ctx, it.message ?: "Couldn't send") }
            }
        }
        ActionRow(Ic.Share, "Save as a file") {
            menu = false
            scope.launch {
                runCatching { OutFiles.share(ctx, RemoteChats.export(ctx, r.peerId, r.sessionId, dir)) }
                    .onFailure { toast(ctx, it.message ?: "Couldn't export the chat") }
            }
        }
        ActionRow(Ic.Phone, "Continue on this phone") {
            menu = false
            scope.launch {
                if (Graph.devices.isRemote || !Graph.paths.localSupported) {
                    toast(ctx, "Chats can't be created on this phone right now")
                    return@launch
                }
                runCatching { RemoteChats.handoffToLocal(ctx, r.peerId, r.sessionId, dir) }
                    .onSuccess {
                        toast(ctx, "Continued in a new chat on this phone")
                        nav.pop()
                    }
                    .onFailure { toast(ctx, it.message ?: "Couldn't continue on this phone") }
            }
        }
        ActionRow(Ic.Archive, "Archive") {
            menu = false
            scope.launch {
                runCatching { RemoteChats.archive(r.peerId, r.sessionId, dir); RemoteChats.refresh() }
                    .onSuccess { nav.pop() }
                    .onFailure { toast(ctx, it.message ?: "Couldn't archive") }
            }
        }
        ActionRow(Ic.Trash, "Delete", c.danger) { menu = false; confirmDelete = true }
    }

    if (showMemory) OcSheet({ showMemory = false }, "Memory on " + (peer?.label ?: "the phone"), skipHalf = false) {
        if (memBusy) {
            Txt("Loading…", size = 14.sp, color = c.textDim)
        } else if (memFiles.isEmpty()) {
            Txt("No memory files on that phone yet.", size = 15.sp, color = c.textDim)
        } else {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                memFiles.keys.forEach { k ->
                    val sel = k == memSel
                    Box(
                        Modifier.clip(Oc.pill).background(if (sel) c.text else c.surfaceHigh).clickable {
                            memSel = k; memDraft = memFiles[k].orEmpty()
                        }.padding(horizontal = 12.dp, vertical = 7.dp),
                    ) { Txt(k, size = 13.sp, color = if (sel) c.bg else c.text, maxLines = 1) }
                }
            }
            val sel = memSel
            if (sel != null) {
                OcTextField(memDraft, { memDraft = it }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = false, minLines = 6)
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                    SmallButton("Save", {
                        val p = PairedPhones.peers.value.firstOrNull { it.id == r.peerId } ?: return@SmallButton
                        scope.launch {
                            runCatching {
                                RemoteChats.putMemoryFile(p, sel, memDraft)
                                RemoteChats.memoryFiles(p)
                            }.onSuccess { memFiles = it; toast(ctx, "Memory saved") }
                                .onFailure { toast(ctx, it.message ?: "Couldn't save memory") }
                        }
                    }, filled = true)
                }
            }
        }
    }
    if (pickAgent) OcSheet({ pickAgent = false }, "Agent", skipHalf = false) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            val all = meta?.agents.orEmpty()
            val prim = all.filter { it.mode != "subagent" }
            val subs = all.filter { it.mode == "subagent" }
            if (prim.isEmpty()) Txt("No agents listed on that phone.", Modifier.padding(20.dp), size = 15.sp, color = c.textDim)
            prim.forEach { a ->
                PickAction(a.name.replaceFirstChar { it.uppercase() }, a.description, agent == a.name) { agent = a.name; pickAgent = false }
            }
            if (subs.isNotEmpty()) {
                Txt("Sub-agents", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), size = 13.sp, color = c.textDim)
                subs.forEach { a ->
                    PickAction(a.name.replaceFirstChar { it.uppercase() }, a.description, agent == a.name) { agent = a.name; pickAgent = false }
                }
            }
        }
    }
    if (pickModel) OcSheet({ pickModel = false }, "Model", skipHalf = false) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            val provs = meta?.providers.orEmpty().filter { it.models.isNotEmpty() }
            if (provs.isEmpty()) Txt("No models listed on that phone.", Modifier.padding(20.dp), size = 15.sp, color = c.textDim)
            provs.forEach { p ->
                Txt(p.name, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), size = 13.sp, color = c.textDim)
                p.models.forEach { m ->
                    val sel = p.id == providerID && m.id == modelID
                    PickAction(m.name, listOfNotNull(m.id.takeIf { it != m.name }, "thinking".takeIf { m.reasoning }, "images".takeIf { m.images }).joinToString(" · "), sel) {
                        providerID = p.id
                        modelID = m.id
                        if (variant !in m.variants) variant = ""
                        modelInit = true
                        pickModel = false
                    }
                }
            }
        }
    }
    if (pickEffort) OcSheet({ pickEffort = false }, "Effort", skipHalf = false) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            PickAction("Auto", "The provider's default", variant.isBlank()) { variant = ""; pickEffort = false }
            currentModel?.variants.orEmpty().forEach { n ->
                val lv = app.ocmobile.data.Levels.of(n)
                PickAction(lv.title, lv.sub, variant == n) { variant = n; pickEffort = false }
            }
            Txt("Higher effort means more thorough responses, but takes longer and uses your limits faster.", Modifier.padding(20.dp), size = 14.sp, color = c.textDim)
        }
    }
    if (pickSkill) OcSheet({ pickSkill = false }, "Skills and commands", skipHalf = false) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            val cmds = meta?.commands.orEmpty()
            if (cmds.isEmpty()) Txt("No skills or commands on that phone.", Modifier.padding(20.dp), size = 15.sp, color = c.textDim)
            cmds.forEach { cmd ->
                PickAction("/" + cmd.name, listOfNotNull(cmd.source.takeIf { it.isNotBlank() }, cmd.description.takeIf { it.isNotBlank() }).joinToString(" · "), false) {
                    val base = input.trimEnd()
                    input = (if (base.isBlank() || base.endsWith("\n")) "" else "$base ") + "/" + cmd.name + " "
                    pickSkill = false
                }
            }
        }
    }
}

@Composable
private fun ToolChip(label: String, onClick: () -> Unit) {
    val c = Oc.c
    Box(Modifier.clip(Oc.pill).background(c.surfaceHigh).tap(scale = 0.97f, onClick = onClick).padding(horizontal = 12.dp, vertical = 7.dp)) {
        Txt(label, size = 13.sp, color = c.text, maxLines = 1)
    }
}

@Composable
private fun PickAction(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    val c = Oc.c
    Row(
        Modifier.fillMaxWidth().tap(scale = 0.98f, onClick = onClick).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Txt(title, size = 17.sp, maxLines = 1)
            if (subtitle.isNotBlank()) Txt(subtitle, size = 13.sp, color = c.textDim, maxLines = 2)
        }
        if (selected) Ico(Ic.Check, tint = c.link, size = 22.dp)
    }
}

@Composable
private fun MessageCard(m: RemoteMessage) {
    val c = Oc.c
    val user = m.role == "user"
    Box(Modifier.fillMaxWidth(), contentAlignment = if (user) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(
            Modifier.fillMaxWidth(if (user) 0.86f else 0.94f).clip(Oc.round(18.dp))
                .background(if (user) c.surfaceHigh else c.surface).padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            if (!user && m.agent.isNotBlank()) {
                Txt(m.agent, size = 12.sp, color = c.textDim, maxLines = 1)
                Spacer(Modifier.padding(top = 2.dp))
            }
            m.parts.forEach { p -> PartView(p) }
            if (m.error.isNotBlank()) Txt(m.error, size = 13.sp, color = c.danger, raw = true)
        }
    }
}

@Composable
private fun PartView(p: RemotePart) {
    val c = Oc.c
    if (p.type == "text") {
        if (p.text.isNotBlank()) Txt(p.text, size = 15.sp, lineHeight = 22.sp, raw = true)
    } else if (p.type == "tool") {
        Column(Modifier.padding(vertical = 3.dp)) {
            Txt("• ${p.tool} ${p.status}".trim(), size = 13.sp, color = c.textDim, maxLines = 1, raw = true)
            if (p.title.isNotBlank()) Txt(p.title, size = 13.sp, color = c.textDim, maxLines = 2, raw = true)
            if (p.output.isNotBlank()) Txt(p.output.take(1200), size = 13.sp, color = c.textDim, maxLines = 12, raw = true)
        }
    }
}
