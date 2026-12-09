package com.wodcapture.domain.scoring

import com.wodcapture.domain.catalog.Benchmark
import com.wodcapture.domain.catalog.BenchmarkCatalog
import com.wodcapture.domain.model.ForTime
import com.wodcapture.domain.model.Item
import com.wodcapture.domain.model.Measure
import com.wodcapture.domain.model.MeasureKind
import com.wodcapture.domain.model.Part
import com.wodcapture.domain.model.PartScore
import com.wodcapture.domain.model.RepTarget
import com.wodcapture.domain.model.ResultStatus
import com.wodcapture.domain.model.Score
import com.wodcapture.domain.model.Workout
import com.wodcapture.domain.model.WorkoutResult
import org.junit.jupiter.api.Test
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BenchmarkHistoryTest {
    private val benchmark = Benchmark("fran", "Fran", listOf("Fran classic"), "girl", "for_time", "21-15-9", "", "time")
    private val part = Part(
        id = "part", title = "Fran classic", format = ForTime(capSec = 600),
        body = listOf(
            Item("thrusters", movementId = "thruster", name = "Thruster", measure = Measure(MeasureKind.REPS, 21.0)),
            Item("pullups", movementId = "pull_up", name = "Pull-up", measure = Measure(MeasureKind.REPS, 21.0)),
        ),
    )
    private val workout = Workout(id = "workout", title = "Friday WOD", revision = 2, parts = listOf(part))

    @Test
    fun matchesBenchmarkAliasesAndChoosesFastestCompletedTime() {
        val attempts = BenchmarkHistory.compute(
            listOf(benchmark), listOf(workout),
            listOf(
                result("slow", "workout", seconds = 300, startedAt = 200),
                result("fast", "workout", seconds = 250, startedAt = 100),
                result("capped", "workout", seconds = 200, status = ResultStatus.CAPPED, startedAt = 50),
            ), ZoneOffset.UTC,
        )
        assertEquals(2, attempts.size)
        assertTrue(attempts.single { it.resultId == "fast" }.isPersonalRecord)
        assertFalse(attempts.single { it.resultId == "slow" }.isPersonalRecord)
    }

    @Test
    fun separatesLevelsAndPrescriptionsAndDoesNotInferFromUnmeasuredScores() {
        val scaled = result("scaled", "workout", seconds = 400).copy(level = "Scaled")
        val changedPrescription = workout.copy(
            id = "other",
            parts = listOf(part.copy(id = "other-part", format = ForTime(capSec = 900))),
        )
        val scoreless = result("scoreless", "workout", seconds = 400).copy(score = null)

        val attempts = BenchmarkHistory.compute(
            listOf(benchmark),
            listOf(workout, changedPrescription),
            listOf(scaled, result("rx", "workout", 300), result("other", "other", 350), scoreless),
            ZoneOffset.UTC,
        )
        assertEquals(3, attempts.size)
        assertTrue(attempts.all { it.isPersonalRecord })
    }

    @Test
    fun benchmarkCatalogLoadsTheBundledDefinitions() {
        val fran = BenchmarkCatalog.fromClasspath().single { it.id == "fran" }
        assertEquals("time", fran.score)
        assertTrue(fran.name.isNotBlank())
    }

    private fun result(
        id: String,
        workoutId: String,
        seconds: Int,
        status: ResultStatus = ResultStatus.COMPLETED,
        startedAt: Long = 100,
    ) = WorkoutResult(
        id = id, sessionId = id, workoutId = workoutId, workoutRevision = 2,
        partId = if (workoutId == "other") "other-part" else "part", startedAt = startedAt,
        status = status, score = PartScore(Score.Time(seconds)),
    )
}
