package app.ocmobile.ui.screens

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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.data.CHAT_DIR
import app.ocmobile.data.PairedPhones
import app.ocmobile.data.RemoteChats
import app.ocmobile.data.RemoteMessage
import app.ocmobile.data.RemotePart
import app.ocmobile.data.RemoteSession
import app.ocmobile.ui.Nav
import app.ocmobile.ui.Route
import app.ocmobile.ui.components.Ico
import app.ocmobile.ui.components.IconBtn
import app.ocmobile.ui.components.OcTextField
import app.ocmobile.ui.components.SmallButton
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import androidx.lifecycle.repeatOnLifecycle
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
    val hint = buildString {
        append(s.peerCodename)
        if (s.busy) append(" · working")
        if (reachable == false) append(" · offline")
    }
    Row(
        modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Ico(Ic.Phone, tint = c.textDim, size = 20.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Txt(s.title.ifBlank { "Untitled" }, size = 16.sp, maxLines = 1)
            Txt(hint, size = 12.sp, color = if (reachable == false) c.danger else c.textDim, maxLines = 1)
        }
    }
}

@Composable
fun RemoteChatScreen(r: Route.RemoteChat, nav: Nav, open: () -> Unit) {
    val c = Oc.c
    val peers by PairedPhones.peers.collectAsState()
    val reach = RemoteChats.reachable.collectAsState()
    val peer = peers.firstOrNull { it.id == r.peerId }
    val peerReach by remember(peer?.id) { androidx.compose.runtime.derivedStateOf { peer?.id?.let { reach.value[it] } } }
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var directory by remember { mutableStateOf("") }
    var messages by remember { mutableStateOf<List<RemoteMessage>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(0) }
    val listState = rememberLazyListState()

    val life = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    // polls only while on screen: stops in background and refreshes at once when resumed
    LaunchedEffect(r.peerId, r.sessionId, tick, life) {
        life.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            var dir = directory.ifBlank { CHAT_DIR }
            while (isActive) {
                try {
                    val t = RemoteChats.transcript(r.peerId, r.sessionId, dir)
                    dir = t.directory.ifBlank { dir }
                    if (directory != dir) directory = dir
                    if (t.title.isNotBlank() && title != t.title) title = t.title
                    busy = t.busy
                    // only reassign when something changed, so an unchanged poll does not recompose the list
                    if (messages != t.messages) messages = t.messages
                    error = null
                } catch (e: Exception) {
                    error = e.message ?: "Can't reach that phone"
                }
                delay(if (busy) 1000 else 3000)
            }
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) runCatching { listState.animateScrollToItem(messages.lastIndex) }
    }

    fun send() {
        val text = input.trim()
        if (text.isEmpty() || sending) return
        sending = true
        input = ""
        scope.launch {
            runCatching { RemoteChats.prompt(r.peerId, r.sessionId, directory.ifBlank { CHAT_DIR }, text) }
                .onFailure { error = it.message; input = text }
            sending = false
            tick++
        }
    }

    Column(Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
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
        }
        val offline = error != null || peerReach == false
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
        Row(
            Modifier.fillMaxWidth().imePadding().navigationBarsPadding().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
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
