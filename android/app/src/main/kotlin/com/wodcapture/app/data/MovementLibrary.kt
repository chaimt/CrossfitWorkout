package com.wodcapture.app.data

import com.wodcapture.domain.catalog.CustomMovementDeriver
import com.wodcapture.domain.catalog.Movement
import com.wodcapture.domain.catalog.MovementCatalog
import com.wodcapture.domain.catalog.withCustom
import com.wodcapture.domain.model.Workout
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

private val jsonLenient = Json { ignoreUnknownKeys = true }

private fun decodeStrings(raw: String): List<String> = runCatching {
    jsonLenient.decodeFromString(ListSerializer(String.serializer()), raw)
}.getOrDefault(emptyList())

private fun encodeStrings(values: List<String>): String =
    jsonLenient.encodeToString(ListSerializer(String.serializer()), values)

/** Row ↔ domain mapping for the user-added movement library (REQ-DM12). */
fun CustomMovementEntity.toMovement(): Movement = Movement(
    id = id,
    name = name,
    aliases = decodeStrings(aliasesJson),
    category = category,
    measure = measure,
    measures = decodeStrings(measuresJson),
    loadable = loadable,
    implement = implement,
    side = side,
)

fun Movement.toEntity(nowSec: Long): CustomMovementEntity = CustomMovementEntity(
    id = id,
    name = name,
    aliasesJson = encodeStrings(aliases),
    category = category,
    measure = measure,
    measuresJson = encodeStrings(measures),
    loadable = loadable,
    implement = implement,
    side = side,
    createdAt = nowSec,
)

/**
 * Persistent movement library (REQ-DM12): the bundled `shared/movements.json` seed plus the
 * athlete's own movements stored in `custom_movements`. Surfaced as a [StateFlow] so pickers
 * and autocomplete update when a saved workout teaches the app a new movement.
 */
class MovementLibrary(private val db: WodDatabase) {
    private val seed: MovementCatalog by lazy { MovementCatalog.fromClasspath() }
    private val _catalog = MutableStateFlow(seed)
    /** Seed merged with stored custom movements; seed IDs always win (REQ-DM20). */
    val catalog: StateFlow<MovementCatalog> = _catalog.asStateFlow()

    fun current(): MovementCatalog = _catalog.value

    /** Loads stored movements into the merged catalog (call once at startup, off the main thread). */
    fun refresh() {
        val custom = db.dao().customMovements().map { it.toMovement() }
        _catalog.value = seed.withCustom(custom)
    }

    /**
     * Links [workout]'s items to the library and stores anything missing (REQ-DM12). Returns the
     * workout with known references filled in (missing movementIds become new custom IDs).
     * Idempotent: re-saving links to the stored rows instead of adding duplicates.
     */
    fun linkOrAdd(workout: Workout, nowSec: Long): Workout {
        val merged = current()
        val (linked, fresh) = CustomMovementDeriver.linkOrDerive(workout, merged)
        if (fresh.isEmpty()) return linked
        val dao = db.dao()
        val rows = fresh.map { it.toEntity(nowSec) }
        dao.upsertCustomMovements(rows)
        _catalog.value = merged.withCustom(fresh)
        return linked
    }

    /** Observes the merged catalog as a flow. */
    fun observe(): Flow<MovementCatalog> = catalog
}
