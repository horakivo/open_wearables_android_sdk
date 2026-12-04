# Changelog

## 0.19.0

* **Workout routes from Health Connect**: a synced workout carries its GPS route in `workouts[].route` once the user allows exercise routes for the app. The SDK manifest declares `android.permission.health.READ_EXERCISE_ROUTES`, which makes the setting appear in Health Connect (App permissions, the app, "Additional access", "Access exercise routes"). Health Connect ignores a request for this permission in its permission screen; the user grants it there, or with "Allow all routes" in the dialog Health Connect shows for one workout's route. A route is thinned evenly to 1,000 points. With the history permission, older workouts return their routes too. **Play Console:** the app's Health Connect declaration may need the new permission.
* **`hasWorkoutRouteAccess()`**: whether that access is granted.
* **`requestWorkoutRouteAccess()`**: opens Health Connect's route dialog for the newest workout whose route another app wrote, searching the last 30 days (their newest 1,000 workouts), and returns `granted`, `denied`, `noRecentRoute` or `unavailable`. Health Connect closes the dialog by itself for a workout from before the app's access window and after an earlier "Don't allow"; that comes back as `denied`, and the settings path still works. Not yet exercised on a device with a recent routed workout.
* **`openHealthConnectSettings()`**: opens Health Connect's home. Its screen for one app's permissions is closed to other apps.
* **Routes written by other apps are read only while the app is on screen**, whatever is granted: Health Connect withholds them from an app in the background. Workouts synced before access was granted, or while the app was in the background, are sent with `route: null` and are not revisited. To add their routes, call `resyncTypes(listOf("workout"))` and keep the app on screen while it runs. The call only schedules the read and skips a paused or untracked workout type, so the type leaving `getSyncStatus()["resyncingTypes"]` means the read is no longer pending, not that every route arrived.
* **Up to 20 workouts are requested per page** of a time-range read, and a route point counts as an item when a round is split into upload batches. A single upload batch holding hundreds of routes exhausted the heap.
* **Workout paging follows the start time.** Health Connect orders and filters exercise sessions by start time, while the cursor was taken from an end time, so a page boundary could re-read or skip sessions overlapping it. Each page now re-reads the sessions sharing the previous page's edge (the server upserts by id), a page whose sessions are all rejected as implausible no longer ends the read, and the stored workout anchor follows the newest start time instead of the newest end time. A cursor stored by an earlier version is an end time: the first read after upgrading may send some workouts again.
* **An expired change token returned in a response** (not thrown) is now treated as expired instead of being stored.
* **Known limit:** the 20-per-page cap applies to time-range reads. One response of the changes API can hold many changed workouts, and their routes are in memory together before they are thinned and split into upload batches.

## 0.18.0

Fork release rebased onto upstream `main` (upstream 0.13.3 plus its unreleased changes). The fork's own changes are unchanged.

* **The worker no longer promotes itself to a foreground service** while it waits for or runs an export, following upstream's removal below: there is no ongoing notification, and a long export continues across worker runs instead.

From upstream:

* **Background sync reads Health Connect on phones without Samsung Health** (#20): when the app never calls `setProvider`, the background worker always used Samsung Health. On Pixel, OnePlus, Xiaomi and other phones without it, every periodic run stopped with "Samsung Health not available" and data synced only while the app was open. The worker now picks the store the same way as the SDK: the stored provider, else Samsung Health if available, else Health Connect.
* **No foreground service**: background sync no longer promotes itself to a `health` foreground service. Android 12+ refused that start for work launched in the background, so it ran only when the app was already on screen. The SDK manifest drops `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_HEALTH`, `HIGH_SAMPLING_RATE_SENSORS`, `POST_NOTIFICATIONS` and the `health` service type, so apps no longer need Play Console's foreground service declaration for the SDK. Expedited follow-up sync is requested only on Android 12+, where it runs as an expedited job. `setSyncNotification` is a deprecated no-op and `NotificationConfig` is removed. **Migration:** apps that post their own notifications and relied on the SDK's manifest for `POST_NOTIFICATIONS` must now declare `<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />` in their own manifest (and still request it at runtime on Android 13+).
* **Health Connect women's health** (#17): menstruation flow, menstruation period, intermenstrual bleeding, cervical mucus, ovulation test, sexual activity, and basal body temperature sync as `records`. Category fields keep the Health Connect number in `value` and the name in `metadata`. `unit` is null when there is no physical unit. Basal body temperature is `°C` and stays separate from `BODY_TEMPERATURE`. Samsung Health has no matching types.
* **Nutrition meals**: Health Connect `NutritionRecord` and Samsung `NutritionType` are uploaded as a `FOOD` parent plus one child record per filled nutrient (`DIETARY_ENERGY`, `DIETARY_PROTEIN`, …) with `parentId` pointing at the meal. A nutrient with no meal name and no meal type is sent on its own. Samsung does not have caffeine or most vitamins, so those rows are absent. Water stays `HYDRATION`.

## 0.17.1

* **`getSyncStatus().syncState`**: `"running"` while a sync runs, `"scheduled"` while WorkManager holds the one-off sync job (the one that runs the initial export, including a delayed retry), `"idle"` when it is done or missing, and `"unknown"` when WorkManager doesn't answer within `WORK_INFO_TIMEOUT_MS` (250 ms). The periodic job isn't counted. `isSyncing` is unchanged. The iOS SDK reports the same field (`"running"` or `"idle"`).

## 0.17.0

* **Per-type pause / resume / resync** (Health Connect): `pauseTypes`, `resumeTypes`, `getPausedTypes` and `suspend resyncTypes` take the app's type ids. A paused type is skipped by every sync, including the initial export and a run already in flight, and keeps its change token. Resume continues from that token, or resyncs when the type has none or was paused for 30+ days. A resync re-reads the type newest-first over `syncDaysBack` while the other types stay incremental; an interrupted resync resumes as a resync of just those types. Alias ids that share a Health Connect record pause that record only when all of them are paused (`requestAuthorization` now stores the ids as requested to tell). `getSyncStatus()` adds `pausedTypes` and `resyncingTypes`. The paused list is per user and cleared by `signOut()` only; `resetAnchors()` drops pending resyncs.
* **Worker retry after a failed run**: a background run that stops short for a reason other than a rate limit (upload failure, change-token mint failure) re-enqueues itself after `INCOMPLETE_RUN_RETRY_MS` (2 min) instead of immediately.

## 0.16.0

* **Breaking: `configure(endpoints)` replaces `configure(host, customSyncUrl)`**: the host app passes the exact sync, logs and (optional) token-refresh and disconnect URLs; `{user_id}` (and `{provider}` in `disconnect`) are the only substitutions and the SDK adds no path of its own. Without `tokenRefresh` the SDK does not refresh tokens (API-key sign-in); without `disconnect` sign-out skips the server call. `configure` throws `IllegalArgumentException` when an endpoint is not an absolute http(s) URL. The endpoints are persisted for the background worker, which skips syncing until the app has called `configure` once after upgrading.

## 0.15.3

* **`getSyncStatus().isSyncing` sees the background worker's sync**: it reported the flag of the SDK's own `SyncManager` instance, while the worker runs the sync on a separate instance, so a sync running in the worker (the initial export since 0.15.2) read as not syncing. It now reports the process-wide sync lock.

## 0.15.2

* **Initial export runs in the background worker again**: `startBackgroundSync()` enqueues the expedited WorkManager worker instead of running the first sync in the app process (upstream 0.13.0 change). The export runs as a foreground service with the sync notification, survives the app being closed, and `startBackgroundSync()` returns immediately instead of after the whole export.
* **Unfinished export resumes in the worker**: `onForeground()` enqueues the worker instead of syncing in the app process, and only when no sync is running.
* **Worker waits instead of skipping**: when an unfinished export is already running in the app process (e.g. the host app's `syncNow()`), the worker promotes itself to a foreground service and waits for it, keeping the process alive, then continues what is left. Finished exports still skip as before.

## 0.15.1

* **`syncNow()` restored**: upstream removed it; the fork keeps it because the React Native wrapper and the host app use it to sync and refresh data when the app opens. It runs an incremental sync and returns immediately when a sync is already running.

## 0.15.0

Fork release on top of upstream 0.13.1 (fork history up to 0.14.0 squashed and rebased).

* **Sync performance**: adaptive foreground page size per type (`READ_TARGET_EXPANDED_ITEMS` divided by the observed samples-per-parent ratio, capped at Health Connect's 5000 page limit); paging stops on parent record count (`ProviderReadResult.recordCount`) instead of the expanded sample count; rounds are uploaded in sub-batches of at most `CHUNK_SIZE` (8000) items; gzip request compression (`Content-Encoding: gzip`, also on the 401 retry); buffered JSON writer; per-round timing logs. The full-export start log is fire-and-forget.
* **Deletion propagation**: Health Connect `DeletionChange` entries are sent as a `deleted` array of `{id, type}` tombstones. The server deletes the record with that `id` and any records whose `parentId` equals it.
* **Change token captured before the full export**, so the first incremental sync replays records written or deleted while the export ran.
* **Server sync generation**: `sync_generation` from `/sync` responses is tracked per user; a change resets anchors and restarts as a full export.
* **Workout sample types**: `elevationGained` and `stepsCadence` readers, in addition to upstream's power / speed / total calories / cycling cadence.
* **Skin temperature** (`skinTemperature`, `SkinTemperatureRecord`): one record per night, the mean delta from the device baseline in °C.
* **Linked workout metrics disabled**: `attachLinkedWorkoutMetrics` no longer runs extra Health Connect reads per workout; the samples sync as their own record types.
* **Packaging**: the POM declares a real version (from `publishVersion`) for JitPack; `gradlew` is executable again.
## 0.13.3

* **Release builds with AGP 9 no longer crash on start**: apps built with Android Gradle Plugin 9.0 (R8 9.0) and `isMinifyEnabled = true` crashed before the first frame with `Unable to get provider androidx.startup.InitializationProvider ... Failed to create an instance of class androidx.work.impl.WorkDatabase`. WorkManager 2.9.0 pulled Room 2.5.0, whose bundled rule `-keep class * extends androidx.room.RoomDatabase` has no member spec, and R8 9.0 removes the no-arg constructor of `WorkDatabase_Impl` that Room calls by reflection. R8 8.x (AGP 8.9.1 checked) kept it, so AGP 8 apps were not affected. WorkManager is now 2.12.0 (Room 2.7.0, which keeps the constructor), and `consumer-rules.pro` keeps `RoomDatabase` subclasses' no-arg constructors and `androidx.room.Room` for apps whose dependency graph resolves an older Room. Apps that added these keep rules themselves can drop them after upgrading.

## 0.13.2

* **Health Connect authorization no longer fails after the data grant**: when the user granted data types, `requestAuthorization` returns `true` even if the follow-up background/history request fails. Before, on Android 14+ without the Health Connect app package, that request returned instantly, the fallback sent `androidx.health.ACTION_REQUEST_PERMISSIONS` to `com.google.android.apps.healthdata`, the launch threw `ActivityNotFoundException` and the whole call returned `false` ("Authorization denied"). Background and history read are now requested only when `HealthConnectClient.features` reports them available, and the Health Connect app screen fallback runs only when an installed activity resolves its intent.

## 0.13.1

* **Partial health permissions**: granting some data types is enough. Sync uploads those types and the example shows Start Sync after that screen, without a second Authorize tap. The permission screen opens on the main thread. Opening it from the Health Connect callback thread makes Android cancel the request and report no grants. On Android 14+ data types are requested separately from background and history, and an instant empty platform result falls back to the Health Connect app screen. When every requested data type is already granted, the permission screen stays closed.
* **Samsung steps and active calories revisit recent hours** (#42): hourly aggregates are not frozen. Each sync re-reads the last 48 hours, aligned to the local hour, so a watch batch that lands after the window was first read overwrites that hour. The read is one window, not a page that walks forward forever. Older rows that start mid-hour are not overwritten, because their timestamp is not on the hour.
* **Samsung active calories** (#41): `activeEnergy` aggregates `TOTAL_ACTIVE_CALORIES_BURNED`. The old `TOTAL_CALORIES` name is not an ActivitySummary operation, and the lookup then used the first operation it found, which uploaded distance in meters as `ACTIVE_CALORIES_BURNED` kcal. A missing operation name now skips the type instead of substituting another metric. Already uploaded buckets stay wrong until anchors are cleared and the type is exported again.

## 0.13.0

* **Optional mTLS client certificates** (#34, #16): the shared OkHttp client can present a client cert from the Android KeyChain (`pickClientCertificate` / `clearClientCertificate`) or a bundled `.p12` in assets. No cert configured = plain TLS, so existing backends keep working. The HTTP client reloads at runtime when the alias changes.
* **`redeemInvitationCode(host, code)`**: POST `{host}/api/v1/invitation-code/redeem` through the same OkHttp client, so redeem also sends the client cert when mTLS is configured.
* **Upload metrics**: streamed sync payloads now count the actual bytes sent instead of the response `Content-Length`.
* **Repo cleanup**: stop tracking accidentally committed `sdk/build/` artifacts (already in `.gitignore`).
* **Reject implausible timestamps** (#35, #28, #25): Samsung/Health Connect records with negative or far-future timestamps (observed: Fit3 heart-rate samples dated 2033–2105) are dropped at the read funnel before they can reach payloads, cursors, or persisted sync anchors. Default future-skew tolerance is 5 minutes.
* **Samsung watch device type** (#29): when Samsung reports a wearable as `MOBILE`, infer `watch` from the device name (`Galaxy Watch7`) or the Watch7+ model prefix (`SM-L*`). The group used in `getDevices()` is preferred over `Device.getGroup()` so a watch listed under both MOBILE and WATCH stays `watch`.
* **Health Connect change tokens** (#19): incremental HC sync uses `getChangesToken` / `getChanges` (write order). Backfilled records with an old `startTime` are no longer skipped. After a successful full-export type the token is minted at "now"; mint failure leaves the type incomplete so the next run retries instead of silently dropping the change stream. A missing or expired token does a one-time 30-day catch-up (HC token lifetime) then resumes change tracking. Deletions are counted for paging, not uploaded.
* **`signIn()` resets anchors**: every sign-in clears anchors and change tokens and the next sync is a full export. Skipping the reset for the same user is deferred until sync can follow a sync status from the backend.
* **`signOut()` reports disconnect** (#24): `DELETE {host}/api/v1/users/{userId}/connections/{samsung|google}` is sent before credentials are cleared. Best effort with a 10s timeout; network / 401 / timeout still sign out locally. Nothing is sent when there is no session.
* **Background / foreground sync** (#20): `startBackgroundSync` now kicks the first sync immediately instead of waiting for WorkManager. Periodic work uses `KEEP` so app restarts do not reset the 15-minute timer (OxygenOS/OnePlus). Workers retry when the device is locked (Keystore), connect the provider, fall back to the stored host, use 100-record background chunks, and re-enqueue expedited work if the run did not finish. Process lifecycle is observed inside the SDK so `onForeground` resumes an incomplete export without the host calling it. `stopBackgroundSync` also cancels the expedited one-shot.
* **Health Connect sync no longer pauses on unsupported types**: types with no Health Connect record (for example `walkingSpeed`) were treated as a failed change-token mint and stopped the whole export after the first uploaded round. Those types are dropped from the tracked set, and a type with no change stream is marked complete so the rest of the export continues.
* **Health Connect request quota**: the sync-start log no longer pages through the whole store to count records. That scan exhausted the Health Connect quota before any payload was uploaded. Start-log counts are already-sent totals; a fresh session reports 0. Workout session side-queries are capped at 24 per page, skip a metric after one missing-permission error, and pause for 15 minutes after a rate limit, so the rest of the sync can still read and upload.
* **Provider survives sign-out**: `signOut()` cleared the saved health provider along with the session. The next `configure()` then auto-selected Samsung Health whenever that app was installed, even after the user had chosen Health Connect. The provider preference is kept across sign-out.
* **Health Connect history read**: full export stopped about 30 days back (steps in one run: 2289 records, oldest around mid-August) because the SDK never requested `READ_HEALTH_DATA_HISTORY`. Without that permission Health Connect only returns the recent window, and the short last page was treated as the end of the store. The permission is now requested with the other Health Connect reads. Granting it for the first time clears anchors so the next sync re-exports the older records; a later incremental sync would not, because the finished export already minted change tokens at "now".
* **Samsung workout activity type** (#27): Samsung exercise codes (`11007` = cycling) are sent as the same names Health Connect already uses (`CYCLING`, `RUNNING`, …). A raw code was stored as `other`.
* **Samsung body composition numbers** (#26): weight, height, BMI, and fat fields are read as any number. Samsung sometimes returns `Integer` instead of `Float`; the old `Float` cast threw and the whole record was dropped.
* **Samsung Health changes**: incremental Samsung sync uses `readChanges`, filtered by when the record was written. A sample inserted later with an older start time is no longer skipped. Steps and active energy have no change stream and stay on a timestamp cursor. Blood pressure and body-composition ids that share one Samsung record are read once.
* **Switching provider clears anchors**: choosing the other health store (Samsung Health or Health Connect) drops the previous cursors and starts a full export. A running sync cannot write those cursors back after the switch. Setting the same provider again does not reset.
* **Faster Health Connect full export**: alias type ids that share one record (`distanceWalkingRunning` / `distanceCycling`, the three blood-pressure ids, speed / power / hydration) were each read and uploaded separately. A round now reads up to four Health Connect types at once, reads the next page while the current one uploads, and writes records straight to the JSON body instead of copying them into a Map tree first. The page size stays 2000.
* **Faster full export while the app is open**: a WorkManager run always used the 100-record background page, split across every incomplete type (often 3–6 records per Health Connect call). Quota is charged per call, so a few thousand records took a long chain of tiny rounds, then a rate-limit was treated as “all data sent”, the change-token mint failed, and the worker restarted immediately and hit the limit again. An open app now uses the 2000-record page. A rate-limited read leaves the cursor unchanged and the next run waits 2 minutes.

## 0.12.0

* **Health Connect: power / speed / cadence / total calories** (#12): the SDK now reads `PowerRecord`, `SpeedRecord`, `CyclingPedalingCadenceRecord`, and `TotalCaloriesBurnedRecord` when the host app requests them. Previously those type IDs were silently dropped even when Health Connect had the data (Peloton, Strava, Zwift, Garmin). Emitted as `POWER` / `SPEED` / `CYCLING_PEDALING_CADENCE` / `TOTAL_CALORIES_BURNED`.
* **Health Connect workouts: session aggregates** (#13): `readWorkouts` no longer sends only `duration`. Each exercise session now side-queries HR / power / speed / distance / total calories / cadence in the session window and attaches min/avg/max stats (`averageHeartRate`, `averageRunningPower`, `distance`, `totalCalories`, …) so `workout_details` can populate. Time-series `samples` on the workout stay empty.
* **Health Connect pagination** (#14): descending full-export cursor now uses `startTime - 1ms` so range records (steps, distance, workouts, …) are not re-included at page boundaries. `countRecordsForTypes` page size capped at Health Connect’s 5000 limit (was 10000), so sync-start counts no longer under-report.

## 0.11.2

* **New `getSyncStatus()` fields**: `initialExportDone` (Bool) and `isSyncing` (Bool) — allows apps to show progress UI during the initial historical export.

## 0.11.1

* **Fixed JVM signature clash**: removed the redundant `setLogLevel` setter that clashed with the `logLevel` property's generated JVM signature.

## 0.11.0

* **Public `setLogLevel(level)` method** added for parity with iOS. Convenience wrapper around the existing `logLevel` property, intended for cross-platform bridges (React Native, Flutter) and Java callers. The `logLevel` property remains available.
* **Fixed published Maven version**: the `:sdk` module publication was still declaring `0.9.0` in `build.gradle.kts` despite the `SDK_VERSION` constant being bumped. The published POM now matches the git tag and `SyncDefaults.SDK_VERSION`.

## 0.10.0

* **Sync telemetry**: new `/logs` endpoint integration for initial full sync diagnostics.
  - `historical_data_sync_start` event sent before the first payload with per-type record counts, time range, and device state.
  - `historical_data_type_sync_end` event sent per data type as each completes, with record count, duration, success status, and device state snapshot.
  - Device state includes battery level/state, thermal state, low power mode, and RAM usage.
  - Types with zero records are excluded from end events.
  - Type names in logs now match payload record types (e.g. `STEP_COUNT`, `HEART_RATE`).
* **Auto full export on first sync**: `syncNow` now automatically upgrades to full export when the initial sync hasn't been completed, matching iOS behavior.
* **Fixed OkHttp connection leaks**: response bodies are now properly closed in sync payload uploads, token refresh retries, and log requests.

## 0.9.0

* **Smarter token refresh error handling**: token refresh failures are now classified as either `AUTH_FAILURE` (refresh token rejected with 401/403) or `NETWORK_ERROR` (timeout, DNS, 5xx). Only genuine auth failures trigger user disconnect — transient network errors during refresh no longer force sign-out, allowing the SDK's retry mechanism to recover automatically.

## 0.8.0

* **Breaking: Foreground service type changed from `dataSync` to `health`**. Apps must update their Play Console FGS declaration from "Data Sync" to "Health" and remove any manual `<service>` declaration with `foregroundServiceType="dataSync"` from their manifest.
* Replaced `FOREGROUND_SERVICE_DATA_SYNC` permission with `FOREGROUND_SERVICE_HEALTH`.
* Added `HIGH_SAMPLING_RATE_SENSORS` permission to satisfy the `health` FGS runtime prerequisite.
* Updated `HealthSyncWorker.getForegroundInfo()` to pass `FOREGROUND_SERVICE_TYPE_HEALTH`.

## 0.7.0

* **Combined payloads**: all health data types are now merged into a single payload per sync round instead of separate requests per type.
* **Interleaved sync**: data is fetched round-robin across all types (newest to oldest) instead of sequentially type-by-type.
* **Streaming JSON serialization**: replaced in-memory `JsonElement` tree with `android.util.JsonWriter` streaming directly to OkHttp `RequestBody`, fixing `OutOfMemoryError` on large datasets.
* **Bearer prefix normalization**: access tokens returned by the refresh endpoint without the `Bearer ` prefix are now handled correctly.
* **Sign-out reliability**: `EncryptedSharedPreferences.clear()` replaced with individual key removal using `.commit()` to work around a known Android bug where `clear()` may not reliably remove all encrypted entries.
* **`setSyncNotification()`**: customize the foreground notification title and text shown during background sync via WorkManager.
* **Cleaned up logging**: removed verbose Samsung Health SDK reflection logs, per-record debug output, and all token/credential values from log output. Logs now show only essential sync lifecycle events, payload summaries, and HTTP statuses.

## 0.6.0

* Initial tracked release.
