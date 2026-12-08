package com.wodcapture.domain.export

import com.wodcapture.domain.model.ForTime
import com.wodcapture.domain.model.Part
import com.wodcapture.domain.model.PartScore
import com.wodcapture.domain.model.ProgressEvent
import com.wodcapture.domain.model.ResultSource
import com.wodcapture.domain.model.ResultStatus
import com.wodcapture.domain.model.Score
import com.wodcapture.domain.model.Session
import com.wodcapture.domain.model.SessionEntry
import com.wodcapture.domain.model.Workout
import com.wodcapture.domain.model.WorkoutResult
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertContains
import kotlin.test.assertEquals

class SessionMarkdownTest {
    private val start = Instant.parse("2026-12-08T23:58:00Z").epochSecond
    private val result = WorkoutResult(
        id = "result", sessionId = "run", workoutId = "workout", workoutRevision = 1, partId = "metcon",
        startedAt = start + 180, status = ResultStatus.COMPLETED, elapsedSec = 247,
        score = PartScore(Score.Time(247)), events = listOf(ProgressEvent(0, "rd", 95000)),
    )

    @Test
    fun watchExportUsesSessionOrderAndKeepsOutcomesWithoutDetails() {
        val summary = Session(
            id = "run", planId = "plan", planRevision = 3, startedAt = start, endedAt = start + 475,
            elapsedSec = 475, activeSec = 247, hrAvg = 151, hrMax = 172, calories = 91, fit = "off",
            entries = listOf(
                SessionEntry("warmup", null, ResultStatus.SKIPPED),
                SessionEntry("metcon", "result", ResultStatus.COMPLETED),
                SessionEntry("cooldown", "missing", ResultStatus.INTERRUPTED),
            ),
        )
        val workout = Workout(id = "workout", title = "Fran", parts = listOf(
            Part("warmup", title = "Warm-up", format = ForTime()),
            Part("metcon", label = "A", title = "Fran", format = ForTime()),
        ))

        val markdown = SessionMarkdown.export(
            workout.title, null, workout.id, summary.id, listOf(result), workout, ZoneOffset.UTC, summary,
        )
        assertContains(markdown, "date: 2026-12-08")
        assertContains(markdown, "- Elapsed: 7:55")
        assertContains(markdown, "- HR avg: 151 · HR max: 172")
        assertContains(markdown, "- Calories: 91 kcal")
        assertEquals(
            listOf("## 1. Warm-up (skipped)", "## 2. A Fran (completed)", "## 3. Part (interrupted)"),
            markdown.lineSequence().filter { it.startsWith("## ") }.toList(),
        )
        assertContains(markdown, "- Score: 4:07")
        assertContains(markdown, "- round 1 @ 1:35")
        assertContains(markdown, "- Result details unavailable")
    }

    @Test
    fun manualExportWorksWithoutASummaryOrWorkoutRevision() {
        val manual = result.copy(source = ResultSource.MANUAL, score = PartScore(Score.Reps(42), manual = true))
        val title = "Fran: אימון"
        val markdown = SessionMarkdown.export(title, null, "workout", "run", listOf(manual), zone = ZoneOffset.UTC)

        assertContains(markdown, "# Fran: אימון — 2026-12-09")
        assertContains(markdown, "source: manual")
        assertContains(markdown, "- Score: 42 reps (manual)")
        assertEquals("2026-12-09-fran.md", SessionMarkdown.fileName(title, manual.startedAt, ZoneOffset.UTC))
    }
}
