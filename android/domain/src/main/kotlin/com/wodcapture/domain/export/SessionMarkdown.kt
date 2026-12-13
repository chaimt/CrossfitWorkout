package com.wodcapture.domain.export

import com.wodcapture.domain.load.MassMath
import com.wodcapture.domain.model.BodyNode
import com.wodcapture.domain.model.BodyTree
import com.wodcapture.domain.model.DistanceUnit
import com.wodcapture.domain.model.ForTime
import com.wodcapture.domain.model.Format
import com.wodcapture.domain.model.Group
import com.wodcapture.domain.model.GroupKind
import com.wodcapture.domain.model.Item
import com.wodcapture.domain.model.Length
import com.wodcapture.domain.model.Mass
import com.wodcapture.domain.model.MassUnit
import com.wodcapture.domain.model.Measure
import com.wodcapture.domain.model.MeasureKind
import com.wodcapture.domain.model.Part
import com.wodcapture.domain.model.Rest
import com.wodcapture.domain.model.Score
import com.wodcapture.domain.model.Session
import com.wodcapture.domain.model.SessionEntry
import com.wodcapture.domain.model.Side
import com.wodcapture.domain.model.Workout
import com.wodcapture.domain.model.WorkoutResult
import com.wodcapture.domain.plan.DisplayText
import com.wodcapture.domain.review.LoadText
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneId

/** One recorded run as a Markdown document (REQ-AL08). */
object SessionMarkdown {

    /** Renders the recorded part outcomes and any available results of one session. */
    fun export(
        workoutTitle: String,
        workoutDate: String?,
        workoutId: String,
        sessionId: String,
        results: List<WorkoutResult>,
        workout: Workout? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        summary: Session? = null,
    ): String {
        val ordered = results.sortedBy { it.startedAt }
        val title = workoutTitle.ifBlank { "Workout" }
        val startedAt = summary?.startedAt ?: ordered.firstOrNull()?.startedAt
        val date = startedAt?.let { localDate(it, zone) } ?: workoutDate ?: "undated"
        val entries = summary?.entries.orEmpty()
        val resultsById = ordered.associateBy { it.id }
        val listedIds = entries.mapNotNull { it.resultId }.toSet()
        val outcomes = entries + ordered.filterNot { it.id in listedIds }.map { SessionEntry(it.partId, it.id, it.status) }
        val partsById = workout?.parts.orEmpty().associateBy { it.id }
        val sb = StringBuilder()
        sb.appendLine("---")
        sb.appendLine("title: ${JsonPrimitive(title)}")
        sb.appendLine("date: $date")
        sb.appendLine("workout: ${JsonPrimitive(title)}")
        sb.appendLine("workout_id: $workoutId")
        sb.appendLine("session_id: $sessionId")
        sb.appendLine("tags: [wod, crossfit]")
        val sources = (listOfNotNull("watch".takeIf { summary != null }) + ordered.map { it.source.name.lowercase() })
            .distinct().joinToString(", ")
        if (sources.isNotBlank()) sb.appendLine("source: $sources")
        sb.appendLine("---")
        sb.appendLine()
        sb.appendLine("# ${title.lineSequence().joinToString(" ")} — $date")
        sb.appendLine()
        sb.appendLine("- Session: `$sessionId` · Workout: `$workoutId`")
        if (startedAt != null) sb.appendLine("- Started: ${dateTime(startedAt, zone)}")
        val planRevision = summary?.planRevision ?: ordered.firstOrNull()?.planRevision
        if (planRevision != null) sb.appendLine("- Plan revision: $planRevision")
        val byStatus = outcomes.groupingBy { (resultsById[it.resultId]?.status ?: it.status).wire }.eachCount()
        if (byStatus.isNotEmpty()) {
            sb.appendLine("- Parts: ${outcomes.size} (" + byStatus.entries.joinToString(", ") { "${it.value} ${it.key}" } + ")")
        }
        val soleResult = ordered.singleOrNull()
        val elapsed = summary?.elapsedSec ?: soleResult?.elapsedSec
        if (elapsed != null) sb.appendLine("- Elapsed: ${DisplayText.clock(elapsed)}")
        val hrAvg = summary?.hrAvg ?: soleResult?.hrAvg
        val hrMax = summary?.hrMax ?: soleResult?.hrMax
        val heartRate = listOfNotNull(hrAvg?.let { "HR avg: $it" }, hrMax?.let { "HR max: $it" })
        if (heartRate.isNotEmpty()) sb.appendLine("- ${heartRate.joinToString(" · ")}")
        val kcal = summary?.calories ?: soleResult?.calories
        if (kcal != null) sb.appendLine("- Calories: $kcal kcal")
        outcomes.forEachIndexed { i, entry ->
            val r = resultsById[entry.resultId]
            val status = (r?.status ?: entry.status).wire
            val part = partsById[entry.partId]
            sb.appendLine()
            sb.appendLine("## ${i + 1}. ${partName(part)} ($status)")
            sb.appendLine()
            sb.appendLine("- Status: $status")
            if (r == null) {
                if (entry.resultId != null) sb.appendLine("- Result details unavailable")
                return@forEachIndexed
            }
            sb.appendLine("- Score: ${score(r)}${if (r.score?.manual == true) " (manual)" else ""}")
            if (r.level != null) sb.appendLine("- Level: ${r.level}")
            val meta = listOfNotNull(
                r.elapsedSec?.let { "elapsed ${DisplayText.clock(it)}" },
                r.activeSec?.let { "active ${DisplayText.clock(it)}" },
                r.workSec?.let { "score time ${DisplayText.clock(it)}" },
                r.hrAvg?.let { "HR $it/${r.hrMax ?: "--"}" },
                r.calories?.let { "$it kcal" },
                r.fit?.let { "recording $it" },
                r.device?.let { "device $it" },
            )
            if (meta.isNotEmpty()) sb.appendLine("- " + meta.joinToString(" · "))
            if (r.scorePendingType != null) sb.appendLine("- Score pending (${r.scorePendingType}): complete it in the app")
            if (r.notes != null) sb.appendLine("- Notes: ${r.notes}")
            if (part != null) {
                sb.appendLine("- Prescription: ${prescription(part)}")
                bodyLines(part).forEach { sb.appendLine(it) }
            }
            if (r.sets.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("### Sets")
                sb.appendLine()
                sb.appendLine("| # | Target | Actual | Load | Status | Time |")
                sb.appendLine("|---|--------|--------|------|--------|------|")
                r.sets.forEach { s ->
                    val load = s.load?.let { observedLoad(it, s.implementCount) } ?: "--"
                    val time = s.atMs?.let { DisplayText.clock((it / 1000).toInt()) } ?: "--"
                    sb.appendLine("| ${s.index + 1} | ${s.targetReps ?: "--"} | ${s.actualReps ?: "--"} | ${cell(load)} | ${s.status.wire} | $time |")
                }
            }
            if (r.events.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("### Splits")
                sb.appendLine()
                r.events.forEach { e ->
                    sb.appendLine("- ${eventKind(e.kind)} ${e.index + 1} @ ${DisplayText.clock((e.atMs / 1000).toInt())}")
                }
            }
            if (r.loads.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("### Loads")
                sb.appendLine()
                val movements = part?.let { BodyTree.items(it.body).associateBy(Item::id) }.orEmpty()
                r.loads.forEach { l ->
                    val item = movements[l.nodeId]
                    sb.appendLine("- ${item?.displayName ?: item?.name ?: l.nodeId}: ${observedLoad(l.load, l.implementCount)}")
                }
            }
            if (r.timerEdits.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("### Timer edits")
                sb.appendLine()
                r.timerEdits.entries.sortedBy { it.key }.forEach { (k, v) -> sb.appendLine("- $k: $v") }
            }
        }
        sb.appendLine()
        return sb.toString()
    }

    /** Suggested file name for the document: `2026-11-30-fran.md`. */
    fun fileName(workoutTitle: String, startedAtSec: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val date = localDate(startedAtSec, zone)
        val slug = workoutTitle.lowercase().replace(Regex("[^a-z0-9]+"), "-").take(100).trim('-').ifBlank { "session" }
        return "$date-$slug.md"
    }

    private fun localDate(sec: Long, zone: ZoneId): String =
        Instant.ofEpochSecond(sec).atZone(zone).toLocalDate().toString()

    private fun dateTime(sec: Long, zone: ZoneId): String {
        val z = Instant.ofEpochSecond(sec).atZone(zone)
        return "${z.toLocalDate()} ${z.toLocalTime().toString().take(5)} (${zone.id})"
    }

    private fun partName(part: Part?): String =
        part?.let { "${it.label} ${it.title.orEmpty()}".lineSequence().joinToString(" ").trim() }
            ?.takeIf { it.isNotBlank() } ?: "Part"

    private fun prescription(part: Part): String {
        val items = BodyTree.items(part.body)
        val head = formatName(part.format)
        val names = items.take(3).joinToString(", ") { it.displayName ?: it.name } +
            if (items.size > 3) " +${items.size - 3}" else ""
        return if (names.isBlank()) head else "$head · $names"
    }

    private fun bodyLines(part: Part): List<String> {
        val out = mutableListOf<String>()
        fun visit(nodes: List<BodyNode>, depth: Int) {
            nodes.forEach { n ->
                val pad = "  ".repeat(depth)
                when (n) {
                    is Item -> out += "$pad- ${cell(itemLine(n))}"
                    is Group -> {
                        out += "$pad- ${cell(groupLine(n))}"
                        visit(n.children, depth + 1)
                    }
                    is Rest -> out += "$pad- Rest ${DisplayText.clock(n.sec)}${if (!n.inClock) " (off clock)" else ""}"
                }
            }
        }
        visit(part.body, 0)
        return out
    }

    private fun itemLine(i: Item): String {
        val qty = measureText(i.measure)
        val load = LoadText.format(i.load).takeIf { it.isNotBlank() }?.let { " @ $it" }.orEmpty()
        val side = if (i.side == Side.EACH) " /side" else ""
        val height = (i.height ?: i.target)?.let { " ${lengthText(it)}" }.orEmpty()
        val prog = i.progression?.let { " +${it.repsPerRound}/rd" }.orEmpty()
        val mods = if (i.modifiers.isNotEmpty()) " (${i.modifiers.joinToString(", ")})" else ""
        val name = i.displayName ?: i.name
        return "$qty$name$side$load$height$prog$mods".trim()
    }

    private fun groupLine(g: Group): String {
        val scheme = if (g.repScheme.isNotEmpty()) " ${DisplayText.scheme(g.repScheme)}" else ""
        return when (g.kind) {
            GroupKind.ROUNDS -> "${g.repeat} rounds$scheme${g.label?.let { " ($it)" }.orEmpty()}:"
            GroupKind.SEQUENCE -> "Then${g.label?.let { " ($it)" }.orEmpty()}:"
            GroupKind.COMPLEX -> "Complex${g.label?.let { " ($it)" }.orEmpty()}:"
            GroupKind.SUPERSET -> "Superset${g.label?.let { " ($it)" }.orEmpty()}:"
        }
    }

    private fun measureText(m: Measure?): String = when (m?.kind) {
        MeasureKind.REPS -> "${MassMath.format(m.value ?: 0.0)} "
        MeasureKind.CALORIES -> DisplayText.calories(m)?.let { "$it " }.orEmpty()
        MeasureKind.DISTANCE -> "${MassMath.format(m.value ?: 0.0)} ${m.unit?.wire ?: ""} "
        MeasureKind.DURATION -> "${DisplayText.clock(m.value?.toInt() ?: 0)} "
        MeasureKind.MAX -> "Max "
        MeasureKind.REP_SCHEME, null -> ""
    }

    private fun lengthText(l: Length): String = "${MassMath.format(l.value)} ${l.unit.wire}"

    private fun formatName(f: Format): String = when (f) {
        is ForTime -> "For time" + (f.capSec?.let { " · cap ${DisplayText.clock(it)}" }.orEmpty())
        is com.wodcapture.domain.model.Amrap -> "AMRAP" + (f.durationSec?.let { " ${DisplayText.clock(it)}" }.orEmpty())
        is com.wodcapture.domain.model.Emom -> "EMOM" + (f.intervalCount?.let { " $it" }.orEmpty())
        is com.wodcapture.domain.model.Tabata -> "Tabata ${f.rounds} × ${f.workSec}/${f.restSec}"
        is com.wodcapture.domain.model.Intervals -> "Intervals" + (f.rounds?.let { " $it" }.orEmpty())
        is com.wodcapture.domain.model.MaxEffort -> "Max ${f.measure}"
        is com.wodcapture.domain.model.BuildToMax -> "Build to max"
        is com.wodcapture.domain.model.StrengthSets -> "Strength sets"
        is com.wodcapture.domain.model.CustomSegments -> "Custom"
        com.wodcapture.domain.model.NotForTime -> "For quality"
        else -> "Workout"
    }

    internal fun score(r: WorkoutResult): String {
        r.scorePendingType?.let { return "pending ($it)" }
        return when (val v = r.score?.score) {
            null -> "--"
            is Score.Time -> DisplayText.clock(v.seconds)
            is Score.RoundsReps -> "${v.rounds} + ${v.extraReps}"
            is Score.Reps -> "${v.count} reps"
            is Score.Load -> "${MassMath.format(v.value)} ${unitLabel(v.unit)}"
            is Score.TotalLoad -> "${MassMath.format(v.value)} ${unitLabel(v.unit)}"
            is Score.Volume -> "${MassMath.format(v.value)} ${unitLabel(v.massUnit)}"
            is Score.Calories -> "${v.count} cal"
            is Score.Distance -> "${MassMath.format(v.value)} ${distanceLabel(v.unit)}"
            is Score.Points -> MassMath.format(v.value)
            is Score.MinutesReps -> "${v.completedIntervals} min + ${v.extraReps}"
            is Score.Completion -> if (v.completed) "done" else "not done"
            is Score.Text -> v.text
            Score.None -> "--"
        }
    }

    private fun unitLabel(u: MassUnit): String = when (u) {
        MassUnit.KG -> "kg"
        MassUnit.LB -> "lb"
        MassUnit.POOD -> "pood"
        MassUnit.UNSPECIFIED -> ""
    }.trim()

    private fun distanceLabel(u: DistanceUnit): String = u.wire

    private fun eventKind(k: String): String = when (k) {
        "rd" -> "round"
        "mv" -> "movement"
        "fin" -> "finish"
        "cap" -> "cap"
        "undo" -> "undo"
        else -> k
    }

    private fun cell(s: String): String = s.replace('|', '/').replace('\n', ' ')

    private fun observedLoad(load: Mass, count: Int): String =
        (if (count > 1) "$count × " else "") + MassMath.formatMass(load)
}
