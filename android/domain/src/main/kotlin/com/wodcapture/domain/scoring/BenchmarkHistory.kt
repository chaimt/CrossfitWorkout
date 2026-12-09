package com.wodcapture.domain.scoring

import com.wodcapture.domain.catalog.Benchmark
import com.wodcapture.domain.load.MassMath
import com.wodcapture.domain.model.BodyTree
import com.wodcapture.domain.model.BuildToMax
import com.wodcapture.domain.model.Format
import com.wodcapture.domain.model.Mass
import com.wodcapture.domain.model.MassUnit
import com.wodcapture.domain.model.Score
import com.wodcapture.domain.model.Workout
import com.wodcapture.domain.model.WorkoutResult
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class BenchmarkAttempt(
    val benchmarkId: String,
    val benchmarkName: String,
    val resultId: String,
    val workoutId: String,
    val workoutTitle: String,
    val date: LocalDate,
    val level: String?,
    val prescription: String,
    val variantLabel: String,
    val score: Score,
    val isPersonalRecord: Boolean,
)

/** Groups comparable, completed benchmark attempts and selects the best measured score. */
object BenchmarkHistory {
    fun compute(
        benchmarks: List<Benchmark>,
        workouts: List<Workout>,
        results: List<WorkoutResult>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<BenchmarkAttempt> {
        val workoutById = workouts.groupBy { it.id }
        val attempts = results.mapNotNull { result ->
            if (result.status != com.wodcapture.domain.model.ResultStatus.COMPLETED) return@mapNotNull null
            val workout = workoutById[result.workoutId]?.firstOrNull { it.revision == result.workoutRevision }
                ?: workoutById[result.workoutId]?.maxByOrNull { it.revision }
                ?: return@mapNotNull null
            val part = workout.parts.firstOrNull { it.id == result.partId } ?: return@mapNotNull null
            val benchmark = benchmarks.firstOrNull { definition ->
                (listOf(definition.name) + definition.aliases).any { candidate ->
                    normalize(candidate) == normalize(workout.title) ||
                        normalize(candidate) == normalize(part.title.orEmpty())
                }
            } ?: return@mapNotNull null
            val score = result.score?.score ?: return@mapNotNull null
            if (!measured(score, benchmark.score)) return@mapNotNull null
            val level = result.level ?: part.chosenLevel
            BenchmarkAttempt(
                benchmark.id, benchmark.name, result.id, workout.id, workout.title,
                Instant.ofEpochSecond(result.startedAt).atZone(zone).toLocalDate(), level,
                prescription(part, level), variantLabel(part, level), score, false,
            )
        }
        val bestByVariant = attempts.groupBy { it.benchmarkId to it.prescription }.mapValues { (_, group) ->
            group.minWithOrNull(::compareAttempts)!!
        }
        return attempts.map { attempt ->
            val best = bestByVariant.getValue(attempt.benchmarkId to attempt.prescription)
            attempt.copy(isPersonalRecord = attempt.resultId == best.resultId)
        }.sortedWith(compareByDescending<BenchmarkAttempt> { it.date }.thenBy { it.benchmarkName })
    }

    private fun measured(score: Score, expected: String): Boolean = when (expected) {
        "time" -> score is Score.Time
        "rounds_reps" -> score is Score.RoundsReps
        "rounds" -> score is Score.Reps
        "reps" -> score is Score.Reps
        "calories" -> score is Score.Calories
        "distance" -> score is Score.Distance
        "load" -> when (score) {
            is Score.Load -> score.unit != MassUnit.UNSPECIFIED
            is Score.TotalLoad -> score.unit != MassUnit.UNSPECIFIED
            else -> false
        }
        else -> false
    }

    private fun compareAttempts(a: BenchmarkAttempt, b: BenchmarkAttempt): Int {
        val scoreOrder = when {
            a.score is Score.Time && b.score is Score.Time -> a.score.seconds.compareTo(b.score.seconds)
            a.score is Score.RoundsReps && b.score is Score.RoundsReps -> {
                val rounds = b.score.rounds.compareTo(a.score.rounds)
                if (rounds != 0) rounds else b.score.extraReps.compareTo(a.score.extraReps)
            }
            a.score is Score.Reps && b.score is Score.Reps -> b.score.count.compareTo(a.score.count)
            a.score is Score.Calories && b.score is Score.Calories -> b.score.count.compareTo(a.score.count)
            a.score is Score.Distance && b.score is Score.Distance -> b.score.value.compareTo(a.score.value)
            a.score is Score.Load && b.score is Score.Load ->
                MassMath.toKgPhysical(Mass(b.score.value, b.score.unit))
                    .compareTo(MassMath.toKgPhysical(Mass(a.score.value, a.score.unit)))
            a.score is Score.TotalLoad && b.score is Score.TotalLoad ->
                MassMath.toKgPhysical(Mass(b.score.value, b.score.unit))
                    .compareTo(MassMath.toKgPhysical(Mass(a.score.value, a.score.unit)))
            else -> 0
        }
        return if (scoreOrder != 0) scoreOrder else a.date.compareTo(b.date)
    }

    private fun prescription(part: com.wodcapture.domain.model.Part, level: String?): String = buildString {
        append(level.orEmpty().lowercase())
        append('|').append(format(part.format))
        append("|score:${part.scoring.type}:${part.scoring.aggregation}:${part.scoring.countingRule}:${part.scoring.ruleVersion}")
        BodyTree.flatten(part.body).forEach { node ->
            append('|')
            when (node) {
                is com.wodcapture.domain.model.Item -> {
                    append(normalize(node.movementId ?: node.name))
                    append(':').append(node.measure).append(':').append(node.load)
                    node.sets.forEach { set ->
                        append(':').append(set.reps.value).append('-').append(set.reps.upTo)
                        append('@').append(set.load ?: node.load).append('/').append(set.restSec)
                    }
                }
                is com.wodcapture.domain.model.Group -> append("group:${node.kind}:${node.repeat}:${node.repScheme}")
                is com.wodcapture.domain.model.Rest -> append("rest:${node.sec}:${node.inClock}:${node.betweenOnly}")
            }
        }
    }

    private fun format(format: Format): String = when (format) {
        is com.wodcapture.domain.model.ForTime -> "time:${format.capSec}:${format.eachRoundForTime}"
        is com.wodcapture.domain.model.Amrap -> "amrap:${format.durationSec}"
        is com.wodcapture.domain.model.Emom -> "emom:${format.intervalSec}:${format.intervalCount}:${format.stations}"
        is com.wodcapture.domain.model.Tabata -> "tabata:${format.workSec}:${format.restSec}:${format.rounds}"
        is com.wodcapture.domain.model.Intervals -> "intervals:${format.rounds}:${format.workSec}:${format.restSec}:${format.inner}"
        is BuildToMax -> "build:${format.repsPerSet}"
        else -> format::class.simpleName.orEmpty()
    }

    private fun variantLabel(part: com.wodcapture.domain.model.Part, level: String?): String {
        val movements = BodyTree.items(part.body).joinToString(", ") { it.displayName ?: it.name }
        return listOfNotNull(level ?: "Rx", formatLabel(part.format), movements.takeIf { it.isNotBlank() })
            .joinToString(" · ")
    }

    private fun formatLabel(format: Format): String = when (format) {
        is com.wodcapture.domain.model.ForTime -> "For time" + (format.capSec?.let { " · cap ${it / 60}:${(it % 60).toString().padStart(2, '0')}" } ?: "")
        is com.wodcapture.domain.model.Amrap -> "AMRAP" + (format.durationSec?.let { " ${it / 60}:${(it % 60).toString().padStart(2, '0')}" } ?: "")
        is com.wodcapture.domain.model.Emom -> "EMOM"
        is com.wodcapture.domain.model.Tabata -> "Tabata"
        is com.wodcapture.domain.model.Intervals -> "Intervals"
        is BuildToMax -> "Build to max"
        else -> format::class.simpleName.orEmpty()
    }

    private fun normalize(value: String): String = value.lowercase().filter(Char::isLetterOrDigit)
}
