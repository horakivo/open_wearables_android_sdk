package com.openwearables.health.sdk

/**
 * How asking the user for access to workout routes ended. The ids are what the SDK returns
 * to the host app.
 */
enum class WorkoutRouteAccess(val id: String) {
    /** The app may read every workout's route while it is on screen. */
    GRANTED("granted"),
    /**
     * Access to all routes was not granted: the user declined or allowed one route only, or
     * Health Connect closed its dialog by itself (after an earlier "Don't allow").
     */
    DENIED("denied"),
    /**
     * No workout to ask with was found: the search covers the last 30 days, the newest 1,000
     * workouts of them, for one whose route another app wrote. The user can still allow routes
     * in Health Connect's settings.
     */
    NO_RECENT_ROUTE("noRecentRoute"),
    /** No Health Connect, no exercise permission, or no screen to show the dialog on (or it closed meanwhile). */
    UNAVAILABLE("unavailable"),
}
