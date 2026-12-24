# Personal build

What Ryan's fork, `Rhinomcd/Project-Phoenix-MP`, adds to upstream Phoenix. Upstream's own guide is [`CLAUDE.md`](../CLAUDE.md). Keep fork-only guidance here so merges from upstream stay clean.

## Routine feed (personal builds)

Foreground entry imports new or changed GitHub routine CSV files through the existing CSV import path, overwriting matching routine names in place.
Android uses `routine.feed.repo`, `routine.feed.path`, and `routine.feed.token` in `local.properties`, with `ROUTINE_FEED_REPO`, `ROUTINE_FEED_PATH`, and `ROUTINE_FEED_TOKEN` environment fallbacks.
iOS uses `ROUTINE_FEED_REPO`, `ROUTINE_FEED_PATH`, and `ROUTINE_FEED_TOKEN` in the ignored `iosApp/PhoenixApp/Config/RoutineFeed.xcconfig`; copy the adjacent example.
The feed is compiled into every build and stays inert unless all three values are non-blank. tvOS always disables it.
The last processed SHA of each file path persists per profile; any change to a file, including a revert, re-imports it.
`RoutineFeedSync.status` keeps the last check time, routines updated, files rejected (invalid, too large or unmatched; retried when the file or installed exercise IDs or names change) and error kind (offline/GitHub, rejected token or repo, other); Settings → My integrations shows it with Sync now. Status is device-wide, not per profile.
The feed downloads the Git blob named by the listing SHA. A retry of an unchanged rejected file adds missing routines only. It saves the processed SHA before clearing the rejection, including during recovery after an interrupted write. Training-cycle templates do not reserve CSV routine names. An edit that conflicts at commit keeps that file rejected and lets later files import. A retry records its new IDs before the transaction so a restart can restore the date without overwriting a saved routine. Android waits for that write to reach disk. If it fails, the import stops before inserting any rows for that file. Recovery reads the date from the saved path even if the file has since changed or disappeared. A failed retry download stays pending while new files import. Publish a changed CSV to replace a matching routine, or use the manual CSV import preview to review an overwrite.

## Fitness hub push (personal builds)

After a workout is saved (`SyncTriggerManager.onWorkoutCompleted`) and on every foreground entry, `FitnessHubSync` POSTs a Strong-format CSV in lb, rendered in America/Los_Angeles, to `{host}/api/import/workouts?source=phoenix&unit=lb` with `Authorization: Bearer <import-only token>`.
Only whole Pacific days are sent: the last 7 days, or the full history until the first successful send per profile. The hub upserts by workout name + first set time, so re-sending is idempotent and doubles as the retry.
The exercise name sent is the name Phoenix recorded; nothing rewrites substitutions.
Android uses `fitness.hub.host` and `fitness.hub.token` in `local.properties` (env `FITNESS_HUB_HOST`, `FITNESS_HUB_TOKEN`); iOS uses the same names in the ignored `iosApp/PhoenixApp/Config/FitnessHub.xcconfig` (copy the adjacent example).
Both must be non-blank or the feature is inert; tvOS always disables it. Use the import-only hub token, never the full-access one.
Integrations → Fitness hub shows the last send, a failure line after two consecutive failures, and Resend 7 days / Resend all buttons.

## Traces (personal builds)

`data/telemetry` sends OpenTelemetry spans as OTLP/HTTP JSON (`OtlpHttpExporter`: batched every 5 s on `Dispatchers.Default`, dropped on failure, never retried). `Tracing.start` returns a span whether or not an exporter is installed, so instrumented code never checks.
iOS reads `OTEL_TRACES_ENDPOINT` from the ignored `iosApp/PhoenixApp/Config/Telemetry.xcconfig` (copy the adjacent example); blank means no traces. A bare `host:port` gets `http://` and `/v1/traces`. Info.plist allows plain HTTP to `*.ts.net` only, since tailnet traffic is already encrypted by WireGuard. Resource: `service.name=phoenix-ios`, `service.version`, `app.build`, `device.model.identifier`, `os.version`.
Each Phoenix workout is one trace whose ids derive from the workout id (`WorkoutTrace.context`): `phoenix.workout` (Set Ready to end, after any recovery), a `phoenix.set` child per `WorkoutState.Active` stretch, `apple_watch.workout` with every Apple Watch Connection Logs line as an event, and an `apple_watch.launch` child per launch attempt (HealthKit authorization, `startWatchApp` outcome with the NSError domain and code, WatchConnectivity companion state). Watch lines outside a workout become one-event `apple_watch.log` spans. `fitness_hub.push` covers each hub send. Query Tempo with `{resource.service.name="phoenix-ios"}`.

## Settings in the personal build
Settings opens with **My integrations** (`MyIntegrationsCard`): fitness hub, routine feed, Apple Health/Health Connect and, on iOS, the Apple Watch (`WatchCompanionStatusSource`, read from WatchConnectivity; Phoenix sends nothing over it, and WCSession allows one delegate per app, so route any future WatchConnectivity use through `IosWatchCompanionStatusSource`). Status copy lives in `MyIntegrationsStatus`.
The donate card, Phoenix Portal link and the Hevy/Liftosaur cards are removed from the UI only; their code paths are untouched. Two escape hatches stay: a Phoenix Portal row appears in My integrations only while `SyncTriggerManager.hasPersistentError` is set (tap clears it and opens the Link Account screen; `SettingsTab` keeps `onNavigateToLinkAccount` for this), and Integrations shows Disconnect for a Hevy/Liftosaur link that still exists. CSV import/export and Health settings stay on the Integrations screen.

## Moving around a workout
The workout list (`WorkoutListSheet`, built by `WorkoutPlan`) is the one place to move between sets of a routine. Back, the header on rest and set summary, and the progress line on Set Ready and the live HUD all open it. It is read-only while a set runs, during a restored rest and while a drop set offer is open. Single Exercise and Just Lift have no list.

- **During rest**, `chooseNextSet` sends `RestTransitionCommand.ChooseNext`, which stores `NormalAdvance.destination` in the saved rest. The clock, the source set and every completion mark stay as they are. `null` follows the routine again and also undoes a queued repeat. Choosing the set just finished queues a repeat.
- **From the summary**, the choice is passed to the rest and applied to its saved plan before the clock starts.
- **A set the user chose never starts itself.** It opens Set Ready even with autoplay on, because its setup can differ. The same happens when rest runs out behind a sheet or dialog: hold it with `setRestHold` for anything that covers the rest screen. An accepted drop set and Single Exercise have no Set Ready to open, so they stay at 0:00 until Skip Rest.
- **A finished set** gets a repeat with its own set number (`prepareChosenSet`), because history collapses attempts that share one.
- **Afterwards** the routine continues forward and passes over finished sets. It never wraps back. The last summary offers the sets not done.
- An exercise is complete when every planned set is done, in any order. Only **Skip Exercise** skips one.
- Back from Set Ready goes to the overview when it is on the back stack. A resumed workout has none, so back opens the list. Starting from the overview resumes the exercise at its first unfinished set.

## Apple Watch workout (iOS)
`iosApp/PhoenixApp/PhoenixWatch` is a watchOS app embedded in the iOS app, bundle ID `$(PHOENIX_APP_BUNDLE_ID).watchkitapp`.
Each Phoenix workout has an id from `PhoenixWorkoutLifecycle` (`WorkoutCoordinator.phoenixWorkout`). It begins when the user enters Set Ready, the workout screen or Just Lift (`EnhancedMainScreen` → `onEnteredWorkout`); entering a screen never cuts a recovery short. The engine calls `setActive` at each set start (starting a workout if none runs and ending any recovery); heart rate until the first set is the baseline (median of the last 60 s, `WorkoutSession.baselineHeartRateBpm`). `finish` (completion, routine complete, End Workout, Stop from Set Ready, leaving Just Lift) starts the 5-minute recovery cooldown and sends `Ended` only after it (`HrmWorkoutHeartRate`, 5.5 min, or when the user stops the cooldown); with no set it ends at once. `end` (reset, `clearLoadedRoutine`, `beginRoutineAbandonmentRuntimeCleanup`, a main tab with no set, Set Ready or loaded routine) ends a running workout at once and leaves a recovery alone; engine `cleanup` ends both. Add a call there for any new start or end path; nothing infers it from workout state.
On `Started(id)`, `AppleWatchWorkout` (iosMain) calls `startWatchApp` with the id in the configuration's `lapLength` (ids are below 2^24 so the value survives float conversion). The watch strips it, mirrors a strength `HKWorkoutSession` to the phone (retrying for about 30 s, and discarding the workout if mirroring never starts), and tags every message with the id. The phone retains each mirrored session from the handoff until it ends or disconnects. Timestamped HR goes into `HrmBleManager.onExternalHeartRate`; a connected strap takes precedence. Samples older than 10 s are dropped and the live value clears after 15 s without one.
`Ended(id)` sends `end(id)`. Any later message for an id that is not the current one gets `end(id)` again, so a lost end or a stale reconnect is ended without touching the current mirror. An end sent with no mirror is also sent to each new handoff or reconnect at once. The watch ignores `end` for other ids, ends and saves the running workout on a launch for a new id, stops itself after 3 h, and recovers its session after a crash (a recovered workout is always saved, never discarded).
The watch screen shows the set in focus: `WorkoutCoordinator.watchSetProgress` (commonMain `WatchSetProgress.kt`) projects coordinator state into a `WatchSetProgress` snapshot (the next set during a rest; countdowns as wall-clock deadlines, deduped within 1.5 s), and `WatchWorkoutTracker.setProgress` sends it as its own message (`set`, with `startedAtMs`) to the current mirror, again to each new or relaunched mirror and with every heartbeat. Its `v` is 1; add fields freely, and bump `v` only for a change an older watch would misread (the watch ignores a `set` with a `v` it does not know). Load is pre-formatted in the user's unit on the phone. The watch taps the wrist when a rest or timed-set countdown runs out. Simulator screenshots: launch the DEBUG watch app with `-PhoenixWatchPreview <screen>` (`WatchSetProgress.preview` in `SetProgress.swift`).
Apple Health: Phoenix always writes its own workout exactly as it does without a watch, and the watch always saves its own. Health may show both; that is intended (losing a workout is worse than a duplicate).
Override the bundle ID with `PHOENIX_APP_BUNDLE_ID`, never `PRODUCT_BUNDLE_IDENTIFIER`, which would also rename the watch app. Mirroring needs real devices: paired simulators launch the watch session but cannot exchange data.

## Releasing the fork

A build using schema 67 cannot reopen schema 68. Keep a schema-68 recovery build available and follow [retained-install recovery](qa/persisted-file-upgrade.md#recovery-across-schema-67-and-68).

The iOS workflows also need a signing profile for the embedded Watch app (`<iOS bundle id>.watchkitapp`): the `WATCH_PROVISION_PROFILE_BASE64` and `WATCH_PROVISIONING_PROFILE_NAME` secrets. They fail without them.

Add `Dead_Hang` as a bodyweight row in the portal `exercise_catalog` before a public mobile release. Verify that mobile sync preserves its exercise ID. The local session classification survives backup and restore. Portal-only sessions use the exercise catalog until the sync contract carries the classification.
