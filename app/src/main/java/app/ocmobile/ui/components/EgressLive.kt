package app.ocmobile.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.runtime.Egress
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Mo
import app.ocmobile.ui.theme.Oc
import kotlinx.coroutines.delay

/** A one-second clock that only runs while something is on screen. */
@Composable
private fun rememberNow(active: Boolean): Long {
    val now by produceState(System.currentTimeMillis(), active) {
        value = System.currentTimeMillis()
        while (active) { delay(400); value = System.currentTimeMillis() }
    }
    return now
}

private fun egressBusy(st: Egress.State) = st.phase == "rotating" || st.phase == "starting" || st.phase == "verifying"

/** Short line for the top pill: "WARP :: trying IP 2/4 · BR". */
private fun egressLine(st: Egress.State): String {
    val where = if (st.loc.isNotBlank()) " · ${st.loc}" else ""
    return when (st.phase) {
        "rotating" -> "${st.preset.uppercase()} :: trying IP ${st.attempt}/${st.maxAttempts}$where"
        "starting" -> "${st.preset.uppercase()} :: starting…"
        "verifying" -> "checking IP ${st.ip.ifBlank { "…" }}…"
        "ready" -> when (st.clean) {
            true -> "Clean IP · ${st.ip}$where"
            false -> "IP rate limited · ${st.ip}$where"
            else -> "New IP · ${st.ip}$where"
        }
        "error" -> "No clean IP · ${st.message}"
        else -> ""
    }
}

/**
 * The live exit-IP state, in a slim pill that drops in under the top bar while the route rotates and stays a
 * few seconds with the result: "WARP :: trying IP 2/4", then "Clean IP · 203.0.113.7 · BR".
 */
@Composable
fun EgressTopBar(onOpen: () -> Unit) {
    val c = Oc.c
    val st by Egress.state.collectAsState()
    val busy = egressBusy(st)
    val recent = st.endedAt > 0 && System.currentTimeMillis() - st.endedAt < 10_000
    val show = busy || (st.phase == "ready" && st.clean == true && recent) || (st.phase == "error" && recent)
    val now = rememberNow(show && !busy)
    val visible = busy || (st.phase == "ready" && st.clean == true && st.endedAt > 0 && now - st.endedAt < 10_000) ||
        (st.phase == "error" && st.endedAt > 0 && now - st.endedAt < 10_000)
    if (st.preset == "off") return
    Box(Modifier.fillMaxSize().statusBarsPadding().padding(top = 60.dp), contentAlignment = Alignment.TopCenter) {
        AnimatedVisibility(
            visible,
            enter = fadeIn(tween(Mo.SMALL, easing = Mo.Out)) + slideInVertically(tween(Mo.MEDIUM, easing = Mo.Out)) { -it / 2 },
            exit = fadeOut(tween(Mo.TAP, easing = Mo.Out)) + slideOutVertically(tween(Mo.SMALL, easing = Mo.Out)) { -it / 2 },
        ) {
            val dot = when {
                st.phase == "error" -> c.danger
                st.phase == "ready" && st.clean == true -> c.text
                else -> c.warn
            }
            Row(
                Modifier.padding(horizontal = 16.dp).clip(Oc.pill).background(c.surfaceHigh).border(1.dp, c.border, Oc.pill)
                    .clickable { onOpen() }.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (busy) Spinner(size = 14.dp, color = c.textDim, stroke = 1.8.dp)
                else Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
                Spacer(Modifier.width(8.dp))
                Txt(
                    egressLine(st), size = 13.sp, color = if (st.phase == "error") c.danger else c.text,
                    weight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 280.dp),
                )
            }
        }
    }
}

/**
 * The same story as an output card in the chat that hit the limit: attempt N of M, the check, then the clean
 * IP. Stays a few seconds after the end so the result is readable.
 */
@Composable
fun EgressChatCard(chatId: String, onOpen: () -> Unit) {
    val st by Egress.state.collectAsState()
    val mine = st.chat == chatId
    val busy = egressBusy(st)
    val show = mine && (busy || (st.endedAt > 0 && System.currentTimeMillis() - st.endedAt < 12_000))
    val now = rememberNow(show && !busy)
    val visible = mine && (busy || (st.endedAt > 0 && now - st.endedAt < 12_000))
    if (!visible) return
    val tone = when {
        st.phase == "error" -> Tone.Bad
        busy -> Tone.Wait
        else -> Tone.Calm
    }
    val title = when (st.phase) {
        "rotating" -> "Free limit on this IP — trying another"
        "starting" -> "Starting a new exit IP"
        "verifying" -> "New IP up — checking it"
        "ready" -> if (st.clean == true) "Clean IP — sending your message again" else "New IP — sending your message again"
        "error" -> "No clean IP right now"
        else -> "Exit IP"
    }
    val body = when (st.phase) {
        "rotating" -> "Attempt ${st.attempt} of ${st.maxAttempts} via ${st.preset.uppercase()}"
        "starting" -> "Bringing ${st.preset.uppercase()} up"
        "verifying" -> "A tiny test to the free model is running through ${st.ip.ifBlank { "the new route" }}"
        "ready" -> listOf(st.ip, st.loc, st.backend).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "Route ready" }
        "error" -> st.message.ifBlank { "The next message will try again" }
        else -> ""
    }
    Notice(
        icon = Ic.Globe,
        title = title,
        body = body,
        tone = tone,
        meta = if (busy && st.attempt > 0) { { NoticeMeta("Step ${st.attempt} of ${st.maxAttempts} · ${st.preset.uppercase()}") } } else null,
        actions = { NoticeButton("New IP settings", onOpen) },
    )
}
