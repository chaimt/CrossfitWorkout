package com.wodcapture.domain.parser

import com.wodcapture.domain.DomainJson
import com.wodcapture.domain.Fixtures
import com.wodcapture.domain.IdSource
import com.wodcapture.domain.TestSupport
import com.wodcapture.domain.fid
import com.wodcapture.domain.eval.EvalHarness
import com.wodcapture.domain.isWireUuid
import com.wodcapture.domain.model.BodyTree
import com.wodcapture.domain.model.Emom
import com.wodcapture.domain.model.Intervals
import com.wodcapture.domain.model.Item
import com.wodcapture.domain.model.Part
import com.wodcapture.domain.model.PartKind
import com.wodcapture.domain.model.ParseResult
import com.wodcapture.domain.model.PercentOfMax
import com.wodcapture.domain.model.RepTarget
import com.wodcapture.domain.model.Station
import com.wodcapture.domain.model.StrengthSet
import com.wodcapture.domain.model.StrengthSets
import com.wodcapture.domain.model.SourceKind
import com.wodcapture.domain.plan.CompileResult
import com.wodcapture.domain.plan.PlanCompiler
import com.wodcapture.domain.plan.WatchPart
import com.wodcapture.domain.protocol.WatchPlanCodec
import com.wodcapture.domain.validation.WorkoutValidator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** REQ-AX02–AX04 with a mocked HTTP layer; REQ-AX12 harness; REQ-AX18 job lifecycle. */
class CloudLlmParserTest {
    @Test
    fun cancellationDuringSuccessfulHttpRequestDiscardsOutput() {
        var cancelled = false
        val response = ok(modelOutput())
        val http = Scripted({ cancelled = true; response })
        val outcome = parser(http).parse(ParseInput(text = "AMRAP 10")) { cancelled }
        assertEquals(ParseError.Cancelled, assertIs<ParseOutcome.Failure>(outcome).error)
    }

    @Test
    fun consentRevokedDuringRetryBackoffPreventsAnotherRequest() {
        var allowed = true
        val http = Scripted({ HttpResponse(429, emptyMap(), "{}") })
        val parser = CloudLlmParser(config, TestSupport.catalog, http, IdSource.sequential("b0000000"), { allowed = false })
        val outcome = parser.parse(ParseInput(text = "AMRAP 10")) { !allowed }
        assertEquals(ParseError.Cancelled, assertIs<ParseOutcome.Failure>(outcome).error)
        assertEquals(1, http.requests.size)
    }

    private val config = CloudParserConfig(apiKey = "sk-test-not-real")
    private val sleeps = mutableListOf<Long>()

    private class Scripted(vararg responses: () -> HttpResponse) : HttpTransport {
        val queue = ArrayDeque(responses.toList())
        val requests = mutableListOf<HttpRequest>()
        override fun execute(request: HttpRequest): HttpResponse { requests += request; return queue.removeFirst()() }
    }

    private fun parser(http: HttpTransport) = CloudLlmParser(config, TestSupport.catalog, http, IdSource.sequential("b0000000"), { sleeps += it })

    /** A Messages API response whose text block is the model's JSON. */
    private fun ok(result: String, stop: String = "end_turn") = HttpResponse(
        200, emptyMap(),
        """{"id":"msg_1","type":"message","role":"assistant","stop_reason":"$stop","content":[{"type":"thinking","thinking":""},{"type":"text","text":${JsonPrimitive(result)}}],"usage":{"input_tokens":5000,"output_tokens":900,"cache_read_input_tokens":4000}}""",
    )

    /** What a model returns: the H3 expectation with short local ids instead of UUIDs. */
    private fun modelOutput(): String {
        val w = Fixtures.h3.expected
        var text = DomainJson.encodeParseResult(ParseResult(w))
        val ids = Regex("f03\\d0000-0000-4000-8000-\\d{12}").findAll(text).map { it.value }.distinct().toList()
        ids.forEachIndexed { i, id -> text = text.replace(id, "n$i") }
        return text
    }

    @Test
    fun settingsOfferTheFourClaudeModelsDefaultFirst() {
        assertEquals(listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5", "claude-fable-5-2"), CloudParserConfig.MODELS)
        assertEquals(CloudParserConfig.DEFAULT_MODEL, CloudParserConfig.MODELS.first())
    }

    @Test
    fun haikuSendsNoServerSideFallback() {
        val haiku = CloudLlmParser(CloudParserConfig(apiKey = "k", model = "claude-haiku-5-5"), TestSupport.catalog, Scripted())
        assertNull(haiku.buildRequestBody(ParseInput(text = "x"))["fallbacks"])
        assertNull(haiku.headers()["anthropic-beta"])
        assertNotNull(parser(Scripted()).buildRequestBody(ParseInput(text = "x"))["fallbacks"], "Opus keeps the fallback")
    }

    @Test
    fun hugeRetryAfterIsCapped() {
        val http = Scripted({ HttpResponse(429, mapOf("retry-after" to "3600"), "{}") }, { ok(modelOutput()) })
        assertIs<ParseOutcome.Success>(parser(http).parse(ParseInput(text = "x")))
        assertEquals(listOf(CloudParserConfig.MAX_BACKOFF_MS), sleeps)
    }

    @Test
    fun costIsPricedForTheSelectedModel() {
        assertTrue(CostEstimator.typicalParseUsd(1, "claude-haiku-5-5") < CostEstimator.typicalParseUsd(1, "claude-opus-5-5"))
        assertTrue(CostEstimator.typicalParseUsd(1, "claude-fable-5-2") > CostEstimator.typicalParseUsd(1, "claude-opus-5-5"))
        assertEquals(CostEstimator.typicalParseUsd(1), CostEstimator.typicalParseUsd(1, "unknown-model"))
        // Cache writes cost more than plain input; reads cost less.
        assertEquals(5.0, CostEstimator.usd(ParseUsage(0, 0, 0, 1_000_000)), 1e-9)
        assertEquals(0.2, CostEstimator.usd(ParseUsage(0, 0, 1_000_000, 0)), 1e-9)
    }

    @Test
    fun requestFollowsTheMessagesApiContract() {
        val img = ImageInput(byteArrayOf(1, 2, 3))
        val body = parser(Scripted()).buildRequestBody(ParseInput(images = listOf(img), hint = "loads are kg"))
        assertEquals("claude-opus-5-5", body["model"]!!.jsonPrimitive.content)
        assertEquals("adaptive", body["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val oc = body["output_config"]!!.jsonObject
        assertEquals("medium", oc["effort"]!!.jsonPrimitive.content)
        assertFalse(oc.containsKey("format"), "the workout schema is too large for a structured-output grammar")
        val system = body["system"]!!.jsonArray[0].jsonObject
        assertTrue(system["text"]!!.jsonPrimitive.content.endsWith(StructuredSchema.promptText() + "\n"), "schema travels in the prompt")
        assertEquals("ephemeral", system["cache_control"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val content = body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        val image = content[0].jsonObject
        assertEquals("image", image["type"]!!.jsonPrimitive.content)
        assertEquals("AQID", image["source"]!!.jsonObject["data"]!!.jsonPrimitive.content)
        assertEquals("image/jpeg", image["source"]!!.jsonObject["media_type"]!!.jsonPrimitive.content)
        assertTrue(content[1].jsonObject["text"]!!.jsonPrimitive.content.contains("loads are kg"))
        assertFalse(body.containsKey("temperature"))
        assertEquals("default", body["fallbacks"]!!.jsonPrimitive.content)
        val h = parser(Scripted()).headers()
        assertEquals("sk-test-not-real", h["x-api-key"])
        assertEquals(CloudParserConfig.FALLBACK_BETA, h["anthropic-beta"])
        assertFalse(config.toString().contains("sk-test"), "the key is never printed")
    }

    @Test
    fun systemPromptIsByteStableAndCarriesTheCatalog() {
        val a = SystemPrompt.build(TestSupport.catalog)
        assertEquals(a, SystemPrompt.build(TestSupport.catalog))
        assertTrue(a.contains("thruster: Thruster | TH, THR, thrusters"))
        assertTrue(a.contains("PU = pull-up or push-up"))
        assertFalse(Regex("20\\d\\d-\\d\\d-\\d\\dT").containsMatchIn(a), "no timestamps")
        val textOnly = parser(Scripted()).buildRequestBody(ParseInput(text = "AMRAP 10"))
        val withImage = parser(Scripted()).buildRequestBody(ParseInput(images = listOf(ImageInput(byteArrayOf(9)))))
        assertEquals(textOnly["system"], withImage["system"], "cached prefix independent of the input")
    }

    @Test
    fun promptSchemaIsRootedAtParseResultAndByteStable() {
        val s = StructuredSchema.forPrompt()
        assertEquals("#/\$defs/ParseResult", s["\$ref"]!!.jsonPrimitive.content)
        val defs = s["\$defs"]!!.jsonObject
        assertTrue(defs.containsKey("Workout") && defs.containsKey("BodyNode"))
        assertFalse(s.toString().contains("\"\$id\""), "file identifiers are dropped")
        assertTrue(defs.getValue("Workout").jsonObject["properties"]!!.jsonObject.containsKey("title"), "a property named title survives")
        assertEquals(StructuredSchema.promptText(), StructuredSchema.forPrompt().toString(), "byte-stable")
    }

    @Test
    fun replyInACodeFenceStillParses() {
        val fenced = "```json\n" + modelOutput() + "\n```"
        assertIs<ParseOutcome.Success>(parser(Scripted({ ok(fenced) })).parse(ParseInput(text = "EMOM 16 ...")))
        val prose = parser(Scripted({ ok("I could not read the board.") })).parse(ParseInput(text = "x"))
        assertIs<ParseError.SchemaInvalid>((prose as ParseOutcome.Failure).error)
    }

    @Test
    fun successNormalisesIdsAndSetsSource() {
        val http = Scripted({ ok(modelOutput()) })
        val o = assertIs<ParseOutcome.Success>(parser(http).parse(ParseInput(text = "EMOM 16 ...")))
        val w = o.result.workout
        assertTrue(isWireUuid(w.id))
        val ids = w.parts.flatMap { BodyTree.allIds(it) } + w.parts.map { it.id }
        assertTrue(ids.all(::isWireUuid))
        val stations = (w.parts[0].format as Emom).stations.mapNotNull { it.nodeId }
        assertTrue(stations.all { s -> BodyTree.find(w.parts[0].body, s) != null }, "references rewritten consistently")
        assertEquals(SourceKind.TEXT, w.source.kind)
        assertEquals(SystemPrompt.VERSION, w.source.promptVersion)
        assertEquals(4000, o.usage!!.cacheReadTokens)
        assertTrue(WorkoutValidator.validate(w).canSend)
        assertEquals(1.0, EvalHarness.compare("H3", Fixtures.h3.expected, w).accuracy)
    }

    @Test
    fun wholeSequenceIntervalsKeepBothCalorieTargetsAndScoreBurpees() {
        val result = parseMetcon(legacy = false)
        val part = result.workout.parts.single()
        val format = assertIs<Intervals>(part.format)
        assertEquals(6, format.rounds)
        assertEquals(240, format.workSec)
        assertEquals(0, format.restSec)
        val row = BodyTree.items(part.body).first()
        assertEquals(listOf(18, 14), row.measure?.calorieOptions)
        assertNull(row.measure?.value)

        val plan = compileMetcon(result)
        assertEquals(listOf("18/14 cal Row", "8 Squat cleans", "Max Burpees"), plan.mv)
        assertEquals("reps", plan.sc.ty)
        assertEquals(true, plan.sc.man)
        assertEquals("sum", plan.sc.agg)
        assertEquals("2 heats, second heat starts 2 minutes later", part.notes)

        val selectedRow = row.copy(measure = row.measure?.copy(value = 14.0))
        val selectedWorkout = result.workout.copy(parts = listOf(part.copy(body = listOf(selectedRow) + part.body.drop(1))))
        assertEquals("14 cal Row", compileMetcon(result.copy(workout = selectedWorkout)).mv?.first())
    }

    @Test
    fun legacyWholeBodyStationAndCaloriePairAreRecoveredFromParsedDraft() {
        val json = metconReply(legacy = true)
        val draft = IdNormalizer(IdSource.sequential()).normalize(DomainJson.decodeParseResult(json))
        val findings = WorkoutValidator.validate(draft.workout).issues
        assertTrue(findings.any { it.code == "invalid_station" })
        assertTrue(findings.any { it.code == "missing_value" })
        val repaired = ParsedWorkoutRepair.repair(draft.workout, draft.diagnostics)
        assertTrue(assertIs<Emom>(repaired.parts.single().format).stations.isEmpty())
        assertEquals(draft.workout.parts.single().body.single().id, repaired.parts.single().body.single().id)
        assertEquals("18/14 cal Row", compileMetcon(draft.copy(workout = repaired)).mv?.first())
        assertEquals("18/14 cal Row", compileMetcon(parseMetcon(legacy = true)).mv?.first())
    }

    @Test
    fun legacyTimedDeadliftsCompileWithIndividualSetsAndManualWeights() {
        val percentages = listOf(70, 75, 80, 80, 80)
        val lift = Item(
            id = fid(99, 2, 1),
            name = "Deficit Deadlift",
            sets = percentages.mapIndexed { i, percent ->
                StrengthSet(fid(99, 3, i + 1), RepTarget(3), PercentOfMax(percent.toDouble()))
            },
        )
        val part = Part(
            id = fid(99, 1, 1),
            kind = PartKind.STRENGTH,
            format = Emom(150, 5, listOf(Station(lift.id))),
            body = listOf(lift),
            notes = "After sets 1–3: 16–20 banded tricep extensions",
        )
        val draft = Fixtures.h2.expected.copy(parts = listOf(part))
        val repaired = ParsedWorkoutRepair.repair(draft, emptyList())
        val repairedPart = repaired.parts.single()
        assertEquals(150, assertIs<StrengthSets>(repairedPart.format).intervalSec)
        assertEquals(part.body, repairedPart.body)
        assertEquals(part.notes, repairedPart.notes)
        val plan = assertIs<CompileResult.Success>(
            PlanCompiler(TestSupport.catalog).compile(repaired, TestSupport.profile, Fixtures.h2.identity),
        ).plan
        val compiled = plan.p.single()
        assertEquals("strength_sets", compiled.mode)
        assertEquals(150, compiled.iv)
        assertEquals("load", compiled.sc.ty)
        assertNull(compiled.seg)
        val sets = assertNotNull(compiled.sets)
        assertEquals(percentages.map { "$it% 1RM: enter load" }, sets.map { it.nt })
        assertTrue(sets.all { it.r == 3 && it.rest == 0 && it.w?.u == "kg" && it.w.v == null })
        assertEquals(plan, WatchPlanCodec.parse(WatchPlanCodec.toJson(plan)))
    }

    private fun compileMetcon(result: ParseResult): WatchPart {
        val workout = result.workout
        assertTrue(WorkoutValidator.validate(workout).canSend)
        val plan = assertIs<CompileResult.Success>(
            PlanCompiler(TestSupport.catalog).compile(workout, TestSupport.profile, Fixtures.h3.identity),
        ).plan.p.single()
        assertEquals(List(6) { "work" to 240 }, plan.seg?.map { it.k to it.d })
        return plan
    }

    private fun parseMetcon(legacy: Boolean): ParseResult = assertIs<ParseOutcome.Success>(
        parser(Scripted({ ok(metconReply(legacy)) })).parse(ParseInput(text = "Every 4 minutes for 24 minutes")),
    ).result

    private fun metconReply(legacy: Boolean): String {
        val format = if (legacy) {
            """{"type":"emom","intervalSec":240,"intervalCount":6,"stations":[{"nodeId":"g1"}]}"""
        } else {
            """{"type":"intervals","rounds":6,"workSec":240,"inner":"max_effort"}"""
        }
        val rowMeasure = if (legacy) """{"kind":"calories"}""" else """{"kind":"calories","calorieOptions":[18,14]}"""
        val movements = """
            [
              {"type":"item","id":"n1","movementId":"row","name":"Row","rawText":"18/14 Calorie Row","measure":$rowMeasure},
              {"type":"item","id":"n2","movementId":"clean","name":"Squat cleans","measure":{"kind":"reps","value":8},"rawText":"8 Squat Cleans 61/43KG"},
              {"type":"item","id":"n3","movementId":"burpee","name":"Burpees","measure":{"kind":"max"}}
            ]
        """
        val body = if (legacy) """[{"type":"group","id":"g1","kind":"sequence","children":$movements}]""" else movements
        return """
            {"workout":{"id":"w1","title":"Metcon","parts":[
              {"id":"p1","format":$format,"body":$body,"scoring":{"type":"reps","aggregation":"sum","manual":true},
               "notes":"2 heats, second heat starts 2 minutes later"}
            ]}}
        """.trimIndent()
    }

    @Test
    fun refusalTruncationAndSchemaErrorsAreSpecificAndNotRetried() {
        val refusal = HttpResponse(200, emptyMap(), """{"stop_reason":"refusal","stop_details":{"type":"refusal","category":"cyber","explanation":"x"},"content":[]}""")
        assertEquals(ParseError.Refusal("cyber", "x"), assertIs<ParseOutcome.Failure>(parser(Scripted({ refusal })).parse(ParseInput(text = "x"))).error)
        assertEquals(ParseError.Truncated, (parser(Scripted({ ok("{\"workout\":", "max_tokens") })).parse(ParseInput(text = "x")) as ParseOutcome.Failure).error)
        assertIs<ParseError.SchemaInvalid>((parser(Scripted({ ok("{\"workout\": 5}") })).parse(ParseInput(text = "x")) as ParseOutcome.Failure).error)
        assertEquals(ParseError.InvalidCredentials, (parser(Scripted({ HttpResponse(401, emptyMap(), "{}") })).parse(ParseInput(text = "x")) as ParseOutcome.Failure).error)
        val badModel = parser(Scripted({ HttpResponse(404, emptyMap(), """{"error":{"type":"not_found_error","message":"model"}}""") })).parse(ParseInput(text = "x"))
        assertEquals(1, (badModel as ParseOutcome.Failure).attempts)
        assertIs<ParseError.Configuration>(badModel.error)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun rateLimitHonoursRetryAfterThenSucceeds() {
        val http = Scripted({ HttpResponse(429, mapOf("retry-after" to "7"), "{}") }, { throw IOException("timeout") }, { ok(modelOutput()) })
        val o = assertIs<ParseOutcome.Success>(parser(http).parse(ParseInput(text = "x")))
        assertEquals(3, o.attempts)
        assertEquals(listOf(7000L, 2000L), sleeps)
    }

    @Test
    fun serverErrorsStopAfterTwoRetries() {
        val http = Scripted({ HttpResponse(529, emptyMap(), "{}") }, { HttpResponse(500, emptyMap(), "{}") }, { HttpResponse(503, emptyMap(), "{}") }, { ok(modelOutput()) })
        val f = assertIs<ParseOutcome.Failure>(parser(http).parse(ParseInput(text = "x")))
        assertEquals(3, f.attempts)
        assertEquals(3, http.requests.size)
        assertIs<ParseError.Server>(f.error)
    }

    @Test
    fun cancellationStopsBeforeTheNextAttempt() {
        var cancelled = false
        val http = Scripted({ cancelled = true; HttpResponse(500, emptyMap(), "{}") }, { ok(modelOutput()) })
        val f = assertIs<ParseOutcome.Failure>(parser(http).parse(ParseInput(text = "x")) { cancelled })
        assertEquals(ParseError.Cancelled, f.error)
        assertEquals(1, http.requests.size)
    }

    @Test
    fun testKeyMapsStatuses() {
        assertEquals(KeyTestResult.Ok, parser(Scripted({ HttpResponse(200, emptyMap(), "{}") })).testKey())
        assertEquals(KeyTestResult.InvalidKey, parser(Scripted({ HttpResponse(401, emptyMap(), "{}") })).testKey())
        assertIs<KeyTestResult.Error>(parser(Scripted({ throw IOException("offline") })).testKey())
    }

    @Test
    fun costEstimateMatchesAppendixI() {
        assertEquals(4784, CostEstimator.imageTokens(2576, 1932), "capped at the 2576-px limit")
        assertEquals(36 * 29, CostEstimator.imageTokens(1000, 800))
        val usd = CostEstimator.typicalParseUsd(1)
        assertTrue(usd in 0.05..0.20, "typical parse ≈ \$0.05–0.10, got $usd")
    }

    @Test
    fun evalHarnessScoresMismatchesPerCategory() {
        val expected = Fixtures.h1.expected
        assertEquals(1.0, EvalHarness.compare("H1", expected, expected).accuracy)
        val wrong = expected.copy(parts = listOf(expected.parts[0].copy(format = com.wodcapture.domain.model.ForTime(capSec = 600))))
        val s = EvalHarness.compare("H1", expected, wrong)
        assertTrue(s.accuracy < 1.0)
        assertTrue(s.mismatches.any { it.startsWith("p0.format.capSec") })
        val report = com.wodcapture.domain.eval.EvalReport(listOf(s))
        assertTrue(report.accuracy(com.wodcapture.domain.eval.FieldCategory.CAPS) < 1.0)
        assertEquals(1.0, report.accuracy(com.wodcapture.domain.eval.FieldCategory.MOVEMENTS))
    }

    @Test
    fun evalHarnessRunsOverSharedFixturesWithAFakeParser() {
        val byText = Fixtures.all.associateBy { it.input() }
        val fake = object : WorkoutParser {
            override val id = "fake"
            override fun parse(input: ParseInput, cancel: CancellationSignal) =
                ParseOutcome.Success(ParseResult(byText.getValue(input.text!!).expected), null, 1)
        }
        val report = EvalHarness.run(fake, java.io.File(TestSupport.sharedDir, "fixtures"), TestSupport.goldenDir)
        assertEquals(10, report.fixtures.size)
        assertEquals(1.0, report.overall)
    }

    @Test
    fun parseJobLifecycle() {
        assertEquals(null, ParseJobs.create("j", "d", 1, consent = false))
        val job = ParseJobs.create("j", "d", 1, consent = true)!!
        val running = ParseJobs.start(job, JobPreconditions(cloudConsent = true, sourceExists = true))
        assertEquals(JobState.RUNNING, running.state)
        val result = ParseResult(Fixtures.h10.expected)
        // Draft edited to revision 2 meanwhile: late output is an alternative, not an overwrite (H10).
        val (late, completion) = ParseJobs.complete(running, ParseOutcome.Success(result, null, 1), currentDraftRevision = 2)
        assertIs<JobCompletion.Alternative>(completion)
        assertEquals(JobState.READY, late.state)
        // Transient failure: requeued until 3 total attempts, then failed.
        val (retry, _) = ParseJobs.complete(running, ParseOutcome.Failure(ParseError.Network("x"), 1), 1)
        assertEquals(JobState.QUEUED, retry.state)
        val (exhausted, _) = ParseJobs.complete(retry.copy(state = JobState.RUNNING), ParseOutcome.Failure(ParseError.Server(500, null), 2), 1)
        assertEquals(JobState.FAILED, exhausted.state)
        // Non-retryable errors never auto-requeue.
        val (auth, _) = ParseJobs.complete(running, ParseOutcome.Failure(ParseError.InvalidCredentials, 1), 1)
        assertEquals(JobState.FAILED, auth.state)
        assertFalse(ParseJobs.autoRequeueOnConnectivity(auth))
        // Cancelled jobs ignore late responses; consent withdrawn at execution cancels.
        val (_, ignored) = ParseJobs.complete(ParseJobs.cancel(running), ParseOutcome.Success(result, null, 1), 1)
        assertEquals(JobCompletion.Ignore, ignored)
        assertEquals(JobState.CANCELLED, ParseJobs.start(job, JobPreconditions(cloudConsent = false, sourceExists = true)).state)
    }

    @Test
    fun parseOutputRoundTripsThroughTheSchemaShapes() {
        Fixtures.all.forEach { fx ->
            val json = DomainJson.encodeParseResult(ParseResult(fx.expected))
            assertEquals(fx.expected, DomainJson.decodeParseResult(json).workout)
            Json.parseToJsonElement(json) // valid JSON
        }
    }
}
