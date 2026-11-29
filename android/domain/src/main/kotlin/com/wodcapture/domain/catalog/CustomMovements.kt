package com.wodcapture.domain.catalog

import com.wodcapture.domain.model.BodyTree
import com.wodcapture.domain.model.Item
import com.wodcapture.domain.model.MeasureKind
import com.wodcapture.domain.model.Side
import com.wodcapture.domain.model.Workout

/**
 * Slug + merge + derive helpers for the persistent movement library (REQ-DM12, REQ-DM20).
 *
 * The bundled `shared/movements.json` is only the seed. Movements the athlete actually uses
 * that the seed does not know are stored in Room (`custom_movements`) and merged here, so the
 * library grows with the athlete's boards. Custom IDs follow the same snake_case rule as the
 * seed and never change once stored.
 */

/** snake_case ID from a display name (same rule as `tools/gen_catalog.py:_slug`). */
fun slugifyMovementName(name: String): String {
    val slug = name.lowercase()
        .replace("&", " and ")
        .replace("'", "")
        .replace(Regex("[^a-z0-9]+"), "_")
        .trim('_')
    return slug.ifBlank { "custom_movement" }
}

/**
 * Seed plus user movements. Seed IDs win: a custom row whose ID collides with the seed is
 * dropped, so bundled entries are never shadowed.
 */
fun MovementCatalog.withCustom(custom: List<Movement>): MovementCatalog {
    if (custom.isEmpty()) return this
    val seedIds = movements.map { it.id }.toSet()
    val extra = custom.filter { it.id !in seedIds }
    if (extra.isEmpty()) return this
    return MovementCatalog(movements + extra)
}

/**
 * Links a workout's items against [catalog] and derives the missing movements to store
 * (REQ-DM12). Items already on the catalog are untouched; free-text names that match a
 * catalog entry (name or unambiguous alias) are linked to it; anything else becomes a new
 * `other`-category movement reusing the item's own measure/load/implement as defaults.
 */
object CustomMovementDeriver {
    data class Result(val workout: Workout, val newMovements: List<Movement>)

    fun linkOrDerive(workout: Workout, catalog: MovementCatalog): Result {
        val usedIds = catalog.movements.map { it.id }.toMutableSet()
        val fresh = mutableListOf<Movement>()
        val freshBySlug = mutableMapOf<String, Movement>()
        val parts = workout.parts.map { part ->
            val updated = BodyTree.map(part.body) { node ->
                if (node !is Item) node else linkOrDraft(node, catalog, usedIds, fresh, freshBySlug)
            }
            if (updated == part.body) part else part.copy(body = updated)
        }
        val linked = if (parts == workout.parts) workout else workout.copy(parts = parts)
        return Result(linked, fresh)
    }

    private fun linkOrDraft(
        item: Item,
        catalog: MovementCatalog,
        usedIds: MutableSet<String>,
        fresh: MutableList<Movement>,
        freshBySlug: MutableMap<String, Movement>,
    ): Item {
        val known = catalog.byId(item.movementId)
        if (known != null) return item
        val id = item.movementId
        if (id != null) {
            // A reference the catalog does not know (parser/override): keep the ID when it is a
            // valid slug, else re-slug the name, and store it so it resolves next time.
            val slug = if (id.matches(SLUG_RE)) id else slugifyMovementName(item.name)
            val unique = uniqueSlug(slug, usedIds)
            freshBySlug[unique]?.let { return item.copy(movementId = it.id) }
            val movement = movementFor(unique, item, catalog)
            fresh += movement
            freshBySlug[unique] = movement
            usedIds += unique
            return item.copy(movementId = unique)
        }
        val name = item.name.trim()
        if (name.isEmpty()) return item
        catalog.lookup(name)?.let { return item.copy(movementId = it.id) }
        freshBySlug.values.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let {
            return item.copy(movementId = it.id)
        }
        val unique = uniqueSlug(slugifyMovementName(name), usedIds)
        freshBySlug[unique]?.let { return item.copy(movementId = it.id) }
        val movement = movementFor(unique, item.copy(name = name), catalog)
        fresh += movement
        freshBySlug[unique] = movement
        usedIds += unique
        return item.copy(name = name, movementId = unique)
    }

    /** A catalog entry drafted from a single use: measure/load/implement travel, nothing guessed. */
    fun movementFor(id: String, item: Item, catalog: MovementCatalog): Movement {
        catalog.lookup(item.name.trim())?.let { return it }
        val measure = when (item.measure?.kind) {
            MeasureKind.CALORIES -> "cal"
            MeasureKind.DISTANCE -> item.measure.unit?.wire ?: "m"
            MeasureKind.DURATION -> "s"
            else -> "reps"
        }
        val loaded = item.load != null || item.sets.any { it.load != null }
        return Movement(
            id = id,
            name = item.name.trim(),
            category = "other",
            measure = measure,
            loadable = if (loaded) "Y" else "optional",
            implement = item.implement ?: "none",
            side = when (item.side) {
                Side.EACH -> "each"
                Side.ALTERNATING -> "alternating"
                Side.TOTAL -> "total"
                null -> null
            },
        )
    }

    private fun uniqueSlug(base: String, usedIds: Set<String>): String {
        if (base !in usedIds) return base
        var n = 2
        while ("${base}_$n" in usedIds) n++
        return "${base}_$n"
    }

    private val SLUG_RE = Regex("^[a-z0-9_]+$")
}
