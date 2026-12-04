package com.openwearables.health.sdk

import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseSessionRecord

/** How a request for one workout's route ended. The ids are what the SDK returns to the host app. */
enum class ExerciseRouteStatus(val id: String) {
    /** Health Connect returned the route, with or without asking the user. */
    GRANTED("granted"),
    /** The user declined to share the route. */
    DENIED("denied"),
    /** The session has no route. */
    NO_ROUTE("noRoute"),
    /** No Health Connect, no session with that id, or no screen to show the dialog on. */
    UNAVAILABLE("unavailable"),
}

internal class ExerciseRouteOutcome(
    val status: ExerciseRouteStatus,
    val session: ExerciseSessionRecord? = null,
    val route: ExerciseRoute? = null,
)
