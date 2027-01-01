package app.ocmobile.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import app.ocmobile.MainActivity
import app.ocmobile.R
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Runs scheduled tasks in a foreground service, so they start when the app is closed, the screen is off or the phone
 * just rebooted: the process stays alive and the CPU awake until the agent is done, and the ongoing notification says
 * which task is running. [Scheduler.run] does the work; this only keeps Android from stopping it.
 */
class ScheduledRunService : Service() {
    companion object {
        private const val CHANNEL = "scheduled_tasks"
        private const val NOTIFY_ID = 0x5c41
        private const val EXTRA_ID = "id"
        private const val EXTRA_AT = "at"

        /** Starts the service for task [id]. [at] is the planned time of the alarm (0 for a manual run, -1 if unknown). */
        fun start(ctx: Context, id: String, at: Long = 0L) {
            val i = Intent(ctx, ScheduledRunService::class.java).putExtra(EXTRA_ID, id).putExtra(EXTRA_AT, at)
            runCatching { ContextCompat.startForegroundService(ctx, i) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
        android.util.Log.e("cl0udly", "scheduled task service job failed", e) // i18n-ignore
    })
    private val lock = Any()
    private var active = 0
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, I18n.t("Scheduled tasks"), NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_ID).orEmpty()
        val at = intent?.getLongExtra(EXTRA_AT, 0L) ?: 0L
        val task = Scheduler.tasks.value.firstOrNull { it.id == id }
        // within 5 seconds of startForegroundService, even when the task was removed in the meantime
        startForeground(NOTIFY_ID, notification(task?.title?.takeIf { it.isNotBlank() } ?: I18n.t("Scheduled task")))
        if (task == null) {
            val idle = synchronized(lock) { active <= 0 }
            if (idle) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        synchronized(lock) {
            if (active == 0) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ocmobile:scheduled-service").apply {
                    setReferenceCounted(false)
                    acquire(25 * 60_000L)
                }
            }
            active++
        }
        scope.launch {
            try { Scheduler.run(applicationContext, task, at) } finally { oneFinished() }
        }
        return START_NOT_STICKY
    }

    private fun oneFinished() {
        val last = synchronized(lock) {
            active = (active - 1).coerceAtLeast(0)
            if (active == 0) {
                wake?.let { if (it.isHeld) it.release() }
                wake = null
                true
            } else false
        }
        if (last) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        synchronized(lock) {
            active = 0
            wake?.let { if (it.isHeld) it.release() }
            wake = null
        }
        super.onDestroy()
    }

    private fun notification(title: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(I18n.t("Running the scheduled task…"))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
