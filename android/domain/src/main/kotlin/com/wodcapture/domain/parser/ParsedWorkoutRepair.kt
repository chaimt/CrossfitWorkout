package com.wodcapture.domain.parser

import com.wodcapture.domain.model.BodyTree
import com.wodcapture.domain.model.Diagnostic
import com.wodcapture.domain.model.Emom
import com.wodcapture.domain.model.Format
import com.wodcapture.domain.model.Group
import com.wodcapture.domain.model.GroupKind
import com.wodcapture.domain.model.Item
import com.wodcapture.domain.model.MeasureKind
import com.wodcapture.domain.model.Part
import com.wodcapture.domain.model.Workout

/** Recover prescriptions that older parser replies left in notes or wrapped in an EMOM station. */
object ParsedWorkoutRepair {
    private val caloriePair = Regex("""(?<![\d./])([1-9]\d*)\s*/\s*([1-9]\d*)\s*cal(?:s|ories?)?\b""", RegexOption.IGNORE_CASE)

    fun repair(workout: Workout, diagnostics: List<Diagnostic>): Workout {
        val spans = diagnostics.groupBy({ it.nodeId }, { it.rawSpan })
        return workout.copy(parts = workout.parts.map { part ->
            part.copy(
                format = fullBodyTimer(part),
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

    private fun fullBodyTimer(part: Part): Format {
        val emom = part.format as? Emom ?: return part.format
        val station = emom.stations.singleOrNull() ?: return emom
        val group = part.body.singleOrNull() as? Group ?: return emom
        if (station.nodeId != group.id || (station.workSec != null && station.workSec != emom.intervalSec)) return emom
        val isWholeSequence = group.kind in setOf(GroupKind.SEQUENCE, GroupKind.ROUNDS) &&
            group.repeat == 1 && group.repScheme.isEmpty() && group.children.isNotEmpty() && group.children.all { it is Item }
        return if (isWholeSequence) emom.copy(stations = emptyList()) else emom
    }
}
