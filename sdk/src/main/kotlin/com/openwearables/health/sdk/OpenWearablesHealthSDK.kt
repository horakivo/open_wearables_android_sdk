package com.openwearables.health.sdk

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Controls which log messages the SDK emits.
 *
 * - [NONE]:   No logs at all.
 * - [ALWAYS]: Logs are always emitted (Logcat + listener).
 * - [DEBUG]:  Logs are emitted only in debug builds (the default).
 */
enum class OWLogLevel { NONE, ALWAYS, DEBUG }

/**
 * Main entry point for the Open Wearables Health SDK.
 *
 * Provides a unified API for reading health data from Samsung Health and
 * Health Connect, and syncing it to a backend.
 *
 * Usage:
 * ```
 * val sdk = OpenWearablesHealthSDK.initialize(context)
 * sdk.configure("https://api.example.com")
 * sdk.signIn(userId, accessToken, refreshToken, null)
 * sdk.requestAuthorization(listOf("steps", "heartRate"))
 * sdk.startBackgroundSync()
 * ```
 */
class OpenWearablesHealthSDK private constructor(
    private val context: Context,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider(),
    samsungHealthManagerFactory: ((Context, Activity?, DispatcherProvider, (String) -> Unit) -> SamsungHealthManager)? = null,
    healthConnectManagerFactory: ((Context, Activity?, DispatcherProvider, (String) -> Unit) -> HealthConnectManager)? = null
) {

    companion object {
        private const val TAG = "OpenWearablesHealthSDK"
        private const val IDLE_SYNC_POLL_MS = 2_000L
        private const val IDLE_SYNC_WAIT_MS = 30L * 60L * 1000L

        @Volatile
        private var instance: OpenWearablesHealthSDK? = null

        fun initialize(
            context: Context,
            dispatchers: DispatcherProvider = DefaultDispatcherProvider()
        ): OpenWearablesHealthSDK {
            return instance ?: synchronized(this) {
                instance ?: run {
                    // Install client certificate for mTLS endpoints if one is
                    // configured (KeyChain alias or assets-bundled .p12). No-op
                    // otherwise.
                    MtlsConfigurator.reload(context.applicationContext)
                    OpenWearablesHealthSDK(context.applicationContext, dispatchers).also {
                        instance = it
                        it.registerLifecycleObserver()
                    }
                }
            }
        }

        /**
         * Initialize with custom factories for testability. Allows injecting mock managers.
         */
        internal fun initializeForTesting(
            context: Context,
            dispatchers: DispatcherProvider,
            samsungFactory: ((Context, Activity?, DispatcherProvider, (String) -> Unit) -> SamsungHealthManager)? = null,
            healthConnectFactory: ((Context, Activity?, DispatcherProvider, (String) -> Unit) -> HealthConnectManager)? = null
        ): OpenWearablesHealthSDK {
            return synchronized(this) {
                OpenWearablesHealthSDK(context.applicationContext, dispatchers, samsungFactory, healthConnectFactory).also {
                    instance = it
                }
            }
        }

        fun getInstance(): OpenWearablesHealthSDK {
            return instance ?: throw IllegalStateException(
                "SDK not initialized. Call OpenWearablesHealthSDK.initialize(context) first."
            )
        }
    }

    // Listeners
    var logListener: ((String) -> Unit)? = null
    var authErrorListener: ((statusCode: Int, message: String) -> Unit)? = null

    /// Current log level. Default is DEBUG (logs only in debuggable builds).
    var logLevel: OWLogLevel = OWLogLevel.DEBUG

    // Components
    internal val secureStorage: SecureStorage by lazy { SecureStorage(context) }

    private val samsungHealthManager: SamsungHealthManager by lazy {
        samsungHealthManagerFactory?.invoke(context, activityRef?.get(), dispatchers, ::logMessage)
            ?: SamsungHealthManager(context, activityRef?.get(), dispatchers, ::logMessage)
    }
    private val healthConnectManager: HealthConnectManager by lazy {
        healthConnectManagerFactory?.invoke(context, activityRef?.get(), dispatchers, ::logMessage)
            ?: HealthConnectManager(context, activityRef?.get(), dispatchers, ::logMessage)
    }

    private var activeProvider: HealthDataProvider? = null
    private var syncManager: SyncManager? = null

    // Configuration
    private var endpoints: Endpoints? = null

    private val isConfigured: Boolean
        get() = endpoints != null || secureStorage.getEndpoints() != null

    // Activity reference via WeakReference to prevent memory leaks
    private var activityRef: WeakReference<Activity>? = null

    // Coroutine scope — recreated if destroy() was called
    private var scope = CoroutineScope(dispatchers.main + SupervisorJob())

    // Resume interrupted work when the process becomes active, without requiring
    // the host to call [onForeground].
    private var lifecycleRegistered = false
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) = onForeground()
        override fun onStop(owner: LifecycleOwner) = onBackground()
    }

    // -----------------------------------------------------------------------
    // Activity
    // -----------------------------------------------------------------------

    fun setActivity(activity: Activity?) {
        this.activityRef = activity?.let { WeakReference(it) }
        samsungHealthManager.setActivity(activity)
        healthConnectManager.setActivity(activity)
    }

    fun unregisterPermissionLauncher() {
        healthConnectManager.unregisterPermissionLauncher()
    }

    // -----------------------------------------------------------------------
    // mTLS client certificate (Android KeyChain)
    // -----------------------------------------------------------------------

    /**
     * Prompts the user to select a client certificate from the Android
     * KeyChain. The selected alias is persisted; on subsequent app launches
     * the SDK auto-installs it on the shared HTTP client. Requires an
     * Activity reference set via [setActivity].
     *
     * @param onResult invoked with the selected alias, or null if the user
     *   cancelled or no Activity is available. Called on a KeyChain-internal
     *   thread.
     */
    fun pickClientCertificate(hostHint: String? = null, onResult: (alias: String?) -> Unit) {
        val activity = activityRef?.get()
        if (activity == null) {
            logMessage("pickClientCertificate: no Activity available — call setActivity first")
            onResult(null)
            return
        }
        val effectiveHost = hostHint ?: (endpoints ?: secureStorage.getEndpoints())?.let { android.net.Uri.parse(it.sync).host }
        KeyChainCertProvider.pickAlias(activity, effectiveHost) { alias ->
            if (alias != null) {
                MtlsConfigurator.reload(context)
                logMessage("Selected client certificate alias: $alias")
            } else {
                logMessage("Client certificate selection cancelled")
            }
            onResult(alias)
        }
    }

    /**
     * Returns the currently selected KeyChain alias, or null if none has
     * been picked. Use to show the current selection in a settings UI.
     */
    fun getClientCertificateAlias(): String? = KeyChainCertProvider.storedAlias(context)

    /**
     * Forgets the selected KeyChain alias and rebuilds the shared HTTP
     * client without a client certificate. Subsequent requests will use
     * plain TLS unless an assets-based fallback is configured.
     */
    fun clearClientCertificate() {
        KeyChainCertProvider.storeAlias(context, null)
        MtlsConfigurator.reload(context)
        logMessage("Cleared client certificate")
    }

    /**
     * Redeems an invitation code via `{host}/api/v1/invitation-code/redeem`.
     * Goes through the SDK's shared OkHttp client, so the configured client
     * certificate (if any) is presented during the TLS handshake.
     *
     * @return a map with `statusCode` (Int), `body` (String), and `data`
     *   (Map<String, Any?> — parsed JSON, empty if non-JSON or missing).
     */
    suspend fun redeemInvitationCode(host: String, code: String): Map<String, Any?> =
        withContext(dispatchers.io) {
            val normalizedHost = host.trimEnd('/')
            val url = "$normalizedHost/api/v1/invitation-code/redeem"
            val payload = JSONObject().put("code", code).toString()
            val request = Request.Builder()
                .url(url)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            SyncManager.sharedHttpClient.newCall(request).execute().use { response ->
                val responseBody = response.body?.string().orEmpty()
                val parsed: Map<String, Any?> = if (responseBody.isNotEmpty()) {
                    runCatching {
                        val obj = JSONObject(responseBody)
                        obj.keys().asSequence().associateWith { key ->
                            val v = obj.get(key)
                            if (v == JSONObject.NULL) null else v
                        }
                    }.getOrDefault(emptyMap())
                } else {
                    emptyMap()
                }
                mapOf(
                    "statusCode" to response.code,
                    "body" to responseBody,
                    "data" to parsed,
                )
            }
        }

    // -----------------------------------------------------------------------
    // Configuration
    // -----------------------------------------------------------------------

    /**
     * Configure the SDK with the exact URLs it talks to; the SDK appends no path of its
     * own. The endpoints are persisted so the background worker uses them too.
     * @throws IllegalArgumentException when an endpoint is not an absolute http(s) URL;
     *   the previous configuration stays in place.
     * @return true if background sync was previously active and should be auto-restored
     */
    fun configure(endpoints: Endpoints): Boolean {
        SyncEndpoints.firstInvalid(endpoints)?.let { (name, value) ->
            throw IllegalArgumentException("Open Wearables $name endpoint is not an absolute http(s) URL: $value")
        }
        secureStorage.clearIfReinstalled()
        this.endpoints = endpoints
        secureStorage.saveEndpoints(endpoints)

        val provider = getOrCreateProvider()
        val storedTypes = secureStorage.getTrackedTypes()
        if (storedTypes.isNotEmpty()) {
            provider.setTrackedTypes(storedTypes)
            logMessage("Restored ${storedTypes.size} tracked types for ${provider.providerName}")
        }

        logMessage("Configured: sync=${endpoints.sync}, logs=${endpoints.logs}, provider=${provider.providerName}")

        val isSyncActive = secureStorage.isSyncActive() && secureStorage.hasSession()
        if (isSyncActive && storedTypes.isNotEmpty()) {
            logMessage("Auto-restoring background sync...")
            scope.launch { autoRestoreSync() }
        }

        return isSyncActive
    }

    /**
     * Set the background sync interval in minutes. Minimum is 15 (Android limit).
     */
    fun setSyncInterval(minutes: Long) {
        val sm = ensureSyncManager()
        val clamped = maxOf(minutes, SyncDefaults.MIN_SYNC_INTERVAL_MINUTES)
        sm.syncIntervalMinutes = clamped
        if (secureStorage.isSyncActive() && isConfigured) {
            sm.reschedulePeriodicSync()
        }
        logMessage("Sync interval set to $clamped minutes")
    }

    /**
     * No-op. Background sync no longer runs as a foreground service, so there
     * is no sync notification to customize. Kept so existing callers compile.
     */
    @Deprecated("Background sync no longer shows a notification; this call does nothing.")
    @Suppress("UNUSED_PARAMETER")
    fun setSyncNotification(title: String? = null, text: String? = null) = Unit

    private suspend fun autoRestoreSync() {
        if (!isConfigured || secureStorage.getUserId() == null || !secureStorage.hasAuth) {
            logMessage("Cannot auto-restore: no session or endpoints")
            return
        }
        val sm = ensureSyncManager()
        sm.startBackgroundSync()
        // Resume an interrupted export, including one that never landed its first
        // payload (no progress to detect).
        if (sm.hasUnfinishedWork()) {
            logMessage("Found interrupted sync, will resume...")
            sm.syncNow(fullExport = false)
        }
        logMessage("Background sync auto-restored")
    }

    // -----------------------------------------------------------------------
    // Authentication
    // -----------------------------------------------------------------------

    /**
     * Store credentials and reset anchors. Every sign-in starts a full export.
     * Filling gaps from a backend sync status will replace this later.
     */
    suspend fun signIn(userId: String, accessToken: String?, refreshToken: String?, apiKey: String?) {
        val hasTokens = accessToken != null && refreshToken != null
        val hasApiKey = apiKey != null
        if (!hasTokens && !hasApiKey) {
            logMessage("signIn error: Provide (accessToken + refreshToken) or (apiKey)")
            return
        }

        val sm = ensureSyncManager()
        sm.clearSyncSession()
        sm.resetAnchors()

        secureStorage.saveCredentials(userId, accessToken, refreshToken)
        // Sign-out clears stored config; the worker reads endpoints from storage.
        endpoints?.let { secureStorage.saveEndpoints(it) }
        if (apiKey != null) {
            secureStorage.saveApiKey(apiKey)
            logMessage("API key saved")
        }

        logMessage("Signed in: userId=$userId, mode=${if (accessToken != null) "token" else "apiKey"}")
    }

    /**
     * Sign out. Reports the disconnect to the backend first (#24), then clears
     * local state. A failed DELETE does not keep the user signed in.
     */
    suspend fun signOut() {
        logMessage("Signing out")
        notifyBackendOfDisconnect()
        val sm = ensureSyncManager()
        sm.stopBackgroundSync()
        sm.resetAnchors()
        sm.clearSyncSession()
        activeProvider?.disconnect()
        secureStorage.clearAll()
        activeProvider = null
        syncManager = null
        logMessage("Sign out complete")
    }

    /**
     * Best-effort `DELETE` of the configured [Endpoints.disconnect].
     * Built while the credential is still in storage, 10s timeout, never throws.
     */
    private suspend fun notifyBackendOfDisconnect() {
        val userId = secureStorage.getUserId()
        val credential = secureStorage.authCredential
        val provider = activeProvider?.providerId ?: secureStorage.getProvider()
        if (userId.isNullOrEmpty() || credential.isNullOrEmpty() || provider.isNullOrEmpty()) {
            logMessage("Disconnect not sent - no session")
            return
        }
        val url = secureStorage.getEndpoints()?.let { SyncEndpoints.disconnect(it, userId, provider) }
        if (url == null) {
            logMessage("Disconnect not sent - no disconnect endpoint")
            return
        }
        withContext(dispatchers.io) {
            try {
                val client = SyncManager.sharedHttpClient.newBuilder()
                    .callTimeout(10, TimeUnit.SECONDS)
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .writeTimeout(10, TimeUnit.SECONDS)
                    .build()
                val requestBuilder = Request.Builder()
                    .url(url)
                    .delete()
                    .header("X-Request-Id", UUID.randomUUID().toString())
                if (secureStorage.isApiKeyAuth) {
                    requestBuilder.header("X-Open-Wearables-API-Key", credential)
                } else {
                    val bearer = if (credential.startsWith("Bearer ")) credential else "Bearer $credential"
                    requestBuilder.header("Authorization", bearer)
                }
                client.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.isSuccessful) {
                        logMessage("Disconnect reported to backend")
                    } else {
                        logMessage("Disconnect rejected: HTTP ${response.code}")
                    }
                }
            } catch (e: Exception) {
                logMessage("Disconnect failed: ${e.message}")
            }
        }
    }

    fun restoreSession(): String? {
        return if (secureStorage.hasSession()) {
            val userId = secureStorage.getUserId()
            logMessage("Session restored: userId=$userId")
            userId
        } else {
            null
        }
    }

    fun isSessionValid(): Boolean = secureStorage.hasSession()

    fun isSyncActive(): Boolean = secureStorage.isSyncActive()

    fun updateTokens(accessToken: String, refreshToken: String?) {
        secureStorage.updateTokens(accessToken, refreshToken)
        logMessage("Tokens updated")
        ensureSyncManager().retryOutboxIfPossible()
    }

    fun getStoredCredentials(): Map<String, Any?> = mapOf(
        "userId" to secureStorage.getUserId(),
        "accessToken" to secureStorage.getAccessToken(),
        "refreshToken" to secureStorage.getRefreshToken(),
        "apiKey" to secureStorage.getApiKey(),
        "syncURL" to secureStorage.getEndpoints()?.sync,
        "logsURL" to secureStorage.getEndpoints()?.logs,
        "tokenRefreshURL" to secureStorage.getEndpoints()?.tokenRefresh,
        "disconnectURL" to secureStorage.getEndpoints()?.disconnect,
        "isSyncActive" to secureStorage.isSyncActive(),
        "provider" to (activeProvider?.providerId ?: secureStorage.getProvider())
    )

    // -----------------------------------------------------------------------
    // Authorization
    // -----------------------------------------------------------------------

    suspend fun requestAuthorization(types: List<String>): Boolean {
        val provider = getOrCreateProvider()
        provider.setTrackedTypes(types)
        logMessage("Requesting auth for ${types.size} types via ${provider.providerName}")
        val authorized = provider.requestAuthorization(types)
        if (!authorized) {
            logMessage("Authorization denied — no health data types granted")
            return false
        }
        // Kept as sent (before alias folding) to tell which app types share a record when
        // deciding whether a type is paused. The paused list itself is not touched here.
        secureStorage.saveRequestedTypes(types)
        val grantedTypes = provider.getTrackedTypes().sorted()
        secureStorage.saveTrackedTypes(grantedTypes)
        logMessage("Authorized ${grantedTypes.size} type(s); denied types are not synced")
        if (provider is HealthConnectManager && provider.consumeHistoryReadJustGranted()) {
            logMessage("Health Connect history read granted — clearing anchors so the next sync re-exports older data")
            resetAnchors()
        }
        return true
    }

    // -----------------------------------------------------------------------
    // Sync
    // -----------------------------------------------------------------------

    /**
     * Start background health data synchronization.
     *
     * @param syncDaysBack How many days back to sync. Syncs from the start of the day
     *   that many days ago (inclusive). When `null` (the default), syncs all available history.
     */
    suspend fun startBackgroundSync(syncDaysBack: Int? = null) {
        if (!isConfigured) throw IllegalStateException("Not configured")
        if (!secureStorage.hasSession()) throw IllegalStateException("Not signed in")

        if (syncDaysBack != null) {
            secureStorage.saveSyncDaysBack(syncDaysBack)
            logMessage("Sync days back set to $syncDaysBack")
        }

        secureStorage.setSyncActive(true)
        logMessage("Background sync started (${getOrCreateProvider().providerName})")
        val sm = ensureSyncManager()
        sm.startBackgroundSync()
        // Start the first sync now rather than waiting for the periodic job (OEM delay /
        // OnePlus), but in the expedited worker instead of the app process: the worker
        // survives the app being closed, and this call returns immediately instead of
        // after the whole export.
        if (!SyncManager.processSyncLock.get()) {
            sm.scheduleExpeditedSync()
        }
    }

    suspend fun stopBackgroundSync() {
        ensureSyncManager().stopBackgroundSync()
        secureStorage.setSyncActive(false)
        logMessage("Background sync stopped")
    }

    /**
     * Runs an incremental sync now. Returns immediately when a sync is already running.
     * Kept in this fork: upstream removed it, but the React Native wrapper and the host app
     * use it to sync and refresh data when the app opens.
     */
    suspend fun syncNow() {
        if (!isConfigured) throw IllegalStateException("Not configured")
        ensureSyncManager().syncNow(fullExport = false)
    }

    fun resetAnchors() {
        val sm = ensureSyncManager()
        sm.resetAnchors()
        sm.clearSyncSession()
        logMessage("Anchors reset")

        if (secureStorage.isSyncActive() && secureStorage.hasAuth && isConfigured) {
            logMessage("Triggering full export after reset...")
            scope.launch {
                try {
                    var waited = 0
                    while (SyncManager.processSyncLock.get() && waited < 60_000) {
                        delay(250)
                        waited += 250
                    }
                    sm.syncNow(fullExport = true)
                    logMessage("Full export after reset completed")
                } catch (e: Exception) {
                    logMessage("Full export after reset failed: ${e.message}")
                }
            }
        }
    }

    fun getSyncStatus(): Map<String, Any?> = ensureSyncManager().getSyncStatus()

    // -----------------------------------------------------------------------
    // Per-type pause / resume / resync
    // -----------------------------------------------------------------------
    //
    // Ids are the app's type ids ("heartRate", "distanceCycling", ...), stored as sent.
    // Health Connect reads some of them from one record (distanceWalkingRunning and
    // distanceCycling; the blood-pressure ids); that record stops syncing only once every
    // id the app requested for it is paused.

    /**
     * Stops syncing [types], keeping what the server already has and each type's change
     * token, so [resumeTypes] picks up what changed meanwhile. Takes effect in a running sync
     * too (the type leaves it after the current round). Never prompts for permissions;
     * unknown or not yet authorized ids are stored as well. Persisted per signed-in user and
     * cleared by [signOut] only.
     */
    fun pauseTypes(types: List<String>) {
        if (types.isEmpty()) return
        val now = System.currentTimeMillis()
        val pausedAt = secureStorage.getPausedTypes()
        for (type in types) pausedAt.putIfAbsent(type, now)
        secureStorage.savePausedTypes(pausedAt)
        ensureSyncManager().onTypesPaused(types)
        logMessage("Paused types: ${types.joinToString()}")
    }

    /**
     * Syncs [types] again and starts a sync. A type continues from its kept change token, so
     * edits and deletions made while paused arrive. A type with no token (paused before its
     * first export finished) or paused for 30+ days (Health Connect tokens expire) is
     * resynced instead.
     */
    fun resumeTypes(types: List<String>) {
        val pausedAt = secureStorage.getPausedTypes()
        val resumed = types.filter { it in pausedAt }
        if (resumed.isEmpty()) {
            logMessage("Resume: none of ${types.joinToString()} is paused")
            return
        }
        val sm = ensureSyncManager()
        val resync = sm.resyncNeededOnResume(resumed, pausedAt)
        // Resync first: while still paused the type is not read, so no run can start on its
        // expired token in between.
        sm.scheduleResync(resync)
        secureStorage.savePausedTypes(pausedAt.filterKeys { it !in resumed })
        logMessage(
            "Resumed types: ${resumed.joinToString()}" +
                if (resync.isNotEmpty()) " (resync: ${resync.joinToString()})" else ""
        )
        syncWhenIdle()
    }

    /** The paused type ids, exactly as passed to [pauseTypes], in pause order. Cheap; safe to poll. */
    fun getPausedTypes(): List<String> = secureStorage.getPausedTypes().keys.toList()

    /**
     * Schedules a full re-read of [types]' history (bounded by `syncDaysBack`) and starts a
     * sync; returns once scheduled, not when the upload finishes. The server upserts by
     * record id, so re-sent records do not duplicate. Paused types are ignored. While the
     * first full export is unfinished, types it has not completed yet are skipped (it
     * exports them anyway). Pending resyncs show in `getSyncStatus()["resyncingTypes"]`
     * and are dropped by [resetAnchors] (the full export it starts supersedes them).
     */
    suspend fun resyncTypes(types: List<String>) {
        if (types.isEmpty()) return
        withContext(dispatchers.io) {
            val paused = secureStorage.getPausedTypes().keys
            val ignored = types.filter { it in paused }
            val sm = ensureSyncManager()
            val scheduled = sm.resyncCandidates(types.filter { it !in paused })
            val skipped = types.filter { it !in paused && it !in scheduled }
            sm.scheduleResync(scheduled)
            logMessage(
                "Resync types: ${scheduled.joinToString().ifEmpty { "none" }}" +
                    (if (ignored.isNotEmpty()) "; ignored paused: ${ignored.joinToString()}" else "") +
                    (if (skipped.isNotEmpty()) "; skipped (not tracked or not exported yet): ${skipped.joinToString()}" else "")
            )
            if (scheduled.isNotEmpty()) syncWhenIdle()
        }
    }

    /**
     * Whether the user allowed this app to read every workout's route. Health Connect returns
     * routes only with that access, and only while the app is on screen.
     */
    suspend fun hasWorkoutRouteAccess(): Boolean =
        (getOrCreateProvider() as? HealthConnectManager)?.hasExerciseRouteAccess() ?: false

    /**
     * Asks the user for access to workout routes through Health Connect's route dialog. Call it
     * from a user action while the app is on screen. Returns one of `granted`, `denied`,
     * `noRecentRoute`, `unavailable` (see [WorkoutRouteAccess]); for anything but `granted` the
     * user can still allow routes in Health Connect's settings ([openHealthConnectSettings]).
     *
     * Health Connect hands over routes written by other apps only while this app is on screen.
     * Workouts synced before access was granted, or while the app was in the background, were
     * sent without theirs and are not revisited: once [hasWorkoutRouteAccess] is true, call
     * `resyncTypes(listOf("workout"))` and keep the app on screen while it runs. That call only
     * schedules the read (and skips a paused or untracked workout type), so a type leaving
     * `resyncingTypes` means the read is no longer pending, not that every route arrived.
     */
    suspend fun requestWorkoutRouteAccess(): String {
        val provider = getOrCreateProvider() as? HealthConnectManager
            ?: return WorkoutRouteAccess.UNAVAILABLE.id
        val access = provider.requestExerciseRouteAccess()
        logMessage("Workout route access: ${access.id}")
        return access.id
    }

    /**
     * Opens Health Connect. The exercise routes setting is under App permissions, this app,
     * "Additional access"; Health Connect does not let an app open that screen directly.
     * False when Health Connect could not be opened.
     */
    fun openHealthConnectSettings(): Boolean =
        (getOrCreateProvider() as? HealthConnectManager)?.openSettings() ?: false

    private val idleSyncPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Starts a sync for newly scheduled per-type work once no sync is running. Enqueuing the
     * expedited worker while one runs would cancel it (REPLACE); a running worker re-enqueues
     * itself for unfinished work anyway, but a sync in the app process does not.
     */
    private fun syncWhenIdle() {
        // A disconnected app must not upload; the change is picked up when sync starts again.
        if (!isConfigured || !secureStorage.hasSession() || !secureStorage.isSyncActive()) return
        if (!idleSyncPending.compareAndSet(false, true)) return
        scope.launch {
            try {
                val deadline = System.currentTimeMillis() + IDLE_SYNC_WAIT_MS
                while (SyncManager.processSyncLock.get() && System.currentTimeMillis() < deadline) {
                    delay(IDLE_SYNC_POLL_MS)
                }
                if (SyncManager.processSyncLock.get()) {
                    logMessage("Sync still running — per-type changes run with the next sync")
                    return@launch
                }
                // KEEP: a worker that just finished may have enqueued its own follow-up.
                ensureSyncManager().scheduleExpeditedSync(keepExisting = true)
            } catch (e: Exception) {
                logMessage("Sync after per-type change failed: ${e.message}")
            } finally {
                idleSyncPending.set(false)
            }
        }
    }

    suspend fun resumeSync() {
        if (!isConfigured) throw IllegalStateException("Not configured")
        val sm = ensureSyncManager()
        if (!sm.hasResumableSyncSession()) throw IllegalStateException("No resumable sync session")
        sm.syncNow(fullExport = false)
    }

    fun clearSyncSession() {
        ensureSyncManager().clearSyncSession()
    }

    fun hasResumableSyncSession(): Boolean = ensureSyncManager().hasResumableSyncSession()

    // -----------------------------------------------------------------------
    // Provider management
    // -----------------------------------------------------------------------

    fun setProvider(providerId: String): Boolean {
        val provider = when (providerId) {
            ProviderIds.SAMSUNG -> samsungHealthManager
            ProviderIds.GOOGLE -> healthConnectManager
            else -> {
                logMessage("Unknown provider: $providerId")
                return false
            }
        }

        if (!provider.isAvailable()) {
            logMessage("Provider $providerId is not available on this device")
            return false
        }

        val previousId = secureStorage.getProvider()
        activeProvider = provider
        secureStorage.saveProvider(providerId)
        rebuildSyncManager()
        if (previousId != null && previousId != providerId) {
            logMessage("Provider changed to ${provider.providerName} — clearing anchors so the next sync exports this store")
            resetAnchors()
        } else {
            logMessage("Active provider set to: ${provider.providerName}")
        }
        return true
    }

    fun getAvailableProviders(): List<Map<String, Any>> = listOf(
        mapOf(
            "id" to ProviderIds.SAMSUNG,
            "displayName" to ProviderDisplayNames.SAMSUNG_HEALTH,
            "isAvailable" to samsungHealthManager.isAvailable()
        ),
        mapOf(
            "id" to ProviderIds.GOOGLE,
            "displayName" to ProviderDisplayNames.HEALTH_CONNECT,
            "isAvailable" to healthConnectManager.isAvailable()
        )
    )

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    fun onForeground() {
        logMessage("App came to foreground")

        if (secureStorage.isSyncActive() && secureStorage.hasSession()) {
            scope.launch {
                val sm = ensureSyncManager()
                // Incomplete full export has no observer trigger; waiting for
                // WorkManager on OEM skins drops it.
                // Continued in the expedited worker (survives the app being closed), not in
                // the app process; nothing to do while a sync runs.
                if (sm.hasUnfinishedWork() && !SyncManager.processSyncLock.get()) {
                    logMessage("Resuming sync after foreground...")
                    if (isConfigured) sm.scheduleExpeditedSync()
                }
            }
        }
    }

    fun onBackground() {
        logMessage("App went to background")

        if (secureStorage.isSyncActive() && secureStorage.hasSession()) {
            if (SyncManager.processSyncLock.get()) {
                logMessage("Sync already running — not enqueueing another worker")
                return
            }
            if (isConfigured) {
                logMessage("Scheduling background sync...")
                ensureSyncManager().scheduleExpeditedSync()
            }
        }
    }

    fun destroy() {
        unregisterLifecycleObserver()
        activeProvider?.disconnect()
        scope.cancel()
        synchronized(Companion) {
            instance = null
        }
    }

    // -----------------------------------------------------------------------
    // Internal
    // -----------------------------------------------------------------------

    internal fun registerLifecycleObserver() {
        if (lifecycleRegistered) return
        try {
            ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
            lifecycleRegistered = true
        } catch (e: Exception) {
            logMessage("Could not register process lifecycle observer: ${e.message}")
        }
    }

    private fun unregisterLifecycleObserver() {
        if (!lifecycleRegistered) return
        try {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        } catch (_: Exception) {
        }
        lifecycleRegistered = false
    }

    internal fun getOrCreateProvider(): HealthDataProvider {
        activeProvider?.let { return it }
        val storedId = secureStorage.getProvider()
        val provider = resolveProvider(storedId)
        activeProvider = provider
        rebuildSyncManager()
        return provider
    }

    private fun resolveProvider(providerId: String?): HealthDataProvider =
        selectProvider(providerId, { samsungHealthManager }, { healthConnectManager })

    private fun rebuildSyncManager() {
        val provider = activeProvider ?: return
        syncManager = SyncManager(context, secureStorage, provider, dispatchers, ::logMessage, ::emitAuthError)
    }

    @Synchronized
    internal fun ensureSyncManager(): SyncManager {
        if (syncManager == null) {
            getOrCreateProvider()
        }
        return syncManager!!
    }

    private fun emitAuthError(statusCode: Int, message: String) {
        logMessage("Auth error: HTTP $statusCode - $message")
        authErrorListener?.invoke(statusCode, message)
    }

    // -----------------------------------------------------------------------
    // Logging
    // -----------------------------------------------------------------------

    // Note: `var logLevel` already exposes a `setLogLevel(OWLogLevel)` accessor
    // for Java callers; an explicit fun with that name would clash with it.

    internal fun logMessage(message: String) {
        when (logLevel) {
            OWLogLevel.NONE -> return
            OWLogLevel.ALWAYS -> { /* proceed */ }
            OWLogLevel.DEBUG -> {
                val isDebuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                if (!isDebuggable) return
            }
        }
        Log.d(TAG, message)
        logListener?.invoke(message)
    }
}
