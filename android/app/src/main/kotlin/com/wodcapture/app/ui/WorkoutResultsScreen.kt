package com.wodcapture.app.ui

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wodcapture.domain.export.SessionMarkdown
import com.wodcapture.domain.load.MassMath
import com.wodcapture.domain.model.BodyTree
import com.wodcapture.domain.model.Mass
import com.wodcapture.domain.model.Part
import com.wodcapture.domain.model.Workout
import com.wodcapture.domain.model.WorkoutResult
import com.wodcapture.domain.review.TimeText
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
fun WorkoutResultsScreen(vm: AppViewModel, workoutId: String, back: () -> Unit) {
    val revisions by remember(vm, workoutId) { vm.observeWorkoutRevisions(workoutId) }.collectAsState(initial = emptyMap())
    val runs by vm.runs.collectAsState()
    val history = runs[workoutId].orEmpty()
    val workout = revisions.maxByOrNull { it.key }?.value
    var exportingSessionId by rememberSaveable(workoutId) { mutableStateOf<String?>(null) }
    val saveMarkdown = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val sessionId = exportingSessionId
        exportingSessionId = null
        if (uri != null && sessionId != null) vm.exportRunMarkdown(workoutId, sessionId, uri)
    }

    Column(Modifier.fillMaxSize()) {
        Bar("Results", back)
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = Gutter, end = Gutter, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { Text(workout?.title?.ifBlank { "Workout" } ?: "Workout", style = MaterialTheme.typography.titleLarge) }
            if (history.isEmpty()) item { EmptyState("No results yet", "Results appear here after a watch run syncs or a score is logged.") }
            items(history, key = { it.id }) { run ->
                RunResults(run, revisions, onDelete = { vm.deleteResult(it) }, onExport = {
                    if (exportingSessionId == null) {
                        val title = revisions[run.results.firstOrNull()?.workoutRevision]?.title ?: workout?.title.orEmpty()
                        val filename = SessionMarkdown.fileName(title, run.startedAt)
                        exportingSessionId = run.id
                        try {
                            saveMarkdown.launch(filename)
                        } catch (_: ActivityNotFoundException) {
                            exportingSessionId = null
                            vm.message.value = "No file picker available to save Markdown"
                        }
                    }
                })
            }
        }
    }
}

@Composable
private fun RunResults(
    run: WorkoutRun,
    revisions: Map<Int, Workout>,
    onDelete: (String) -> Unit,
    onExport: () -> Unit,
) {
    val summary = run.summary
    val planRevision = summary?.planRevision ?: run.results.firstOrNull()?.planRevision
    val workout = revisions[run.results.firstOrNull()?.workoutRevision]
    val resultsById = run.results.associateBy { it.id }
    val entries = summary?.entries.orEmpty()
    val listedResultIds = entries.mapNotNull { it.resultId }.toSet()

    Panel {
        val date = runCatching { runDate.format(Instant.ofEpochSecond(run.startedAt).atZone(ZoneId.systemDefault())) }.getOrNull()
        Text(date ?: "Run", style = MaterialTheme.typography.titleMedium)
        Hint(listOfNotNull(if (run.fromWatch) "Watch run" else "Manual entry", planRevision?.let { "Plan revision $it" }).joinToString(" · "))
        if (summary != null) {
            ResultMetrics(null, summary.elapsedSec, summary.hrAvg, summary.hrMax, summary.calories)
        }
        TextButton(onClick = onExport) { Text("Export Markdown") }
        entries.forEachIndexed { index, entry ->
            val result = resultsById[entry.resultId]
            val part = workout?.parts?.firstOrNull { it.id == entry.partId }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            if (result != null) {
                RunPartResult(result, partName(part, index), part, onDelete)
            } else {
                Text("${partName(part, index)} · ${entry.status.displayName()}", style = MaterialTheme.typography.titleSmall)
                if (entry.resultId != null) Hint("Result details unavailable")
            }
        }
        run.results.forEachIndexed { index, result ->
            if (result.id !in listedResultIds) {
                val part = revisions[result.workoutRevision]?.parts?.firstOrNull { it.id == result.partId }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                RunPartResult(result, partName(part, index), part, onDelete)
            }
        }
    }
}

@Composable
private fun RunPartResult(result: WorkoutResult, title: String, part: Part?, onDelete: (String) -> Unit) {
    PartResultDetails(result, title, part)
    TextButton(onClick = { onDelete(result.id) }) { Text("Delete") }
}

@Composable
internal fun PartResultDetails(result: WorkoutResult, title: String, part: Part? = null) {
    val status = result.status.displayName()
    Text("$title · $status${if (result.score?.manual == true) " · Manual score" else ""}", style = MaterialTheme.typography.titleSmall)
    Text(result.scorePendingType?.let { "Score pending ($it)" } ?: scoreText(result.score), style = MaterialTheme.typography.headlineSmall)
    ResultMetrics(result.level, result.elapsedSec, result.hrAvg, result.hrMax, result.calories)
    result.sets.forEach { set ->
        val reps = if (set.targetReps == null) "${set.actualReps ?: "–"} reps" else "${set.actualReps ?: "–"}/${set.targetReps} reps"
        val load = set.load?.let { " @ ${observedLoad(it, set.implementCount)}" }.orEmpty()
        Hint("Set ${set.index + 1} · $reps$load · ${set.status.wire}")
    }
    val movements = part?.let { BodyTree.items(it.body).associateBy { item -> item.id } }.orEmpty()
    result.loads.forEach { load ->
        val item = movements[load.nodeId]
        Hint("${item?.displayName ?: item?.name ?: "Actual load"} · ${observedLoad(load.load, load.implementCount)}")
    }
    if (result.events.isNotEmpty()) {
        var showLaps by remember(result.id) { mutableStateOf(false) }
        TextButton(onClick = { showLaps = !showLaps }) { Text(if (showLaps) "Hide lap times" else "Show lap times") }
        if (showLaps) result.events.forEach { event ->
            val label = when (event.kind) {
                "rd" -> "Round lap"
                "mv" -> "Movement lap"
                "fin" -> "Finish"
                "cap" -> "Time cap"
                "undo" -> "Undo"
                else -> event.kind
            }
            Hint("${TimeText.format((event.atMs / 1000).toInt())} · $label")
        }
    }
}

@Composable
private fun ResultMetrics(level: String?, elapsedSec: Int?, hrAvg: Int?, hrMax: Int?, calories: Int?) {
    val metrics = listOfNotNull(
        level, elapsedSec?.let { "Elapsed ${TimeText.format(it)}" },
        hrAvg?.let { "Avg HR $it" }, hrMax?.let { "Max HR $it" }, calories?.let { "$it kcal" },
    )
    if (metrics.isNotEmpty()) Hint(metrics.joinToString(" · "))
}

private fun observedLoad(load: Mass, count: Int): String =
    (if (count > 1) "$count × " else "") + MassMath.formatMass(load)

private val runDate = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
