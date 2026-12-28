package app.ocmobile.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.data.LogDoctor
import app.ocmobile.ui.components.OcSheet
import app.ocmobile.ui.components.OcTextField
import app.ocmobile.ui.components.SmallButton
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.theme.Oc
import kotlinx.coroutines.launch

@Composable
fun LogDoctorSheet(onDismiss: () -> Unit) {
    val c = Oc.c
    val st by LogDoctor.state.collectAsState()
    val auto by LogDoctor.auto.collectAsState()
    val scope = rememberCoroutineScope()
    var autoOn by remember { mutableStateOf(Graph.prefs.logAutoIssue) }
    var repo by remember { mutableStateOf(Graph.prefs.logIssueRepo) }
    var token by remember { mutableStateOf(Graph.prefs.logIssueToken) }
    OcSheet(onDismiss, "Log doctor", skipHalf = false) {
        Column(
            Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Txt("Cl0udly reads the last crash and WARP/egress failures, asks the current model for a possible cause and fix, and opens a GitHub issue with everything attached.", size = 16.sp, color = c.textDim, lineHeight = 22.sp)
            if (auto.isNotBlank()) Txt(auto, size = 14.sp, color = c.textDim, lineHeight = 20.sp, raw = true)
            when (val s = st) {
                is LogDoctor.State.Idle -> {}
                is LogDoctor.State.Working -> Txt(s.step, size = 15.sp, color = c.textDim, raw = true)
                is LogDoctor.State.Done -> {
                    Txt(s.title, size = 18.sp, color = c.text, weight = FontWeight.Medium, raw = true)
                    Txt("Possible cause", size = 14.sp, color = c.textDim)
                    Txt(s.cause.ifBlank { "—" }, size = 15.sp, color = c.text, lineHeight = 21.sp, raw = true)
                    if (s.fix.isNotBlank()) {
                        Txt("Possible fix", size = 14.sp, color = c.textDim)
                        Txt(s.fix, size = 15.sp, color = c.text, lineHeight = 21.sp, raw = true)
                    }
                    Txt(s.url, size = 14.sp, color = c.accent, family = FontFamily.Monospace, raw = true)
                }
                is LogDoctor.State.Failed -> Txt(s.message, size = 15.sp, color = c.danger, lineHeight = 21.sp, raw = true)
            }
            SmallButton(if (autoOn) "Auto report: on" else "Auto report: off", {
                autoOn = !autoOn
                Graph.prefs.logAutoIssue = autoOn
            })
            Txt("Repository for issues", size = 14.sp, color = c.textDim)
            OcTextField(repo, { repo = it }, placeholder = "owner/repo", mono = true)
            Txt("GitHub token (optional; without it the app uses the GitHub sign-in)", size = 14.sp, color = c.textDim)
            OcTextField(token, { token = it }, placeholder = "github_pat_…", password = true, mono = true)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SmallButton("Save", {
                    Graph.prefs.logIssueRepo = repo.trim()
                    Graph.prefs.logIssueToken = token.trim()
                })
                SmallButton("Analyze & report", {
                    if (st !is LogDoctor.State.Working) scope.launch { LogDoctor.analyzeAndSend() }
                }, filled = true)
            }
        }
    }
}
