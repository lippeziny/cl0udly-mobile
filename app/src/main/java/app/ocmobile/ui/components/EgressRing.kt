package app.ocmobile.ui.components

import androidx.compose.animation.*
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.Background
import androidx.compose.foundation.clickable.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberSelection
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawArc
import androidx.compose.ui.draw.drawText
import androidx.compose.ui.geometry.{Offset, Size}
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.px
import androidx.compose.ui.unit.textSp
import androidx.compose.ui.unit.textSize
import androidx.compose.ui.util.rememberInfiniteTransition
import androidx.compose.ui.unit.IntOffset
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Mo
import app.ocmobile.ui.theme.Oc
import app.ocmobile.runtime.Egress
import app.ocmobile.runtime.EgressLimit
import kotlin.math.abs

/**
 * Circular free‑model limit consumption indicator.
 * Place it in the top‑bar alongside UsageRing (bare = true for the joined pill).
 */
@Composable
fun EgressRing(nav: Nav, bare: Boolean = false) {
    // Visible only when the egress preset is not “off”
    val preset = remember { Graph.prefs.egressPreset }
    if (preset == "off") return

    val limitState by EgressLimit.state.collectAsState()
    val egressState by Egress.state.collectAsState()

    // Animated progress 0..1 (smooth between StateFlow emissions)
    val prog by animateFloatAsState(
        target = EgressLimit.progress(),
        tween(200)
    )

    // Blink control when the limit is hit and we are swapping IP
    val isLimited = limitState.limited
    val isClean = egressState.clean == true && EgressLimit.startedAt > 0

    // Tap target: 48dp circle
    val size = if (bare) 24.dp else 48.dp

    // The ring itself is about 22dp inside the touch area
    val ringSize = minOf(size.width, size.height) * 0.45f

    // Tap handler opens the Egress screen
    if (!bare) {
        Modifier
            .size(48.dp)
            .clickable { nav.push(Route.Egress) }
    }

    // Draw the ring
    Canvas(
        modifier = Modifier
            .size(ringSize)
            .background(
                if (bare) null else MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(ringSize / 2f)
            )
    ) {
        // Remember infinite transition for blinking when limited
        val t = rememberInfiniteTransition(label = "egress_ring")

        // Determine ring color and content based on state
        if (isLimited) {
            // Full ring, blinking while swapping IP
            val alpha by t.tween(
                1f, // start
                0.25f, // end
                mode = RepeatMode.Reverse
            )
            val color = when {
                egressState.phase == "error" -> Oc.c.danger
                else -> Oc.c.warn
            }
            // full arc 360°
            drawArc(
                color.copy(alpha = alpha),
                -90f,
                360f,
                false,
                Offset(ringSize / 2f, ringSize / 2f),
                Size(ringSize, ringSize),
                style = Stroke(2.5f, cap = StrokeCap.Round),
            )
        } else if (isClean) {
            // Progress arc with OK check in center
            // color shifts from accent → warn → danger as progress → 1
            val ringColor = when (prog) {
                in 0f..0.5f -> Oc.c.accent
                in 0.5f..0.8f -> Oc.c.warn
                else -> Oc.c.danger
            }
            // progress arc from -90° clockwise
            drawArc(
                ringColor,
                -90f,
                360f * prog.minOf(1f),
                false,
                Offset(ringSize / 2f, ringSize / 2f),
                Size(ringSize, ringSize),
                style = Stroke(2.5f, cap = StrokeCap.Round),
            )
            // center OK check icon
            val checkSize = minOf(ringSize.width, ringSize.height) * 0.4f
            val checkOffset = Offset(ringSize / 2f - checkSize / 2f, ringSize / 2f - checkSize / 2f)
            Icon(
                Ic.Check,
                tint = androidx.compose.ui.graphics.Color.White,
                size = checkSize.dp,
                offset = checkOffset,
            )
        } else {
            // Not limited, not clean yet (e.g. starting up) – subtle pulsing empty ring
            val alpha by rememberInfiniteTransition(label = "egress_ring_pulse").tween(
                0.2f,
                1f,
                mode = RepeatMode.Reverse
            )
            drawArc(
                Oc.c.textDim.copy(alpha = alpha),
                -90f,
                360f * 0.1f, // tiny progress
                false,
                Offset(ringSize / 2f, ringSize / 2f),
                Size(ringSize, ringSize),
                style = Stroke(2.5f, cap = StrokeCap.Round),
            )
        }
    }
}