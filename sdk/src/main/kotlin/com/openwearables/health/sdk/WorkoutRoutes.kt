package com.openwearables.health.sdk

/**
 * Sizing for workouts that carry their GPS route. A route is thousands of points, so a page
 * of workouts or an upload batch sized by workout count alone can exhaust the heap.
 */
internal object WorkoutRoutes {

    /** A route is thinned evenly to this many points; the server keeps no more. */
    const val MAX_POINTS = 1000

    /** Sessions read per page while Health Connect returns routes with them. */
    const val WORKOUTS_PER_PAGE = 20

    /** At most [limit] points spread evenly over the route, its first and last among them. */
    fun <T> thinned(points: List<T>, limit: Int = MAX_POINTS): List<T> {
        if (points.size <= limit) return points
        val last = points.size - 1
        return List(limit) { index -> points[Math.round(index.toDouble() * last / (limit - 1)).toInt()] }
    }

    /**
     * How many of [workouts] fit a batch with [budget] items left, counting each route point
     * as an item, and what they cost. Takes one workout even when it alone exceeds the budget
     * and [mustTake] is set, so a batch always makes progress.
     */
    fun take(workouts: List<UnifiedWorkout>, budget: Int, mustTake: Boolean): Pair<Int, Int> {
        var taken = 0
        var cost = 0
        for (workout in workouts) {
            val weight = 1 + (workout.route?.size ?: 0)
            if (cost + weight > budget && !(taken == 0 && mustTake)) break
            taken += 1
            cost += weight
            if (cost >= budget) break
        }
        return taken to cost
    }
}
