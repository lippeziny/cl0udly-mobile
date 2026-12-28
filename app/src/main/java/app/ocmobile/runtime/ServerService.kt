package app.ocmobile.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import app.ocmobile.Graph
import app.ocmobile.MainActivity
import app.ocmobile.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Foreground service that hosts the `opencode serve` process. */
class ServerService : Service() {
    companion object {
        const val ACTION_START = "app.ocmobile.START"
        const val ACTION_STOP = "app.ocmobile.STOP"
        /** "Keep CPU awake" changed while the server runs: take or let go of the wakelock now (issue #25). */
        const val ACTION_WAKE = "app.ocmobile.WAKE"
        /** Whether the CPU wakelock is held right now, for the Server screen. */
        var wakeHeld by androidx.compose.runtime.mutableStateOf(false)
            private set
        private const val CHANNEL = "server"
        private const val ID = 1
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> android.util.Log.e("cl0udly", "server service job failed", e) }) // i18n-ignore
    private var job: Job? = null
    private var collectorJob: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        startForeground(ID, notification(stateText(Graph.runtime.state.value)))
        if (intent?.action == ACTION_STOP) {
            Graph.runtime.stopServer()
            stopSelf()
            return START_NOT_STICKY
        }
        applyWake()
        ensureCollector()
        refreshNotification()
        if (intent?.action == ACTION_WAKE && job?.isActive == true) return START_STICKY
        if (job?.isActive != true) {
            job = scope.launch {
                try {
                    Graph.runtime.supervise()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    android.util.Log.e("cl0udly", "server supervisor failed", e) // i18n-ignore
                } finally {
                    job = null
                    if (!destroyed) {
                        stopForeground(Service.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        return START_STICKY
    }

    private var closing: Job? = null

    /**
     * Swiped away from the recent apps: the server used to stay until Force Stop and drain the battery (issue #56).
     * What is running is finished first; twenty quiet seconds, since a cut-off task goes on by itself after a moment.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!Graph.prefs.stopOnSwipe || closing?.isActive == true) return
        closing = scope.launch {
            var quiet = 0
            while (quiet < 4) {
                kotlinx.coroutines.delay(5_000)
                if (Graph.chats.foreground || !Graph.prefs.stopOnSwipe) return@launch
                quiet = if (Graph.runtime.needed()) 0 else quiet + 1
            }
            Graph.runtime.rest()
        }
    }

    override fun onDestroy() {
        destroyed = true
        scope.cancel()
        collectorJob = null
        job = null
        wake?.let { if (it.isHeld) it.release() }
        wake = null; wakeHeld = false
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(ID)
        super.onDestroy()
    }

    private fun stateText(s: RuntimeState): String = when (s) {
        is RuntimeState.Running -> "OpenCode ${s.version}, localhost:${Graph.prefs.serverPort}"
        is RuntimeState.Crashed -> if (s.message.contains("Restarting", ignoreCase = true)) "Restarting…" else "Server crashed"
        is RuntimeState.Stopped -> "Stopped"
        else -> "Starting server…"
    }

    private fun ensureCollector() {
        if (collectorJob?.isActive == true) return
        collectorJob = scope.launch {
            Graph.runtime.state.collect { s ->
                if (!destroyed) getSystemService(NotificationManager::class.java).notify(ID, notification(stateText(s)))
            }
        }
    }

    private fun refreshNotification() {
        if (destroyed) return
        getSystemService(NotificationManager::class.java).notify(ID, notification(stateText(Graph.runtime.state.value)))
    }

    /** Holds the CPU wakelock exactly when "Keep CPU awake" is on; called on start and whenever the switch moves. */
    private fun applyWake() {
        if (Graph.prefs.keepAwake && wake == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ocmobile:server").apply { setReferenceCounted(false); acquire() }
        } else if (!Graph.prefs.keepAwake) {
            wake?.let { if (it.isHeld) it.release() }
            wake = null
        }
        wakeHeld = wake?.isHeld == true
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, app.ocmobile.data.I18n.t("OpenCode server"), NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("OpenCode")
            .setContentText(app.ocmobile.data.I18n.t(text))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, app.ocmobile.data.I18n.t("Stop"), stop).build())
            .build()
    }
}
