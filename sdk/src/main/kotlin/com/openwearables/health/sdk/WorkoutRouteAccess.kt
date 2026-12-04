package com.openwearables.health.sdk

/**
 * How asking the user for access to workout routes ended. The ids are what the SDK returns
 * to the host app.
 */
enum class WorkoutRouteAccess(val id: String) {
    /** The app may read every workout's route while it is on screen. */
    GRANTED("granted"),
    /** Health Connect's dialog was shown and closed without access to all routes. */
    DENIED("denied"),
    /**
     * No workout of the last 30 days has a route to ask for, and Health Connect only shows its
     * dialog for such a workout. The user can still allow routes in Health Connect's settings.
     */
    NO_RECENT_ROUTE("noRecentRoute"),
    /** No Health Connect, no exercise permission, or no screen to show the dialog on. */
    UNAVAILABLE("unavailable"),
}
