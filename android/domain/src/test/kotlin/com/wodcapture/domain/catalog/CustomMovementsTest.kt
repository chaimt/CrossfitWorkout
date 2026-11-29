package com.wodcapture.domain.catalog

import com.wodcapture.domain.TestSupport
import com.wodcapture.domain.model.Item
import com.wodcapture.domain.model.Measure
import com.wodcapture.domain.model.MeasureKind
import com.wodcapture.domain.model.ForTime
import com.wodcapture.domain.model.Part
import com.wodcapture.domain.model.Workout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** REQ-DM12: seed catalog is the starting point; saved workouts extend it. */
class CustomMovementsTest {
    private val seed = TestSupport.catalog

    private fun workout(vararg items: Item) = Workout(id = "w", parts = listOf(Part(id = "p", format = ForTime(), body = items.toList())))

    @Test
    fun freeTextLinksToKnownAlias() {
        val w = workout(Item(id = "i", name = "T2B"))
        val (linked, fresh) = CustomMovementDeriver.linkOrDerive(w, seed)
        assertTrue(fresh.isEmpty())
        val item = linked.parts.single().body.single() as Item
        assertEquals("toes_to_bar", item.movementId)
    }

    @Test
    fun unknownNameBecomesCustomOther() {
        val w = workout(Item(id = "i", name = "Sandbag bear hug squat", measure = Measure(MeasureKind.REPS, 10.0)))
        val (linked, fresh) = CustomMovementDeriver.linkOrDerive(w, seed)
        assertEquals(1, fresh.size)
        val m = fresh.single()
        assertEquals("sandbag_bear_hug_squat", m.id)
        assertEquals("other", m.category)
        val item = linked.parts.single().body.single() as Item
        assertEquals(m.id, item.movementId)
    }

    @Test
    fun customIdsNeverShadowSeed() {
        val seedOnly = MovementCatalog(listOf(com.wodcapture.domain.catalog.Movement(id = "thruster", name = "Thruster", category = "olympic")))
        val merged = seedOnly.withCustom(listOf(com.wodcapture.domain.catalog.Movement(id = "thruster", name = "Custom Thruster", category = "other")))
        assertEquals("Thruster", merged.byId("thruster")?.name)
    }

    @Test
    fun relinkIsIdempotent() {
        val w = workout(Item(id = "i", name = "Zercher carry"))
        val (linked, fresh) = CustomMovementDeriver.linkOrDerive(w, seed)
        assertEquals(1, fresh.size)
        val merged = seed.withCustom(fresh)
        val (relinked, fresh2) = CustomMovementDeriver.linkOrDerive(linked, merged)
        assertTrue(fresh2.isEmpty())
        assertEquals(fresh.single().id, (relinked.parts.single().body.single() as Item).movementId)
    }

    @Test
    fun unknownReferenceIdIsStored() {
        val w = workout(Item(id = "i", movementId = "mystery_lift_99", name = "Mystery Lift"))
        val (linked, fresh) = CustomMovementDeriver.linkOrDerive(w, seed)
        assertEquals(1, fresh.size)
        assertNotNull(seed.withCustom(fresh).byId("mystery_lift_99"))
        assertEquals("mystery_lift_99", (linked.parts.single().body.single() as Item).movementId)
    }

    @Test
    fun slugFollowsSeedRule() {
        assertEquals("hang_power_clean", slugifyMovementName("Hang Power Clean"))
        assertEquals("dumbbell_hang_clean_and_jerk", slugifyMovementName("Dumbbell Hang Clean & Jerk"))
        assertNotNull(seed.byId("hang_power_clean"))
    }
}
