package app.ocmobile.ui.screens

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.animation.core.tween
import app.ocmobile.ui.theme.Mo

import app.ocmobile.ui.theme.screenBackdrop
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.data.PairedPhones
import app.ocmobile.data.ScheduledTask
import app.ocmobile.data.Scheduler
import app.ocmobile.data.daySet
import app.ocmobile.ui.Nav
import app.ocmobile.ui.components.sheetCard
import app.ocmobile.ui.components.EmptyState
import app.ocmobile.ui.components.OcSheet
import app.ocmobile.ui.components.OcSwitch
import app.ocmobile.ui.components.OcTextField
import app.ocmobile.ui.components.Pill
import app.ocmobile.ui.components.Segmented
import app.ocmobile.ui.components.SmallButton
import app.ocmobile.ui.components.TopBar
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.components.tap
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The Scheduled tasks tab: a prompt at a set time creates a new session, here or on a paired phone. */
@Composable
fun ScheduledScreen(nav: Nav, onMenu: () -> Unit) {
    val c = Oc.c
    val ctx = LocalContext.current
    val tasks by Scheduler.tasks.collectAsState()
    var edit by remember { mutableStateOf<ScheduledTask?>(null) }
    var creating by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()) }

    Box(Modifier.fillMaxSize().screenBackdrop("ScheduledScreen1")) {
        Column(Modifier.fillMaxSize()) {
            TopBar("Scheduled tasks", left = { app.ocmobile.ui.components.MenuBtn(onMenu) })
            if (!exactAllowed(ctx)) Box(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).sheetCard()
                    .tap {
                        runCatching {
                            ctx.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, android.net.Uri.parse("package:" + ctx.packageName)))
                        }
                    }.padding(14.dp),
            ) { Txt("Tasks may start a few minutes late. Allow exact alarms so they ring on time.", size = 13.sp, color = c.textDim) }
            if (tasks.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    EmptyState(Ic.Clock2, "No scheduled tasks yet", "Run a prompt on a schedule, like a daily summary of your project.")
                }
            } else LazyColumn(contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 120.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(tasks, key = { it.id }) { t -> Box(Modifier.animateItem(fadeInSpec = tween(Mo.SMALL, easing = Mo.Out), placementSpec = tween(Mo.MEDIUM, easing = Mo.Out), fadeOutSpec = tween(Mo.TAP, easing = Mo.Out))) {
                    Row(
                        Modifier.fillMaxWidth().sheetCard()
                            .tap(scale = 0.985f) { edit = t }.padding(20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Txt(t.title, size = 19.sp, maxLines = 1)
                            Spacer(Modifier.height(4.dp))
                            Txt(describe(t), raw = true, size = 15.sp, color = c.textDim)
                            val next = if (t.enabled) fmt.format(Date(Scheduler.nextTime(t))) else null
                            val status = t.lastStatus
                            if (next != null || status.isNotBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Txt(
                                    listOfNotNull(next?.let { "next $it" }, status.takeIf { it.isNotBlank() }).joinToString(" · "),
                                    size = 13.sp,
                                    color = if (status.startsWith("Failed")) c.danger else c.textDim,
                                    maxLines = 2,
                                )
                            }
                        }
                        OcSwitch(t.enabled) { Scheduler.upsert(ctx, t.copy(enabled = it)) }
                    }
                }}
            }
            Txt("A task runs on this phone by default, or on a paired phone chosen in the task. If it can't run, a notification says so.", Modifier.padding(horizontal = 24.dp).padding(bottom = 100.dp), size = 13.sp, color = c.textDim)
        }
        Row(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 24.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Pill("Ask AI", { askAi(null) }, filled = false, icon = Ic.Sparkle)
            Pill("New task", { creating = true }, icon = Ic.Plus)
        }
    }
    if (creating) TaskSheet(null) { creating = false }
    edit?.let { t -> TaskSheet(t) { edit = null } }
}

private fun describe(t: ScheduledTask): String {
    val repeat = when (t.repeat) {
        "daily" -> app.ocmobile.data.I18n.t("every day")
        "weekly" -> {
            val ds = t.daySet().sortedBy { (it + 5) % 7 }
            if (ds.isEmpty()) app.ocmobile.data.I18n.t("every week")
            else app.ocmobile.data.I18n.t("every week") + " · " + ds.joinToString(", ") { dayName(it, true) }
        }
        "interval" -> {
            val h = t.hours.takeIf { it > 0 } ?: 1
            if (h == 1) "every hour" else "every $h hours"
        }
        else -> app.ocmobile.data.I18n.t("once")
    }
    val whenPart = if (t.repeat == "interval") repeat else "%02d:%02d, %s".format(t.hour, t.minute, repeat)
    val where = if (t.device.isBlank()) "" else {
        val p = PairedPhones.peers.value.firstOrNull { it.id == t.device }
        " · " + (p?.label?.ifBlank { p.codename } ?: t.device.take(8))
    }
    return whenPart + where
}

/** Opens a new chat with the agent to design a task together: the agent creates or updates it with the scheduling tools. */
private fun askAi(task: ScheduledTask?) {
    val text = if (task == null)
        "I want to schedule a task. Ask me what it should do and when, work out with me how it will run at the scheduled time, then create it with the scheduling tool (read the scheduled-tasks skill first)."
    else
        "I want to change my scheduled task \"${task.title}\": ${task.prompt} (%02d:%02d, %s). Ask me what to change, work out the details with me, then update it with the scheduling tool (read the scheduled-tasks skill first)."
            .format(task.hour, task.minute, task.repeat)
    app.ocmobile.data.ShareInbox.pending.value = app.ocmobile.data.ShareInbox.Shared(text, emptyList())
    Graph.chats.openRequest.value = "route:home"
}

@Composable
private fun TaskSheet(task: ScheduledTask?, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val peers by PairedPhones.peers.collectAsState()
    var title by remember { mutableStateOf(task?.title ?: "") }
    var prompt by remember { mutableStateOf(task?.prompt ?: "") }
    var hour by remember { mutableStateOf((task?.hour ?: 9).toString()) }
    var minute by remember { mutableStateOf((task?.minute ?: 0).toString().padStart(2, '0')) }
    var repeat by remember { mutableStateOf(task?.repeat ?: "daily") }
    var hours by remember { mutableStateOf((task?.hours?.takeIf { it > 0 } ?: 2).toString()) }
    var days by remember { mutableStateOf(task?.daySet()?.ifEmpty { setOf(Scheduler.dayOf(System.currentTimeMillis())) } ?: setOf(Scheduler.dayOf(System.currentTimeMillis()))) }
    var device by remember { mutableStateOf(task?.device ?: "") }

    OcSheet(onDismiss, if (task == null) "New task" else "Edit task", skipHalf = false) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OcTextField(title, { title = it }, placeholder = "Name")
            OcTextField(prompt, { prompt = it }, placeholder = "What should OpenCode do?", singleLine = false, minLines = 3)

            // where it runs
            Txt("Run on", size = 15.sp, color = Oc.c.textDim)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DeviceChip("This phone", device.isEmpty()) { device = "" }
                peers.forEach { p -> DeviceChip(p.label.ifBlank { p.codename }, device == p.id) { device = p.id } }
            }
            if (device.isNotBlank()) Txt("At the set time this phone sends the prompt to that phone; both need to be reachable.", size = 13.sp, color = Oc.c.textDim)

            Segmented(listOf("once" to "Once", "daily" to "Daily", "weekly" to "Weekly", "interval" to "Interval"), repeat, { repeat = it }, Modifier.fillMaxWidth())
            if (repeat == "interval") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Txt("Every", size = 17.sp)
                    OcTextField(hours, { hours = it.filter(Char::isDigit).take(3) }, Modifier.width(76.dp))
                    Txt("hours", size = 17.sp)
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Txt("Time", Modifier.weight(1f), size = 17.sp)
                    OcTextField(hour, { hour = it.filter(Char::isDigit).take(2) }, Modifier.width(70.dp))
                    Txt(" : ", size = 20.sp)
                    OcTextField(minute, { minute = it.filter(Char::isDigit).take(2) }, Modifier.width(70.dp))
                }
            }
            androidx.compose.animation.AnimatedVisibility(
                repeat == "weekly",
                enter = androidx.compose.animation.fadeIn(tween(Mo.SMALL, easing = Mo.Out)) + androidx.compose.animation.expandVertically(tween(Mo.SMALL, easing = Mo.Out)),
                exit = androidx.compose.animation.fadeOut(tween(Mo.TAP, easing = Mo.Out)) + androidx.compose.animation.shrinkVertically(tween(Mo.SMALL, easing = Mo.Out)),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    weekDays().forEach { d ->
                        val sel = d in days
                        val bg by androidx.compose.animation.animateColorAsState(if (sel) Oc.c.text else androidx.compose.ui.graphics.Color.Transparent, tween(Mo.SMALL, easing = Mo.Out), label = "day")
                        Box(
                            Modifier.size(42.dp).clip(Oc.pill).background(bg).border(1.dp, if (sel) Oc.c.text else Oc.c.border, Oc.pill)
                                .tap { days = if (sel) (days - d).ifEmpty { setOf(d) } else days + d }
                                .semantics { selected = sel; contentDescription = dayName(d, false) },
                            contentAlignment = Alignment.Center,
                        ) { Txt(dayName(d, true), size = 14.sp, color = if (sel) Oc.c.bg else Oc.c.text, raw = true, maxLines = 1) }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                if (task != null) {
                    SmallButton("Delete", { Scheduler.remove(ctx, task.id); onDismiss() }, danger = true)
                    SmallButton("Run now", { Scheduler.runNow(ctx, task); onDismiss() })
                    SmallButton("Ask AI", { askAi(task); onDismiss() })
                }
                SmallButton("Save", {
                    if (prompt.isBlank()) return@SmallButton
                    val ordered = weekDays().filter { it in days }
                    val h = (hours.toIntOrNull() ?: 2).coerceIn(1, 24 * 30)
                    val dev = device.takeIf { id -> peers.any { it.id == id } } ?: ""
                    Scheduler.upsert(ctx, ScheduledTask(
                        task?.id ?: java.util.UUID.randomUUID().toString().take(8), title.ifBlank { prompt.take(30) }, prompt.trim(),
                        task?.directory ?: (if (Graph.devices.isRemote) Graph.prefs.currentDir else app.ocmobile.data.CHAT_DIR),
                        (hour.toIntOrNull() ?: 9).coerceIn(0, 23), (minute.toIntOrNull() ?: 0).coerceIn(0, 59), repeat,
                        // what editing doesn't change: the folder of a project's task was lost, and a paused one started again
                        enabled = task?.enabled != false || repeat != task.repeat, lastRun = task?.lastRun ?: 0,
                        day = if (repeat == "weekly") ordered.firstOrNull() ?: Scheduler.dayOf(System.currentTimeMillis()) else 0,
                        days = if (repeat == "weekly" && ordered.size > 1) ordered.joinToString(",") else "",
                        hours = if (repeat == "interval") h else 0,
                        device = dev, lastStatus = task?.lastStatus.orEmpty(),
                    ))
                    onDismiss()
                }, filled = true)
            }
        }
    }
}

@Composable
private fun DeviceChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val c = Oc.c
    Box(
        Modifier.clip(Oc.pill).background(if (selected) c.text else c.surfaceHigh)
            .tap(scale = 0.97f, onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp)
            .semantics { this.selected = selected },
    ) { Txt(text, size = 14.sp, color = if (selected) c.bg else c.text, maxLines = 1) }
}

/** Days of the week as in [java.util.Calendar], from the one the week starts with here. */
private fun weekDays(): List<Int> = java.util.Calendar.getInstance().firstDayOfWeek.let { f -> List(7) { (f - 1 + it) % 7 + 1 } }

/** Android 12+ lets the user refuse exact alarms; before that they are always allowed. */
private fun exactAllowed(ctx: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
    val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return true
    return runCatching { am.canScheduleExactAlarms() }.getOrDefault(true)
}

private fun dayName(d: Int, short: Boolean): String = java.time.DayOfWeek.of((d + 5) % 7 + 1).getDisplayName(
    if (short) java.time.format.TextStyle.SHORT_STANDALONE else java.time.format.TextStyle.FULL_STANDALONE, java.util.Locale.forLanguageTag(app.ocmobile.data.I18n.code),
)
