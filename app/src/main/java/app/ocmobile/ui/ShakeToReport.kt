package app.ocmobile.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import app.ocmobile.Graph
import app.ocmobile.data.Report
import app.ocmobile.data.Widgets
import kotlinx.coroutines.launch
import kotlin.math.sqrt

private const val SHAKE_G = 2.3f
private const val SHAKE_WINDOW_MS = 1600L
private const val SHAKE_COOLDOWN_MS = 6000L

/** Three strong shakes in under 1.6 s open the report screen with a screen grab. */
@Composable
fun ShakeToReport() {
    val ctx = LocalContext.current
    val activity = ctx as? Activity ?: (ctx as? ContextWrapper)?.baseContext as? Activity
    val resumed by Widgets.resumed.collectAsState()
    DisposableEffect(resumed, activity) {
        if (!resumed || activity == null) return@DisposableEffect onDispose {}
        val sm = activity.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return@DisposableEffect onDispose {}
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?: return@DisposableEffect onDispose {}
        val nav = NavMemory.nav
        val hits = ArrayDeque<Long>()
        var cooldownUntil = 0L
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (!Graph.prefs.onboarded) return
                val v = event.values
                val g = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]) / SensorManager.GRAVITY_EARTH
                if (g < SHAKE_G) return
                val now = SystemClock.elapsedRealtime()
                if (now < cooldownUntil) return
                hits.addLast(now)
                while (hits.isNotEmpty() && now - hits.first() > SHAKE_WINDOW_MS) hits.removeFirst()
                if (hits.size < 3) return
                hits.clear()
                cooldownUntil = now + SHAKE_COOLDOWN_MS
                if (nav.current is Route.Report) return
                val focus = (nav.current as? Route.Chat)?.id
                Graph.scope.launch {
                    val shot = Report.capture(activity)
                    Report.focusChatId = focus
                    Report.lastShot = shot
                    nav.push(Route.Report)
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        sm.registerListener(listener, acc, SensorManager.SENSOR_DELAY_GAME)
        onDispose { sm.unregisterListener(listener) }
    }
}
