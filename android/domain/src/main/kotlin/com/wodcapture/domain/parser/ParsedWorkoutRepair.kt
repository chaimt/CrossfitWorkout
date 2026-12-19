package com.wodcapture.domain.parser

import com.wodcapture.domain.model.BodyTree
import com.wodcapture.domain.model.Diagnostic
import com.wodcapture.domain.model.Emom
import com.wodcapture.domain.model.Group
import com.wodcapture.domain.model.GroupKind
import com.wodcapture.domain.model.Item
import com.wodcapture.domain.model.MeasureKind
import com.wodcapture.domain.model.Part
import com.wodcapture.domain.model.PartKind
import com.wodcapture.domain.model.Remainder
import com.wodcapture.domain.model.ScoreType
import com.wodcapture.domain.model.StrengthSets
import com.wodcapture.domain.model.Workout

/** Recover prescriptions that older parser replies left in notes or wrapped in an EMOM station. */
object ParsedWorkoutRepair {
    private val caloriePair = Regex("""(?<![\d./])([1-9]\d*)\s*/\s*([1-9]\d*)\s*cal(?:s|ories?)?\b""", RegexOption.IGNORE_CASE)

    fun repair(workout: Workout, diagnostics: List<Diagnostic>): Workout {
        val spans = diagnostics.groupBy({ it.nodeId }, { it.rawSpan })
        return workout.copy(parts = workout.parts.map { part ->
            repairEmom(part).copy(
                body = BodyTree.map(part.body) { node ->
                    if (node is Item) recoverCalories(node, spans[node.id].orEmpty()) else node
                },
            )
        })
    }

    private fun recoverCalories(item: Item, spans: List<String?>): Item {
        val measure = item.measure ?: return item
        if (measure.kind != MeasureKind.CALORIES || measure.value != null || measure.calorieOptions.isNotEmpty()) return item
        val options = (listOf(item.rawText, item.notes) + spans).filterNotNull()
            .flatMap { text -> caloriePair.findAll(text).map { it.groupValues.drop(1).mapNotNull(String::toIntOrNull) }.toList() }
            .filter { it.size == 2 }
            .distinct()
            .singleOrNull() ?: return item
        return item.copy(measure = measure.copy(calorieOptions = options))
    }

    private fun repairEmom(part: Part): Part {
        val emom = part.format as? Emom ?: return part
        val root = part.body.singleOrNull() ?: return part
        val group = root as? Group
        val sequence = group?.takeIf {
            it.kind in setOf(GroupKind.SEQUENCE, GroupKind.ROUNDS) &&
                it.repeat == 1 && it.repScheme.isEmpty() && it.children.isNotEmpty() && it.children.all { child -> child is Item }
        }
        val items = sequence?.children ?: part.body
        val station = emom.stations.singleOrNull()
        val fullWindow = station != null && (station.workSec == null || station.workSec == emom.intervalSec)
        val wholeSequenceStation = fullWindow && sequence != null && station.nodeId == sequence.id
        val item = items.singleOrNull() as? Item
        val interval = emom.intervalSec
        if (item != null && item.sets.isNotEmpty() && item.sets.size == emom.intervalCount &&
            interval != null && interval in 1..3600 && emom.remainder == Remainder.NONE &&
            (emom.stations.isEmpty() || wholeSequenceStation || (fullWindow && station.nodeId == item.id)) &&
            (part.kind == PartKind.STRENGTH || part.scoring.type == ScoreType.LOAD)
        ) {
            return part.copy(
                format = StrengthSets(intervalSec = interval),
                scoring = part.scoring.copy(type = ScoreType.LOAD),
            )
        }
        return if (wholeSequenceStation) part.copy(format = emom.copy(stations = emptyList())) else part
    }
}
