package com.chaya.app.diagnostics

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.chaya.app.platform.EngineSets
import com.chaya.app.ui.components.HeaderButton
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.ScreenHeader
import com.chaya.app.ui.components.headingSemantics
import com.chaya.app.ui.components.politeLiveRegion
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.PageMargin
import kotlinx.coroutines.launch

/**
 * Lists crash reports (2.1) above the on-device event log (2.3), each with
 * share/delete. Reached from the Downloads top bar — a real-user surface,
 * not a hidden debug menu.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(onNavigateBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as com.chaya.app.ChayaApplication
    val eventLog = remember(context) { app.eventLog }
    val engineStatus by remember(context) { app.engineSets.status }.collectAsState()
    var lines by remember { mutableStateOf(listOf<String>()) }
    var crashes by remember { mutableStateOf(listOf<CrashReport>()) }
    var insights by remember { mutableStateOf<Insights?>(null) }
    // Opt-in and off by default: aggregation runs only while the section is
    // expanded, so steady-state cost is zero when the user never looks.
    var showInsights by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(eventLog) {
        lines = eventLog.snapshot().map { formatLine(it) }
        crashes = CrashReporter.listReports(context)
    }

    LaunchedEffect(eventLog, showInsights) {
        insights = if (showInsights) Insights.compute(eventLog.snapshot()) else null
    }

    Scaffold(
        topBar = {
            ScreenHeader("Diagnostics", onBack = onNavigateBack) {
                HeaderButton(ChayaIcons.Share, "Share log", onClick = {
                    scope.launch {
                        val text = eventLog.exportText().ifBlank { "No events recorded yet." }
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Chaya diagnostics log")
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(intent, "Share diagnostics"))
                        }.onFailure {
                            snackbarHostState.showSnackbar("No app can share this log")
                        }
                    }
                })
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        DiagnosticsContent(
            crashes = crashes,
            engineStatus = engineStatus,
            showInsights = showInsights,
            insights = insights,
            lines = lines,
            onShareCrash = { report ->
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Chaya crash report")
                    putExtra(Intent.EXTRA_TEXT, report.toText())
                }
                runCatching {
                    context.startActivity(Intent.createChooser(intent, "Share crash report"))
                }.onFailure {
                    scope.launch { snackbarHostState.showSnackbar("No app can share this report") }
                }
            },
            onDeleteCrash = { report ->
                CrashReporter.deleteReport(context, report.fileName)
                crashes = CrashReporter.listReports(context)
            },
            onUpdatesChange = { on ->
                app.appScope.launch {
                    app.engineSets.setUpdatesOn(on)
                    if (on) runCatching { app.engineUpdater.updateIfDue() }
                }
            },
            onToggleInsights = { showInsights = !showInsights },
            modifier = Modifier.padding(padding),
        )
    }
}

/**
 * Stateless diagnostics body rendered as one unified scrollable [LazyColumn] so crash reports,
 * [EngineSection], expanded [InsightsSection], and event log lines never clip or hide each other.
 */
@Composable
internal fun DiagnosticsContent(
    crashes: List<CrashReport>,
    engineStatus: EngineSets.EngineStatus,
    showInsights: Boolean,
    insights: Insights?,
    lines: List<String>,
    onShareCrash: (CrashReport) -> Unit,
    onDeleteCrash: (CrashReport) -> Unit,
    onUpdatesChange: (Boolean) -> Unit,
    onToggleInsights: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = PageMargin, end = PageMargin, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (crashes.isNotEmpty()) {
            item(key = "crash-reports-heading") {
                Text(
                    text = "Crash reports",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.headingSemantics().padding(bottom = 2.dp),
                )
            }
            items(crashes, key = { it.fileName }) { report ->
                CrashRow(
                    report = report,
                    onShare = { onShareCrash(report) },
                    onDelete = { onDeleteCrash(report) },
                )
            }
            item(key = "crash-reports-spacer") {
                Spacer(Modifier.height(12.dp))
            }
        }
        item(key = "engine-section") {
            EngineSection(
                status = engineStatus,
                onUpdatesChange = onUpdatesChange,
                modifier = Modifier.padding(bottom = 12.dp),
            )
        }
        item(key = "event-log-note") {
            Text(
                text = "Event log — URLs are scrubbed, nothing leaves the phone unless you share it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        item(key = "insights-section") {
            InsightsSection(
                expanded = showInsights,
                insights = insights,
                onToggle = onToggleInsights,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        if (lines.isEmpty()) {
            item(key = "empty-log") {
                Text(
                    text = "No events yet. Browse a page and download something.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(lines) { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

/** One crash report row: exception + device line, share and delete actions. */
@Composable
private fun CrashRow(
    report: CrashReport,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    Column {
        Text(
            text = "${report.exceptionName} · ${report.deviceModel}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            IconButton(onClick = onShare) {
                Icon(imageVector = ChayaIcons.Share, contentDescription = "Share crash report")
            }
            IconButton(onClick = onDelete) {
                Icon(imageVector = ChayaIcons.Delete, contentDescription = "Delete crash report")
            }
        }
    }
}

/** Collapsed-by-default aggregates; expanding computes from the live snapshot. */
@Composable
internal fun InsightsSection(
    expanded: Boolean,
    insights: Insights?,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = MinTouchTarget)
                .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                .clickable(role = Role.Button, onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (expanded) "Insights (hide)" else "Insights (show)",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
        if (expanded) {
            Spacer(Modifier.height(8.dp))
            val data = insights
            if (data == null) {
                Text(
                    text = "Computing…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.politeLiveRegion(),
                )
            } else {
                val rate = data.successRate
                Text(
                    text = if (rate == null) "No finished downloads yet."
                    else "Success rate: ${(rate * 100).toInt()}% (${data.completed} of ${data.completed + data.failed})",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                if (data.detectedPerDomain.isEmpty()) {
                    Text(
                        text = "No media detected yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    data.detectedPerDomain.take(5).forEach { (domain, count) ->
                        Text(
                            text = "$domain: $count",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                data.failuresByKind.forEach { (kind, count) ->
                    Text(
                        text = "$kind failures: $count",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Single-line rendering shared by the list; exportText owns the share format. */
private fun formatLine(event: ChayaEvent): String = when (event) {
    is ChayaEvent.MediaDetected ->
        "detected ${event.mimeType ?: "unknown-type"} via ${event.source}: ${event.url}"
    is ChayaEvent.DownloadStateChanged -> "task ${event.taskId}: ${event.from} -> ${event.to}"
    is ChayaEvent.DownloadFailed ->
        "task ${event.taskId} failed (${event.errorKind}, retryable=${event.retryable})"
    is ChayaEvent.PageLoaded -> "page: ${event.url}"
    is ChayaEvent.CaughtException -> "${event.tag}: ${event.message ?: "no message"}"
}
