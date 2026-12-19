package com.wodcapture.domain.plan

import com.wodcapture.domain.Fixtures
import com.wodcapture.domain.TestSupport
import com.wodcapture.domain.fid
import com.wodcapture.domain.model.AbsoluteLoad
import com.wodcapture.domain.model.Amrap
import com.wodcapture.domain.model.BodyTree
import com.wodcapture.domain.model.BuildToMax
import com.wodcapture.domain.model.Emom
import com.wodcapture.domain.model.Fallback
import com.wodcapture.domain.model.FallbackTimer
import com.wodcapture.domain.model.ForTime
import com.wodcapture.domain.model.Group
import com.wodcapture.domain.model.Item
import com.wodcapture.domain.model.Mass
import com.wodcapture.domain.model.MassUnit
import com.wodcapture.domain.model.Measure
import com.wodcapture.domain.model.MeasureKind
import com.wodcapture.domain.model.Part
import com.wodcapture.domain.model.RepTarget
import com.wodcapture.domain.model.Rest
import com.wodcapture.domain.model.Station
import com.wodcapture.domain.model.StrengthSet
import com.wodcapture.domain.model.Tabata
import com.wodcapture.domain.model.Workout
import com.wodcapture.domain.protocol.EnvelopeCodec
import com.wodcapture.domain.protocol.WatchPlanCodec
import com.wodcapture.domain.review.ReviewActions
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** REQ-DM14 plan compiler; cross-checked key-for-key against shared/fixtures/wire/valid/plan.put.json. */
class PlanCompilerTest {
    private val compiler = PlanCompiler(TestSupport.catalog)

    private fun success(r: CompileResult) = assertIs<CompileResult.Success>(r, (r as? CompileResult.Failure)?.errors.toString())

    @Test
    fun invalidTimerReferencesAreBlockedBeforeCompilation() {
        val base = Fixtures.h10.expected
        val original = base.parts.first()
        val item = BodyTree.items(original.body).first()
        val rest = Rest(fid(99, 2, 1), sec = 60)
        val restOnly = Group(fid(99, 2, 2), children = listOf(rest))
        val invalid = listOf(
            original.copy(format = Tabata(blocks = listOf(rest.id)), body = listOf(item, rest)) to "invalid_block",
            original.copy(format = Tabata(), body = listOf(item, restOnly)) to "invalid_block",
            original.copy(format = Emom(60, 2, listOf(Station(restOnly.id))), body = listOf(item, restOnly)) to "invalid_station",
        )
        for ((part, code) in invalid) {
            val result = compiler.compile(base.copy(parts = listOf(part)), TestSupport.profile, Fixtures.h10.identity)
            assertTrue(assertIs<CompileResult.Failure>(result).errors.any { it.code == code })
        }
    }

    @Test
    fun reviewedManualTimerPreservesRestsOnBothSidesOfRounds() {
        val base = Fixtures.h10.expected
        val original = base.parts.first()
        val movement = BodyTree.items(original.body).first().copy(name = "Burpee", displayName = null, movementId = null)
        val part = original.copy(format = ForTime(480), body = listOf(
            Rest(fid(99, 2, 1), sec = 60),
            Group(fid(99, 2, 2), repeat = 2, children = listOf(movement)),
            Rest(fid(99, 2, 3), sec = 30, inClock = false),
        ))
        fun compile(p: Part) = compiler.compile(base.copy(parts = listOf(p)), TestSupport.profile, Fixtures.h10.identity)
        assertTrue(assertIs<CompileResult.Failure>(compile(part)).errors.any { it.code == "fallback_required" })
        val manual = success(compile(part.copy(fallback = Fallback(true, FallbackTimer.COUNT_UP)))).plan.p.single()
        assertEquals("manual", manual.mode)
        assertEquals(480, manual.seg!!.single().cap)
        assertEquals("Rest 0:30 (pause clock)", manual.ln.last())
        assertTrue(manual.ln.indexOfFirst { it.startsWith("Rest 1:00") } in 0 until manual.ln.indexOfFirst { "Burpee" in it })
        val countdown = success(compile(part.copy(fallback = Fallback(true, FallbackTimer.COUNT_DOWN)))).plan.p.single()
        assertEquals(480, countdown.seg!!.single().d)
    }

    @Test
    fun expansionLimitCountsNestedStepsBeforeMaterializingThem() {
        val base = Fixtures.h10.expected
        val original = base.parts.first()
        val item = BodyTree.items(original.body).first()
        val nested = (1..3).fold(item as com.wodcapture.domain.model.BodyNode) { child, i ->
            Group(fid(99, 2, i), repeat = 200, children = listOf(child))
        }
        val result = compiler.compile(base.copy(parts = listOf(original.copy(body = listOf(nested)))), TestSupport.profile, Fixtures.h10.identity)
        assertTrue(assertIs<CompileResult.Failure>(result).errors.any { it.code == "over_limit" && "expanded steps" in it.message })
    }

    @Test
    fun buildToMaxWindowIsSentAsAnOptionalWireField() {
        val base = Fixtures.h2.expected
        val part = base.parts.first().copy(format = BuildToMax(windowSec = 900, attemptLimit = 5))
        val built = success(compiler.compile(base.copy(parts = listOf(part)), TestSupport.profile, Fixtures.h2.identity)).plan
        assertEquals(5, built.p.single().att)
        assertEquals(900, built.p.single().win)
        assertEquals(built, WatchPlanCodec.parse(WatchPlanCodec.toJson(built)))
    }

    /** The shared wire fixture's inputs: strength 5x3 @80% (1RM 125 kg) + Fran, male, kg. */
    private fun sharedFixtureWorkout(): Workout {
        val strength = Fixtures.h2.expected.parts[0]
        val sq = strength.body[0] as Item
        val strengthPart = strength.copy(
            id = "30000000-0000-4000-8000-000000000002",
            body = listOf(sq.copy(sets = sq.sets.mapIndexed { i, s -> s.copy(id = "4000000${i + 1}-0000-4000-8000-000000000001") })),
        )
        val fran = Fixtures.h1.expected.parts[0]
        val thruster = BodyTree.items(fran.body)[0]
        val franPart = fran.copy(
            id = "30000000-0000-4000-8000-000000000001",
            body = BodyTree.map(fran.body) { n -> if (n.id == thruster.id) (n as Item).copy(id = "50000000-0000-4000-8000-000000000001") else n },
            levels = fran.levels.map { l -> l.copy(overrides = l.overrides.map { o -> if (o.targetId == thruster.id) o.copy(targetId = "50000000-0000-4000-8000-000000000001") else o }) },
        )
        val w = Fixtures.h1.expected.copy(id = "20000000-0000-4000-8000-000000000001", revision = 3, parts = listOf(strengthPart, franPart))
        return ReviewActions.confirmSplits(w)
    }

    @Test
    fun franAndStrengthMatchTheSharedPlanPutFixture() {
        val expected = TestSupport.sharedJson("fixtures/wire/valid/plan.put.json").getValue("p").jsonObject
        val r = success(compiler.compile(sharedFixtureWorkout(), TestSupport.profile, PlanIdentity("10000000-0000-4000-8000-000000000001", 2)))
        assertEquals(expected, WatchPlanCodec.toJson(r.plan))
        assertEquals(EnvelopeCodec.planPutSize(r.plan), r.encodedBytes)
    }

    @Test
    fun watchPlanIncludesWarmupThenWeightsThenMetconRegardlessOfInputOrder() {
        val base = sharedFixtureWorkout()
        val warmup = Part(
            id = "30000000-0000-4000-8000-000000000003", label = "W",
            kind = com.wodcapture.domain.model.PartKind.WARMUP,
            format = ForTime(capSec = 120),
            body = listOf(Item(id = "50000000-0000-4000-8000-000000000003", name = "Air squat",
                measure = com.wodcapture.domain.model.Measure(com.wodcapture.domain.model.MeasureKind.REPS, 10.0))),
        )
        val shuffled = base.copy(parts = listOf(base.parts[1], base.parts[0], warmup))
        val identity = PlanIdentity("10000000-0000-4000-8000-000000000001", 1)
        val plan = success(compiler.compile(shuffled, TestSupport.profile, identity)).plan
        assertEquals(listOf(warmup.id, base.parts[0].id, base.parts[1].id), plan.p.map { it.id })
        val excluded = shuffled.copy(parts = shuffled.parts.map { if (it.id == warmup.id) it.copy(runOnWatch = false) else it })
        assertEquals(base.parts.map { it.id }, success(compiler.compile(excluded, TestSupport.profile, identity)).plan.p.map { it.id })
    }

    @Test
    fun lbAthleteSeesBoardValuesWithoutConversion() {
        val lbProfile = TestSupport.profile.copy(displayUnit = MassUnit.LB)
        val r = success(compiler.compile(Fixtures.h1.review(Fixtures.h1.expected), lbProfile, Fixtures.h1.identity))
        val part = r.plan.p[0]
        assertEquals("Thruster 95 lb", part.ln[2])
        assertEquals(95.0, part.ld!![0].v)
        assertEquals("lb", r.plan.u)
    }

    @Test
    fun scaledLevelUsesOverrides() {
        val w = Fixtures.h1.review(Fixtures.h1.expected)
        val r = success(compiler.compile(w, TestSupport.profile, Fixtures.h1.identity, CompileOptions(levels = mapOf(w.parts[0].id to "Scaled"))))
        val part = r.plan.p[0]
        assertEquals("Scaled", part.lv)
        assertEquals("Thruster 29 kg", part.ln[2])
        assertEquals("Jumping pull-up", part.ln[3])
    }

    @Test
    fun overBudgetPlansAreRejectedWithAReason() {
        val r = compiler.compile(Fixtures.h2.review(Fixtures.h2.expected), TestSupport.profile, Fixtures.h2.identity, CompileOptions(messageBudget = 500))
        val f = assertIs<CompileResult.Failure>(r)
        assertEquals("plan_too_large", f.errors.single().code)
        assertTrue(f.errors.single().message.contains("bytes"))
    }

    @Test
    fun tooManyPartsAndSetsAreRejected() {
        val p = Fixtures.h10.expected.parts[0]
        val seven = Fixtures.h10.expected.copy(parts = (1..7).map { i -> p.copy(id = "f9900000-0000-4000-8000-00000000000$i") })
        val f = assertIs<CompileResult.Failure>(compiler.compile(seven, TestSupport.profile, Fixtures.h10.identity))
        assertTrue(f.errors.any { it.code == "too_many_parts" })
        val strength = Fixtures.h2.expected.parts[0]
        val sq = strength.body[0] as Item
        val many = strength.copy(body = listOf(sq.copy(sets = (1..31).map { StrengthSet("f9800000-0000-4000-8000-%012d".format(it), RepTarget(1)) })))
        val f2 = assertIs<CompileResult.Failure>(compiler.compile(Fixtures.h2.expected.copy(parts = listOf(many)), TestSupport.profile, Fixtures.h2.identity))
        assertTrue(f2.errors.any { it.code == "too_many_sets" })
    }

    @Test
    fun explicitlyDisabledWarmupsAreNotSentToTheWatch() {
        val warm = Fixtures.h10.expected.parts[0].copy(id = "f9700000-0000-4000-8000-000000000001", kind = com.wodcapture.domain.model.PartKind.WARMUP, runOnWatch = false)
        val w = Fixtures.h10.expected.copy(parts = listOf(warm) + Fixtures.h10.expected.parts)
        val r = success(compiler.compile(w, TestSupport.profile, Fixtures.h10.identity))
        assertEquals(1, r.plan.p.size)
    }

    @Test
    fun longMovementNamesShortenViaCatalogNeverTruncate() {
        val part: Part = Fixtures.h4.review(Fixtures.h4.expected).parts[0]
        val r = success(compiler.compile(Fixtures.h4.expected.copy(parts = listOf(part)), TestSupport.profile, Fixtures.h4.identity))
        assertTrue(r.plan.p[0].ln.all { it.length <= WatchLimits.LINE })
        assertTrue(r.plan.p[0].mv!!.contains("3 LBO DB +3/rd"))
    }

    @Test
    fun forTimeWithoutCapOmitsCapScore() {
        val w = Fixtures.h1.review(Fixtures.h1.expected)
        val noCap = w.copy(parts = listOf(w.parts[0].copy(format = ForTime())))
        val part = success(compiler.compile(noCap, TestSupport.profile, Fixtures.h1.identity)).plan.p[0]
        assertEquals(null, part.sc.cap)
        assertEquals(null, part.seg!![0].cap)
    }

    @Test
    fun dumbbellHangPowerCleanAndJerkFitsWatchLineInExistingDrafts() {
        val name = "Dumbbell hang power clean and jerk"
        val movementId = "dumbbell_hang_power_clean_and_jerk"
        assertEquals(movementId, TestSupport.catalog.lookup("DB hang power clean and jerk")?.id)

        for (id in listOf(null, movementId)) {
            val item = Item(
                id = fid(99, 2, 1),
                movementId = id,
                name = name,
                measure = Measure(MeasureKind.REPS, 10.0),
                load = AbsoluteLoad(Mass(17.5, MassUnit.KG)),
            )
            val part = Part(id = fid(99, 1, 1), format = Amrap(900), body = listOf(item))
            val workout = Fixtures.h10.expected.copy(parts = listOf(part))
            val compiled = success(compiler.compile(workout, TestSupport.profile, Fixtures.h10.identity)).plan.p.single()
            val line = "10 DB hang power C&J 17.5 kg"
            assertEquals(listOf(line), compiled.mv)
            assertTrue(line in compiled.ln)
            assertEquals("DB hang power C&J", compiled.ld!!.single().nm)
            assertEquals(17.5, compiled.ld.single().v)
        }
    }

    @Test
    fun perSideSuffixRendersAfterMovementName() {
        val base = sharedFixtureWorkout()
        val sideItem = Item(
            id = "50000000-0000-4000-8000-000000000007",
            movementId = "cossack_squat",
            name = "Cossack squat",
            measure = com.wodcapture.domain.model.Measure(com.wodcapture.domain.model.MeasureKind.REPS, 8.0),
            side = com.wodcapture.domain.model.Side.EACH,
        )
        val tempoItem = Item(
            id = "50000000-0000-4000-8000-000000000008",
            movementId = "goblet_squat",
            name = "Goblet squat",
            measure = com.wodcapture.domain.model.Measure(com.wodcapture.domain.model.MeasureKind.REPS, 10.0),
            modifiers = listOf("tempo"),
        )
        val warmup = Part(
            id = "30000000-0000-4000-8000-000000000007", label = "W",
            kind = com.wodcapture.domain.model.PartKind.WARMUP,
            format = ForTime(capSec = 120),
            body = listOf(sideItem, tempoItem),
        )
        val w = base.copy(parts = listOf(warmup))
        val lines = success(compiler.compile(w, TestSupport.profile, Fixtures.h1.identity)).plan.p[0].ln
        assertTrue(lines.any { it == "8 Cossack squat /side" }, lines.toString())
        assertTrue(lines.any { it == "10 tempo Goblet squat" }, lines.toString())
    }
}
