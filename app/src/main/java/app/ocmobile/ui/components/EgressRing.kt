package app.ocmobile.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.ocmobile.Graph
import app.ocmobile.data.I18n
import app.ocmobile.runtime.Egress
import app.ocmobile.runtime.EgressLimit
import app.ocmobile.ui.Nav
import app.ocmobile.ui.Route
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import app.ocmobile.ui.theme.rememberMotionEnabled
import kotlinx.coroutines.delay

/**
 * Estimated free-model limit for the current exit IP: fills over time toward 100 %, blinks when
 * the limit hits, shows a small check while the IP answered cleanly. Tap opens the New IP screen.
 */
@Composable
fun EgressRing(nav: Nav, bare: Boolean = false) {
    val eg by Egress.state.collectAsState()
    val limit by EgressLimit.state.collectAsState()
    val preset = if (eg.preset != "off") eg.preset else Graph.prefs.egressPreset
    if (preset == "off") return
    val c = Oc.c
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(limit.limited, limit.ip, limit.startedAt) {
        while (true) {
            now = System.currentTimeMillis()
            delay(500)
        }
    }
    val limited = limit.limited
    val busy = eg.phase == "rotating" || eg.phase == "starting" || eg.phase == "verifying"
    val errored = eg.phase == "error"
    val prog = when {
        limited -> 1f
        busy || errored -> 0f
        else -> limit.progress(now)
    }
    val col = when {
        limited -> if (busy) c.warn else c.danger
        errored || busy -> c.textDim
        prog >= 0.9f -> c.danger
        prog >= 0.7f -> c.warn
        else -> c.accent
    }
    val pulse = if (rememberMotionEnabled()) rememberInfiniteTransition(label = "egress_pulse")
        .animateFloat(1f, 0.25f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "egress_pulse_alpha") else null
    val p = pulse?.value ?: 1f
    val alpha = when {
        limited -> p                       // blink while the limit swaps the IP
        busy -> 0.45f + 0.55f * p          // subtle pulse while a manual swap starts
        errored -> 0.35f
        else -> 1f
    }
    val showCheck = !limited && !busy && !errored && eg.clean == true
    val cloudLook = Oc.look.id == "kimi" || Oc.look.id == "cloud"
    val ring = if (Oc.look.id == "hairline") 20.dp else 22.dp
    val stroke = if (Oc.look.id == "hairline") 1.5.dp else 2.5.dp
    Box(
        Modifier
            .size(if (cloudLook) 48.dp else 44.dp)
            .clip(CircleShape)
            .then(
                if (cloudLook && !bare) Modifier.background(c.surfaceHigh.copy(alpha = 0.7f)).border(1.dp, c.border, CircleShape)
                else Modifier
            )
            .tap(onClick = { nav.push(Route.Egress) })
            .semantics { contentDescription = I18n.t("IP limit") },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(ring)) {
            val w = stroke.toPx()
            val d = size.minDimension
            val center = Offset(size.width / 2f, size.height / 2f)
            drawCircle(c.text.copy(alpha = 0.12f), radius = (d - w) / 2f, center = center, style = Stroke(w))
            if (prog > 0.004f) {
                drawArc(
                    col.copy(alpha = alpha),
                    -90f,
                    360f * prog.coerceIn(0f, 1f),
                    false,
                    topLeft = Offset((size.width - d) / 2f + w / 2f, (size.height - d) / 2f + w / 2f),
                    size = Size(d - w, d - w),
                    style = Stroke(w, cap = StrokeCap.Round),
                )
            } else {
                // empty ring still reads as a meter: dot where the arc starts
                drawCircle(col.copy(alpha = alpha), w / 2f, Offset(size.width / 2f, w / 2f))
            }
        }
        if (showCheck) Ico(Ic.Check, tint = col, size = 12.dp)
    }
}
