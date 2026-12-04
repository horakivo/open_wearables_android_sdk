package com.openwearables.health.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkoutRoutesTest {

    private fun workout(points: Int?) = UnifiedWorkout(
        id = "w", parentId = null, type = "RUNNING", startDate = "", endDate = "", zoneOffset = null,
        source = UnifiedSource(null, null, null, null, null, null, null), title = null, notes = null, values = null, segments = null, laps = null,
        route = points?.let { List(it) { index -> mapOf<String, Any?>("latitude" to index) } },
        samples = null, metadata = null,
    )

    @Test
    fun `a short route is kept as it is`() {
        val points = (0 until 1000).toList()
        assertEquals(points, WorkoutRoutes.thinned(points))
    }

    @Test
    fun `a long route is thinned evenly and keeps its first and last point`() {
        val thinned = WorkoutRoutes.thinned((0..2608).toList())
        assertEquals(1000, thinned.size)
        assertEquals(0, thinned.first())
        assertEquals(2608, thinned.last())
        assertEquals(thinned.sorted().distinct(), thinned)
    }

    @Test
    fun `workouts without routes fill the budget one item each`() {
        assertEquals(3 to 3, WorkoutRoutes.take(List(5) { workout(null) }, budget = 3, mustTake = true))
    }

    @Test
    fun `route points count against the budget`() {
        val workouts = List(5) { workout(1000) }
        assertEquals(2 to 2002, WorkoutRoutes.take(workouts, budget = 2500, mustTake = true))
    }

    @Test
    fun `a workout larger than the budget is taken alone only when the batch would be empty`() {
        val workouts = listOf(workout(1000), workout(null))
        assertEquals(1 to 1001, WorkoutRoutes.take(workouts, budget = 10, mustTake = true))
        assertEquals(0 to 0, WorkoutRoutes.take(workouts, budget = 10, mustTake = false))
    }
}
