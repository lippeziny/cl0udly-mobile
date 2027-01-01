package app.ocmobile.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import app.ocmobile.Graph
import app.ocmobile.api.str
import app.ocmobile.runtime.RuntimeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.Calendar

/** Scheduled task: at the given time it creates a session in the project and sends the prompt to it. */
@Serializable
data class ScheduledTask(
    val id: String,
    val title: String,
    val prompt: String,
    val directory: String,
    val hour: Int,
    val minute: Int,
    val repeat: String,          // once | daily | weekly | interval
    val enabled: Boolean = true,
    val lastRun: Long = 0,
    /** Weekly: the day it runs on, as in [Calendar.DAY_OF_WEEK]; 0 in tasks from before it was kept. */
    val day: Int = 0,
    /** Weekly: comma-separated extra days (1..7, [Calendar.DAY_OF_WEEK]) when the task runs more than once a week. */
    val days: String = "",
    /** Interval: how many hours between runs. */
    val hours: Int = 0,
    /** Id of a paired phone to run on; empty means this phone. */
    val device: String = "",
    /** What happened on the last run: Done, Sent to <phone>, or the error. */
    val lastStatus: String = "",
    /** When the next run is planned (ms since epoch); 0 in tasks saved before it was kept, then it is worked out again. */
    val nextTime: Long = 0,
)

/** All days a weekly task runs on, from [ScheduledTask.days] or the single [ScheduledTask.day]. */
fun ScheduledTask.daySet(): Set<Int> = days.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in 1..7 }.toSet()
    .ifEmpty { setOfNotNull(day.takeIf { it in 1..7 }) }

object Scheduler {
    private val json = Json { ignoreUnknownKeys = true }
    val tasks = MutableStateFlow<List<ScheduledTask>>(emptyList())
    private val lock = Any()
    /** Tasks running right now, so an alarm, a catch-up and a manual run never start the same task at the same time. */
    private val running = java.util.Collections.synchronizedSet(HashSet<String>())
    /** A repeating task missed longer ago than this is not caught up any more; only its next run is planned. */
    private const val REPEAT_GRACE = 24 * 60 * 60_000L

    /**
     * Reads the tasks and makes sure every enabled one has an alarm. A task whose last time went by while the app was
     * closed or the phone was off (up to a day for repeating ones) is run once right away, then stays on schedule.
     */
    fun load(ctx: Context) {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        val due = ArrayList<Pair<ScheduledTask, Long>>()
        synchronized(lock) {
            var list = runCatching { json.decodeFromString(ListSerializer(ScheduledTask.serializer()), Graph.prefs.scheduledJson) }.getOrDefault(emptyList())
            // a run the phone killed halfway stays "Running…" otherwise; after this long it is clearly over
            list = list.map { t ->
                if (t.lastRun > 0 && now - t.lastRun > 25 * 60_000L && (t.lastStatus == "Running…" || t.lastStatus == "Sending…"))
                    t.copy(lastStatus = "Failed: " + I18n.t("interrupted"))
                else t
            }
            // the day of a weekly task used to be whatever day the app started on, so after a restart it moved
            if (list.any { it.repeat == "weekly" && it.day == 0 })
                list = list.map { t -> if (t.repeat == "weekly" && t.day == 0) t.copy(day = dayOf(t.lastRun.takeIf { it > 0 } ?: now)) else t }
            val updated = list.map { t ->
                if (!t.enabled) return@map t
                val missedAt = lastDue(t, now)
                when {
                    t.repeat == "once" -> when {
                        // it already began: a one-time task never runs twice
                        t.lastRun > 0 -> { cancel(app, t.id); t.copy(enabled = false, nextTime = 0) }
                        missedAt > 0 -> {
                            // kept as it was: if this catch-up cannot start, the next load tries again
                            due += t to missedAt
                            t
                        }
                        else -> {
                            val n = t.nextTime.takeIf { it > now } ?: nextTime(t, now)
                            armAt(app, t, n)
                            t.copy(nextTime = n)
                        }
                    }
                    missedAt > 0 && missedAt > t.lastRun && now - missedAt <= REPEAT_GRACE -> {
                        // run the missed one once now, and keep the regular schedule armed for the next time
                        due += t to missedAt
                        val n = nextAfterDue(t, now)
                        armAt(app, t, n)
                        // the run itself moves nextTime on to n; until then the missed time is kept so that a
                        // catch-up that failed to start is tried again on the next load
                        t.copy(nextTime = missedAt)
                    }
                    else -> {
                        // nothing missed, or missed so long ago that catching up makes no sense
                        val n = nextTime(t, now)
                        armAt(app, t, n)
                        t.copy(nextTime = n)
                    }
                }
            }
            saveLocked(app, updated)
        }
        due.forEach { (t, at) -> ScheduledRunService.start(app, t.id, at) }
    }

    fun dayOf(t: Long): Int = Calendar.getInstance().apply { timeInMillis = t }.get(Calendar.DAY_OF_WEEK)

    private fun saveLocked(ctx: Context, l: List<ScheduledTask>) {
        Graph.prefs.scheduledJson = json.encodeToString(ListSerializer(ScheduledTask.serializer()), l)
        tasks.value = l
    }

    fun upsert(ctx: Context, t: ScheduledTask) {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val prev = tasks.value.firstOrNull { it.id == t.id }
            val same = prev != null && prev.repeat == t.repeat && prev.hour == t.hour && prev.minute == t.minute &&
                prev.day == t.day && prev.days == t.days && prev.hours == t.hours
            // a task that was edited keeps its plan only when the time itself didn't change
            var planned = if (same) (t.nextTime.takeIf { it > 0 } ?: prev?.nextTime ?: 0L) else 0L
            if (planned <= now) {
                val anchor = if (same && planned > 0) planned else 0L
                planned = nextTime(t.copy(nextTime = anchor, lastRun = 0), now)
            }
            val saved = if (t.enabled) t.copy(nextTime = planned) else t.copy(nextTime = 0)
            saveLocked(app, tasks.value.filterNot { it.id == t.id } + saved)
            if (saved.enabled) armAt(app, saved, planned) else cancel(app, t.id)
        }
    }

    fun remove(ctx: Context, id: String) {
        synchronized(lock) {
            cancel(ctx, id)
            saveLocked(ctx, tasks.value.filterNot { it.id == id })
        }
    }

    fun nextTime(t: ScheduledTask, from: Long = System.currentTimeMillis()): Long {
        if (t.repeat == "interval") {
            val step = (t.hours.takeIf { it > 0 } ?: 1) * 60L * 60_000L
            // keep the rhythm: after the planned time, or after the last run, never shifted by the app opening
            var at = when {
                t.nextTime > 0 -> t.nextTime
                t.lastRun > 0 -> t.lastRun + step
                else -> from + step
            }
            while (at <= from) at += step
            return at
        }
        val c = Calendar.getInstance().apply { timeInMillis = from; set(Calendar.HOUR_OF_DAY, t.hour); set(Calendar.MINUTE, t.minute); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        val days = if (t.repeat == "weekly") t.daySet() else emptySet()
        while (c.timeInMillis <= from || days.isNotEmpty() && c.get(Calendar.DAY_OF_WEEK) !in days) c.add(Calendar.DAY_OF_YEAR, 1)
        return c.timeInMillis
    }

    /** The latest moment a task should have started at or before [now], or 0 when there was none. */
    private fun lastDue(t: ScheduledTask, now: Long): Long {
        if (t.repeat == "once") return if (t.nextTime in 1..now) t.nextTime else 0L
        if (t.repeat == "interval") {
            val step = (t.hours.takeIf { it > 0 } ?: 1) * 60L * 60_000L
            val base = when {
                t.nextTime > 0 -> t.nextTime
                t.lastRun > 0 -> t.lastRun + step
                else -> return 0L
            }
            if (base > now) return 0L
            return base + ((now - base) / step) * step
        }
        // daily and weekly: a plan still ahead means nothing was missed, and a task saved before plans were kept
        // that never ran has no missed run to catch up either
        if (t.nextTime > now) return 0L
        if (t.nextTime <= 0 && t.lastRun <= 0) return 0L
        val c = Calendar.getInstance().apply { timeInMillis = now; set(Calendar.HOUR_OF_DAY, t.hour); set(Calendar.MINUTE, t.minute); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        if (c.timeInMillis > now) c.add(Calendar.DAY_OF_YEAR, -1)
        if (t.repeat == "weekly") {
            val days = t.daySet()
            if (days.isNotEmpty()) {
                var guard = 0
                while (c.get(Calendar.DAY_OF_WEEK) !in days && guard < 8) { c.add(Calendar.DAY_OF_YEAR, -1); guard++ }
                if (c.get(Calendar.DAY_OF_WEEK) !in days) return 0L
            }
        }
        return c.timeInMillis
    }

    /** The next regular time after the one that was due, keeping an interval aligned to its own rhythm. */
    private fun nextAfterDue(t: ScheduledTask, now: Long): Long {
        if (t.repeat != "interval") return nextTime(t, now)
        val anchor = t.nextTime.takeIf { it in 1..now } ?: return nextTime(t, now)
        return nextTime(t.copy(nextTime = anchor, lastRun = 0), now)
    }

    private fun pending(ctx: Context, id: String, at: Long = 0): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, id.hashCode(),
            Intent(ctx, Receiver::class.java).putExtra("id", id).putExtra("at", at),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** Exact when Android lets this app set exact alarms, otherwise the best the system allows in Doze. */
    private fun armAt(ctx: Context, t: ScheduledTask, at: Long) {
        if (at <= 0) return
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pending(ctx, t.id, at)
        val exact = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
        if (exact && runCatching { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }.isSuccess) return
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
    }

    private fun cancel(ctx: Context, id: String) {
        runCatching { (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(ctx, id)) }
    }

    /**
     * Runs a task now. The phone may have closed the app since: the server is started and waited for (it used to
     * fail at once, with a message nobody was there to see), and a run that didn't work out leaves a notification.
     */
    fun runNow(ctx: Context, t: ScheduledTask) {
        Graph.scope.launch { run(ctx.applicationContext, t) }
    }

    private fun finish(ctx: Context, id: String, status: String) {
        synchronized(lock) {
            saveLocked(ctx, tasks.value.map { if (it.id == id) it.copy(lastStatus = status) else it })
        }
    }

    private fun failed(t: ScheduledTask, msg: String) {
        PhoneBridge.notify(I18n.t("A scheduled task didn't run") + ": " + t.title, msg, 0x7000 + (t.id.hashCode() and 0xfff))
    }

    /**
     * Runs one task: started by its alarm through [ScheduledRunService], by a catch-up in [load], or by [runNow].
     * [at] is the planned time the alarm was set for; an alarm for a run that already happened is ignored.
     */
    suspend fun run(app: Context, t: ScheduledTask, at: Long = 0L) {
        if (!running.add(t.id)) return
        try {
            val cur = tasks.value.firstOrNull { it.id == t.id } ?: return
            // at < 0: an alarm saved before the planned time was kept; at = 0: a manual run, which may start a
            // paused task; at > 0: the planned time it was set for, skipped if that run already happened
            if (at != 0L && !cur.enabled) return
            if (at > 0 && cur.lastRun >= at) return
            execute(app, cur)
        } finally { running.remove(t.id) }
    }

    private suspend fun execute(app: Context, t: ScheduledTask) {
        val started = System.currentTimeMillis()
        val wake = (app.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ocmobile:scheduled")
            .apply { setReferenceCounted(false); acquire(20 * 60_000L) }
        try {
            // the next time first: whatever happens to this run, the task stays on
            val next = if (t.repeat == "once") 0L else nextTime(t, started)
            upsert(app, t.copy(lastRun = started, nextTime = next, enabled = t.enabled && t.repeat != "once",
                lastStatus = if (t.device.isNotBlank()) "Sending…" else "Running…"))
            if (t.device.isNotBlank()) {
                val peer = PairedPhones.peers.value.firstOrNull { it.id == t.device } ?: error("Paired phone not found")
                val r = RemoteTasks.send(peer, t.prompt, directory = t.directory.takeIf { it.isNotBlank() })
                if (r.status == "error") {
                    val msg = r.error.ifBlank { "Couldn't reach " + peer.label.ifBlank { "the phone" } }
                    finish(app, t.id, "Failed: $msg")
                    failed(t, msg)
                } else finish(app, t.id, "Sent to " + peer.label.ifBlank { "the phone" })
                return
            }
            if (!Graph.devices.isRemote && Graph.runtime.state.value !is RuntimeState.Running) {
                val st = Graph.runtime.state.value
                if (st is RuntimeState.NotInstalled || st is RuntimeState.Installing || st is RuntimeState.InstallFailed)
                    error(I18n.t("The OpenCode server isn't set up on this phone"))
                Graph.runtime.startServer()
                withTimeoutOrNull(120_000L) { Graph.runtime.state.first { it is RuntimeState.Running } }
                    ?: error(I18n.t("OpenCode didn't start"))
            }
            val s = Graph.chats.createSession(t.directory)
            val dir = s.directory.takeIf { it.isNotBlank() } ?: t.directory.takeIf { it.isNotBlank() }
            Graph.chats.send(app, s.id, t.prompt, emptyList())
            // wait for the agent to pick the prompt up, then for it to finish. The event stream may miss a fast
            // reply or the start: wherever it is quiet, the session itself is asked once in a while.
            suspend fun doneOnServer(): Boolean = runCatching { Graph.api.messages(s.id, dir, 4) }.getOrNull()
                ?.any { !it.info.isUser && !it.info.isSummary && (it.info.time.completed != null || it.info.error != null) } == true
            var picked = withTimeoutOrNull(90_000L) {
                var ok = false
                while (!ok) {
                    if (Graph.chats.statuses.value[s.id] != null || doneOnServer()) { ok = true; break }
                    delay(2_000)
                }
                true
            } == true
            if (!picked && Graph.chats.statuses.value[s.id] == null) {
                val type = runCatching { Graph.api.statuses(dir)[s.id]?.str("type") }.getOrNull()
                if (!type.isNullOrEmpty() && type != "idle") {
                    Graph.chats.statuses.update { it + (s.id to type) }
                    picked = true
                }
            }
            val busy = picked && Graph.chats.statuses.value[s.id] != null
            val waitDone = if (busy) withTimeoutOrNull(15 * 60_000L) {
                while (Graph.chats.statuses.value[s.id] != null && !doneOnServer()) delay(3_000)
                true
            } == true else true
            if (!waitDone) {
                val why = I18n.t("still running after 15 minutes")
                finish(app, t.id, "Failed: " + why)
                failed(t, why)
                return
            }
            val reply = runCatching { Graph.api.messages(s.id, dir, 20) }.getOrNull()?.lastOrNull { !it.info.isUser && !it.info.isSummary }
            val err = reply?.info?.errorMessage?.takeIf { it.isNotBlank() }
            when {
                err != null -> {
                    finish(app, t.id, "Failed: " + err.take(200))
                    failed(t, err.take(300))
                }
                reply == null -> {
                    val stall = Graph.chats.stalled.value[s.id]
                    val why = stall?.error?.takeIf { it.isNotBlank() } ?: I18n.t("The reply didn't start")
                    finish(app, t.id, "Failed: " + why.take(200))
                    failed(t, why.take(300))
                }
                else -> finish(app, t.id, "Done")
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val msg = e.message ?: I18n.t("Open cl0udly and try again")
            finish(app, t.id, "Failed: " + msg.take(200))
            failed(t, msg)
        } finally { if (wake.isHeld) wake.release() }
    }

    class Receiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val app = ctx.applicationContext
            val id = intent.getStringExtra("id")
            // a task alarm: our own PendingIntent carries the id and no action
            if (id != null && intent.action == null) {
                ScheduledRunService.start(app, id, intent.getLongExtra("at", -1L))
                return
            }
            // the system: alarms are lost on reboot, and a clock or time zone change moves when they should ring
            val action = intent.action ?: return
            if (action in SYSTEM_ACTIONS) Scheduler.load(app)
        }

        companion object {
            private val SYSTEM_ACTIONS = setOf(
                Intent.ACTION_BOOT_COMPLETED,
                "android.intent.action.LOCKED_BOOT_COMPLETED", // i18n-ignore
                Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED,
                "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED", // i18n-ignore
            )
        }
    }
}
