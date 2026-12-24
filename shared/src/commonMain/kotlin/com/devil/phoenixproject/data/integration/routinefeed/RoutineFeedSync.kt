package com.devil.phoenixproject.data.integration.routinefeed

import co.touchlab.kermit.Logger
import com.devil.phoenixproject.data.auth.sha256
import com.devil.phoenixproject.data.repository.ActiveProfileContext
import com.devil.phoenixproject.data.repository.ExerciseRepository
import com.devil.phoenixproject.data.repository.RoutineCsvImportConflictException
import com.devil.phoenixproject.data.repository.UserProfileRepository
import com.devil.phoenixproject.data.repository.WorkoutRepository
import com.devil.phoenixproject.domain.csv.RoutineCsvCodec
import com.devil.phoenixproject.domain.csv.RoutineCsvImportMode
import com.devil.phoenixproject.domain.csv.RoutineCsvImportPlanner
import com.devil.phoenixproject.domain.csv.RoutineCsvParseResult
import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.currentTimeMillis
import com.russhwolf.settings.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Last finished check of the feed. [lastError] is null after a check that reached GitHub. */
data class RoutineFeedStatus(
    val configured: Boolean = false,
    val lastCheckMs: Long? = null,
    val routinesUpdated: Int = 0,
    /** Unchanged files with an invalid row, missing exercise, size limit or unresolved retry conflict. */
    val rejectedFiles: Int = 0,
    val lastError: RoutineFeedError? = null,
    val syncing: Boolean = false,
)

enum class RoutineFeedError { OFFLINE_OR_GITHUB, CONFIGURATION, FAILED }

@Serializable
private data class PendingRetry(
    val path: String,
    val sha: String,
    val routineIds: Set<String>,
    val completeFile: Boolean,
)

class RoutineFeedSync(
    private val config: RoutineFeedConfig?,
    private val client: RoutineFeedClient,
    private val workoutRepository: WorkoutRepository,
    private val exerciseRepository: ExerciseRepository,
    private val userProfileRepository: UserProfileRepository,
    private val settings: Settings,
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val planner = RoutineCsvImportPlanner()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _status = MutableStateFlow(loadStatus())
    val status: StateFlow<RoutineFeedStatus> = _status.asStateFlow()
    private val _scheduledDates = MutableStateFlow(loadScheduledDates())

    /** Profile id → routine id → the date in the name of the feed file that last wrote that routine. */
    val scheduledDates: StateFlow<Map<String, Map<String, LocalDate>>> = _scheduledDates.asStateFlow()

    /** For the Settings button: the check outlives the screen that started it. */
    fun syncInBackground() {
        scope.launch { syncOnce() }
    }

    suspend fun syncOnce() {
        val config = config ?: return
        val profileId = activeProfileId() ?: return
        if (!mutex.tryLock()) return
        _status.value = _status.value.copy(syncing = true)
        var updated = 0
        var rejectedCount = _status.value.rejectedFiles
        var error: RoutineFeedError? = null
        var finished = false
        try {
            val recorded = Json.decodeFromString<Map<String, Map<String, String>>>(settings.getString(SETTINGS_KEY, "{}"))
            val shaByPath = recorded[profileId].orEmpty().toMutableMap()
            val recordedRejected = Json.decodeFromString<Map<String, Map<String, String>>>(settings.getString(REJECTED_KEY, "{}"))
            val listing = client.list(config)
            // Keep rejections only while the same file revision is in the feed.
            val rejectedByPath = recordedRejected[profileId].orEmpty()
                .filter { (path, sha) -> listing.any { it.path == path && it.sha == sha } }
                .toMutableMap()
            fun checkpoint(path: String, sha: String, imported: Boolean) {
                // Keep a rejected revision protected until its processed SHA is durable.
                if (!imported) {
                    rejectedByPath[path] = sha
                    settings.putString(REJECTED_KEY, Json.encodeToString(recordedRejected + (profileId to rejectedByPath.toMap())))
                }
                shaByPath[path] = sha
                settings.putString(SETTINGS_KEY, Json.encodeToString(recorded + (profileId to shaByPath.toMap())))
                if (imported) {
                    rejectedByPath.remove(path)
                    settings.putString(REJECTED_KEY, Json.encodeToString(recordedRejected + (profileId to rejectedByPath.toMap())))
                }
            }
            // Builds before rejection tracking recorded SHAs without an outcome. Re-check those
            // files once, classify only, so an earlier rejection isn't reported as up to date.
            val classified = settings.getString(CLASSIFIED_KEY, "").split(',').filter { it.isNotEmpty() }.toSet()
            val legacyUnclassified = profileId !in classified
            // Builds before scheduled dates recorded none. Re-plan every file once, classify only, to date its routines.
            val datedProfiles = settings.getString(DATED_KEY, "").split(',').filter { it.isNotEmpty() }.toSet()
            val undated = profileId !in datedProfiles
            val allDates = Json.decodeFromString<Map<String, Map<String, String>>>(settings.getString(DATES_KEY, "{}"))
            val dateByRoutineId = allDates[profileId].orEmpty().toMutableMap()
            // A create-only retry allocates fresh UUIDs. If SQLite committed before
            // Settings saved the dates, only those IDs can prove which rows we added.
            val retryKey = PENDING_RETRY_PREFIX + profileId
            settings.getStringOrNull(retryKey)?.let { encoded ->
                val pending = try {
                    Json.decodeFromString<PendingRetry>(encoded)
                } catch (_: SerializationException) {
                    Logger.w { "Routine feed: ignoring unreadable retry record" }
                    settings.remove(retryKey)
                    return@let
                }
                val headers = workoutRepository.getRoutineHeaders(profileId)
                if (activeProfileId() != profileId) return
                val saved = headers.mapTo(mutableSetOf()) { it.id }
                // The GitHub path keeps the original filename even when that revision leaves the feed.
                scheduledDateOf(pending.path.substringAfterLast('/'))?.let { date ->
                    pending.routineIds.filter { it in saved }.forEach { dateByRoutineId.getOrPut(it) { date.toString() } }
                    settings.putString(DATES_KEY, Json.encodeToString(allDates + (profileId to dateByRoutineId.toMap())))
                }
                if (rejectedByPath[pending.path] == pending.sha && pending.completeFile && saved.containsAll(pending.routineIds)) {
                    checkpoint(pending.path, pending.sha, imported = true)
                }
                settings.remove(retryKey)
            }
            val rejectedLibraryKey = "routine_feed_rejected_library_$profileId"
            val needsPlanning = legacyUnclassified || undated || rejectedByPath.isNotEmpty() ||
                listing.any { shaByPath[it.path] != it.sha }
            // Resolve and fingerprint the same snapshot. A repaired row can become available
            // without a bundle change, even after a partial import in an older build.
            val library = if (needsPlanning) installedLibrary() else emptyList()
            val libraryRevision by lazy { exerciseLibraryRevision(library) }
            val retryRejected = rejectedByPath.isNotEmpty() && settings.getString(rejectedLibraryKey, "") != libraryRevision
            val pending = listing.filter {
                shaByPath[it.path] != it.sha || legacyUnclassified || undated || (retryRejected && it.path in rejectedByPath)
            }.sortedBy { it.name }
            val fetched = pending.mapNotNull { entry ->
                val content = try {
                    client.fetch(config, entry)
                } catch (e: RoutineFeedFailure) {
                    if (e.kind != RoutineFeedFailureKind.TOO_LARGE) {
                        // An optional catalog retry must not block new or revised routines.
                        if (rejectedByPath[entry.path] != entry.sha) throw e
                        error = e.feedError()
                        return@mapNotNull null
                    }
                    Logger.w { "Routine feed ${entry.name}: CSV exceeds the import size limit" }
                    null
                }
                entry to content
            }
            for ((entry, content) in fetched) {
                if (activeProfileId() != profileId) return
                var imported = false
                if (content != null) {
                    when (val parsed = RoutineCsvCodec.parse(content)) {
                        is RoutineCsvParseResult.Invalid -> Logger.w { "Routine feed ${entry.name}: ${parsed.issues}" }
                        is RoutineCsvParseResult.Parsed -> {
                            val plan = planner.plan(
                                drafts = parsed.routines,
                                mode = RoutineCsvImportMode.OVERWRITE_MATCHING,
                                profileId = profileId,
                                existingRoutines = workoutRepository.getRoutineHeaders(profileId),
                                existingGroups = workoutRepository.getRoutineGroupsSnapshot(profileId),
                                exerciseLibrary = library,
                                nowMs = currentTimeMillis(),
                            )
                            if (activeProfileId() != profileId) return
                            if (plan.warnings.isNotEmpty()) {
                                Logger.w { "Routine feed ${entry.name}: ${plan.warnings}" }
                            }
                            val date = scheduledDateOf(entry.name)?.toString()
                            val retry = rejectedByPath[entry.path] == entry.sha
                            if (!plan.canCommit) {
                                Logger.w { "Routine feed ${entry.name}: ${plan.issues}" }
                            } else if (!retry && shaByPath[entry.path] == entry.sha) {
                                if (date != null) {
                                    plan.writes.forEach { dateByRoutineId.getOrPut(it.id) { date } }
                                }
                                imported = true
                            } else {
                                // A rejected SHA has no accepted revision to replace. Only an
                                // actual file change authorizes overwriting a matching routine.
                                val writes = if (retry) plan.writes.filterNot { it.id in plan.overwriteRoutineIds } else plan.writes
                                if (writes.isNotEmpty()) {
                                    val groups = writes.mapNotNull { it.groupId }.toSet()
                                    if (retry) {
                                        val intent = PendingRetry(
                                            entry.path, entry.sha, writes.map { it.id }.toSet(), writes.size == plan.writes.size,
                                        )
                                        settings.putString(retryKey, Json.encodeToString(intent))
                                    }
                                    try {
                                        workoutRepository.commitRoutineCsvImport(
                                            profileId = profileId,
                                            newGroups = plan.newGroups.filter { it.id in groups },
                                            routines = writes,
                                            overwriteRoutineIds = if (retry) emptySet() else plan.overwriteRoutineIds,
                                            createOnly = retry,
                                        )
                                    } catch (conflict: RoutineCsvImportConflictException) {
                                        if (!retry) throw conflict
                                        settings.remove(retryKey)
                                        Logger.w { "Routine feed ${entry.name}: conflicting edit, kept file rejected" }
                                        continue
                                    }
                                    for (routine in writes) {
                                        if (date != null) dateByRoutineId[routine.id] = date else dateByRoutineId.remove(routine.id)
                                    }
                                    updated += writes.size
                                }
                                imported = writes.size == plan.writes.size
                                if (!imported) Logger.w { "Routine feed ${entry.name}: kept existing matching routines" }
                            }
                        }
                    }
                }
                settings.putString(DATES_KEY, Json.encodeToString(allDates + (profileId to dateByRoutineId.toMap())))
                checkpoint(entry.path, entry.sha, imported)
                settings.remove(retryKey)
            }
            // Only a complete pass marks the profile classified; an interrupted one runs again.
            settings.putString(REJECTED_KEY, Json.encodeToString(recordedRejected + (profileId to rejectedByPath.toMap())))
            if (legacyUnclassified) settings.putString(CLASSIFIED_KEY, (classified + profileId).joinToString(","))
            if (undated) settings.putString(DATED_KEY, (datedProfiles + profileId).joinToString(","))
            rejectedCount = rejectedByPath.size
            if (rejectedCount == 0 || error != null) settings.remove(rejectedLibraryKey)
            else settings.putString(rejectedLibraryKey, libraryRevision)
            finished = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: RoutineFeedFailure) {
            Logger.w { "Routine feed stopped: ${e.kind}" }
            error = e.feedError()
            finished = true
        } catch (e: Exception) {
            Logger.w(e) { "Routine feed stopped before completion" }
            error = RoutineFeedError.FAILED
            finished = true
        } finally {
            try {
                // A profile switch mid-run is not a result; keep the previous one on screen.
                _scheduledDates.value = loadScheduledDates()
                _status.value = if (finished) recordStatus(updated, rejectedCount, error) else _status.value.copy(syncing = false)
            } finally {
                mutex.unlock()
            }
        }
    }

    private fun RoutineFeedFailure.feedError() =
        if (kind == RoutineFeedFailureKind.CONFIGURATION) RoutineFeedError.CONFIGURATION else RoutineFeedError.OFFLINE_OR_GITHUB

    private suspend fun installedLibrary(): List<Exercise> {
        try {
            exerciseRepository.importExercises().getOrThrow()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Routine feed using the installed exercise library until refresh succeeds" }
        }
        return exerciseRepository.getAllExercises().first()
    }

    private fun exerciseLibraryRevision(library: List<Exercise>): String {
        val identities = library.map { it.id to it.name }.sortedBy { it.first }
        return sha256(Json.encodeToString(identities).encodeToByteArray()).toHexString()
    }

    private fun recordStatus(updated: Int, rejected: Int, error: RoutineFeedError?): RoutineFeedStatus {
        val status = RoutineFeedStatus(
            configured = true,
            lastCheckMs = nowMs(),
            routinesUpdated = updated,
            rejectedFiles = rejected,
            lastError = error,
        )
        try {
            settings.putLong(KEY_LAST_CHECK, status.lastCheckMs ?: 0L)
            settings.putInt(KEY_UPDATED, updated)
            settings.putInt(KEY_REJECTED, rejected)
            settings.putString(KEY_ERROR, error?.name.orEmpty())
        } catch (e: Exception) {
            // The on-screen status still updates; only a relaunch would show the older one.
            Logger.w(e) { "Routine feed status not saved" }
        }
        return status
    }

    private fun loadStatus() = RoutineFeedStatus(
        configured = config != null,
        lastCheckMs = settings.getLong(KEY_LAST_CHECK, 0L).takeIf { it > 0 },
        routinesUpdated = settings.getInt(KEY_UPDATED, 0),
        rejectedFiles = settings.getInt(KEY_REJECTED, 0),
        lastError = settings.getString(KEY_ERROR, "").let { name -> RoutineFeedError.entries.firstOrNull { it.name == name } },
    )

    private fun loadScheduledDates(): Map<String, Map<String, LocalDate>> = try {
        Json.decodeFromString<Map<String, Map<String, String>>>(settings.getString(DATES_KEY, "{}"))
            .mapValues { (_, dates) -> dates.mapNotNull { (id, date) -> parseDate(date)?.let { id to it } }.toMap() }
    } catch (e: Exception) {
        Logger.w(e) { "Routine feed scheduled dates unreadable" }
        emptyMap()
    }

    private fun activeProfileId(): String? =
        (userProfileRepository.activeProfileContext.value as? ActiveProfileContext.Ready)?.profile?.id

    companion object {
        internal const val PENDING_RETRY_PREFIX = "routine_feed_pending_retry_"
        const val SETTINGS_KEY = "routine_feed_imported_sha_by_path"
        const val KEY_LAST_CHECK = "routine_feed_last_check_ms"
        const val KEY_UPDATED = "routine_feed_last_routines_updated"
        const val KEY_ERROR = "routine_feed_last_error"
        const val KEY_REJECTED = "routine_feed_last_rejected_files"
        const val REJECTED_KEY = "routine_feed_rejected_sha_by_path"
        const val CLASSIFIED_KEY = "routine_feed_rejections_classified_profiles"
        const val DATES_KEY = "routine_feed_scheduled_date_by_routine_id"
        const val DATED_KEY = "routine_feed_dated_profiles"

        private val DATED_FILE_NAME = Regex("""^(\d{4}-\d{2}-\d{2})-""")

        /** `2026-12-09-full-body.csv` → 2026-12-09; null when the file name doesn't start with a date. */
        fun scheduledDateOf(fileName: String): LocalDate? =
            DATED_FILE_NAME.find(fileName)?.groupValues?.get(1)?.let(::parseDate)

        private fun parseDate(iso: String): LocalDate? = try {
            LocalDate.parse(iso)
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}
