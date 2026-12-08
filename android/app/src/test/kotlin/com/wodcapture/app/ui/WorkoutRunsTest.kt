package com.wodcapture.app.ui

import com.wodcapture.domain.model.ResultSource
import com.wodcapture.domain.model.ResultStatus
import com.wodcapture.domain.model.Session
import com.wodcapture.domain.model.SessionEntry
import com.wodcapture.domain.model.WorkoutResult
import com.wodcapture.domain.protocol.DeliveryState
import com.wodcapture.domain.protocol.MessageType
import com.wodcapture.domain.protocol.OutboxEntry
import com.wodcapture.domain.protocol.WatchTarget
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkoutRunsTest {
    @Test fun statusRequiresAnAcknowledgmentOrWatchResults() {
        val sent = delivery(1, DeliveryState.SENT)
        val confirmed = sent.copy(state = DeliveryState.ON_WATCH)
        val manualRuns = workoutRuns(listOf(result("manual", "manual-run", source = ResultSource.MANUAL)), emptyList()).getValue("workout")
        val watchRuns = workoutRuns(listOf(result("watched", "watch-run")), emptyList()).getValue("workout")

        assertEquals(WorkoutSyncStatus.PHONE_ONLY, workoutSyncStatus(manualRuns, "workout" in workoutsOnWatch(listOf(sent))))
        assertEquals(WorkoutSyncStatus.ON_WATCH, workoutSyncStatus(manualRuns, "workout" in workoutsOnWatch(listOf(confirmed))))
        assertEquals(WorkoutSyncStatus.RESULTS_RECEIVED, workoutSyncStatus(watchRuns, onWatch = false))
    }

    @Test fun olderAcknowledgedPlanStaysOnWatchUntilRemovalIsConfirmed() {
        val confirmed = delivery(1, DeliveryState.ON_WATCH)
        val failedUpdate = delivery(2, DeliveryState.FAILED)
        val remove = delivery(3, DeliveryState.SENT, MessageType.PLAN_DEL)
        assertEquals(setOf("workout"), workoutsOnWatch(listOf(confirmed, failedUpdate, remove)))
        assertEquals(emptySet<String>(), workoutsOnWatch(listOf(confirmed, failedUpdate, remove.copy(state = DeliveryState.ON_WATCH))))
        val otherTarget = confirmed.copy(target = confirmed.target.copy(deviceId = "other-watch"))
        assertEquals(setOf("workout"), workoutsOnWatch(listOf(confirmed, remove.copy(state = DeliveryState.ON_WATCH), otherTarget)))
    }

    @Test fun combinesOnlyPartsOfTheSameRunAndKeepsSummaryOnlyRuns() {
        val firstPart = result("first", "run-1", startedAt = 10)
        val secondPart = result("second", "run-1", startedAt = 20).copy(partId = "metcon")
        val skipped = session("run-2", startedAt = 50, SessionEntry("warmup", null, ResultStatus.SKIPPED))
        val first = session("run-1", startedAt = 9, SessionEntry("warmup", "first", ResultStatus.COMPLETED))
        val runs = workoutRuns(
            listOf(firstPart, secondPart, result("elsewhere", "elsewhere-run").copy(workoutId = "different-workout")),
            listOf(WatchSession("workout", skipped), WatchSession(null, first)),
        )

        val history = runs.getValue("workout")
        assertEquals(listOf("run-2", "run-1"), history.map { it.id })
        assertEquals(listOf(ResultStatus.SKIPPED), history.first().statuses)
        assertEquals(WorkoutSyncStatus.RESULTS_RECEIVED, workoutSyncStatus(listOf(history.first()), onWatch = false))
        assertEquals(listOf(firstPart, secondPart), history.last().results)
        assertEquals(first, history.last().summary)
        assertEquals(listOf("elsewhere-run"), runs.getValue("different-workout").map { it.id })
    }

    private fun delivery(revision: Int, state: DeliveryState, type: String = MessageType.PLAN_PUT) = OutboxEntry(
        "message-$revision", WatchTarget("watch", "wod-coach", 1), type, "plan", revision,
        buildJsonObject { put("p", buildJsonObject { put("wid", "workout") }) }, state,
    )

    private fun result(id: String, sessionId: String, startedAt: Long = 10, source: ResultSource = ResultSource.WATCH) = WorkoutResult(
        id, sessionId, "workout", workoutRevision = 2, planId = "plan", planRevision = 3, partId = "warmup",
        startedAt = startedAt, status = ResultStatus.COMPLETED, source = source,
    )

    private fun session(id: String, startedAt: Long, entry: SessionEntry) = Session(
        id, planId = "plan", planRevision = 3, entries = listOf(entry), startedAt = startedAt,
        endedAt = startedAt + 10, elapsedSec = 10, activeSec = 10, fit = "off",
    )
}
