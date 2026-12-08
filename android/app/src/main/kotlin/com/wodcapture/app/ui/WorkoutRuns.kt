package com.wodcapture.app.ui

import com.wodcapture.domain.model.ResultSource
import com.wodcapture.domain.model.ResultStatus
import com.wodcapture.domain.model.Session
import com.wodcapture.domain.model.WorkoutResult
import com.wodcapture.domain.protocol.DeliveryState
import com.wodcapture.domain.protocol.MessageType
import com.wodcapture.domain.protocol.OutboxEntry
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class WatchSession(val workoutId: String?, val summary: Session)

internal data class WorkoutRun(
    val workoutId: String,
    val id: String,
    val results: List<WorkoutResult>,
    val summary: Session?,
) {
    val startedAt: Long get() = summary?.startedAt ?: results.minOf { it.startedAt }
    val fromWatch: Boolean get() = summary != null || results.any { it.source == ResultSource.WATCH }
    val statuses: List<ResultStatus> get() {
        val resultIds = results.mapTo(mutableSetOf()) { it.id }
        val summaryOnly = summary?.entries.orEmpty().filter { it.resultId !in resultIds }
        return (results.map { it.status } + summaryOnly.map { it.status }).distinct()
    }
}

internal fun workoutRuns(results: List<WorkoutResult>, sessions: List<WatchSession>): Map<String, List<WorkoutRun>> {
    val resultsBySession = results.groupBy { it.sessionId }
    val resultsByRun = results.groupBy { it.workoutId to it.sessionId }
    val summariesByRun = sessions.mapNotNull { (linkedWorkoutId, summary) ->
        val workoutId = linkedWorkoutId ?: resultsBySession[summary.id]?.firstOrNull {
            it.source == ResultSource.WATCH && it.planId == summary.planId && it.planRevision == summary.planRevision
        }?.workoutId ?: return@mapNotNull null
        (workoutId to summary.id) to summary
    }.toMap()
    return (resultsByRun.keys + summariesByRun.keys).map { key ->
        WorkoutRun(key.first, key.second, resultsByRun[key].orEmpty().sortedBy { it.startedAt }, summariesByRun[key])
    }.sortedByDescending { it.startedAt }.groupBy { it.workoutId }
}

/** An older confirmed revision can still be on a target while a new send or removal is pending. */
internal fun workoutsOnWatch(outbox: List<OutboxEntry>): Set<String> = outbox
    .filter {
        when (it.type) {
            MessageType.PLAN_PUT -> it.state == DeliveryState.ON_WATCH || (it.state == DeliveryState.STALE && it.reason == "deleted")
            MessageType.PLAN_DEL -> it.state == DeliveryState.ON_WATCH
            else -> false
        }
    }
    .groupBy { it.target to it.objectId }
    .values.mapNotNullTo(mutableSetOf()) { deliveries ->
        val confirmed = deliveries.maxBy { it.revision }
        if (confirmed.type != MessageType.PLAN_PUT || confirmed.state != DeliveryState.ON_WATCH) null
        else ((confirmed.body["p"] as? JsonObject)?.get("wid") as? JsonPrimitive)?.content
    }

internal enum class WorkoutSyncStatus(val label: String) {
    PHONE_ONLY("Only on phone"),
    ON_WATCH("Synced to watch"),
    RESULTS_RECEIVED("Watch results received"),
}

internal fun workoutSyncStatus(runs: List<WorkoutRun>, onWatch: Boolean): WorkoutSyncStatus = when {
    runs.any { it.fromWatch } -> WorkoutSyncStatus.RESULTS_RECEIVED
    onWatch -> WorkoutSyncStatus.ON_WATCH
    else -> WorkoutSyncStatus.PHONE_ONLY
}

internal fun ResultStatus.displayName(): String = wire.replace('_', ' ').replaceFirstChar { it.uppercase() }
