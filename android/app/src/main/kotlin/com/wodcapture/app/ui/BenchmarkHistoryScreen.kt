package com.wodcapture.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wodcapture.domain.model.PartScore
import com.wodcapture.domain.scoring.BenchmarkAttempt

@Composable
fun BenchmarkHistoryScreen(vm: AppViewModel, back: () -> Unit, open: (String) -> Unit) {
    val attempts by vm.benchmarkAttempts.collectAsState()
    val groups = attempts.groupBy { it.benchmarkId }
    Column(Modifier.fillMaxSize()) {
        Bar("Benchmark history", back)
        if (attempts.isEmpty()) {
            EmptyState("No benchmark attempts yet", "Save a completed workout titled with a benchmark name, such as Fran or Cindy, to track its scores here.")
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = Gutter, end = Gutter, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                groups.forEach { (_, rows) ->
                    item(key = "title-${rows.first().benchmarkId}") {
                        SectionTitle(rows.first().benchmarkName)
                    }
                    items(rows, key = { it.resultId }) { attempt ->
                        BenchmarkAttemptRow(attempt) { open(attempt.workoutId) }
                    }
                }
            }
        }
    }
}

@Composable
private fun BenchmarkAttemptRow(attempt: BenchmarkAttempt, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(
            Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(attempt.workoutTitle, style = MaterialTheme.typography.titleSmall)
                    if (attempt.isPersonalRecord) {
                        Text("PR", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    }
                }
                Hint("${attempt.date} · ${attempt.variantLabel}")
            }
            Text(
                scoreText(PartScore(attempt.score)),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
