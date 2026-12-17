package com.devil.phoenixproject.data.integration.fitnesshub

import com.devil.phoenixproject.data.auth.sha256
import com.devil.phoenixproject.data.auth.toBase64UrlNoPad
import com.devil.phoenixproject.data.integration.intervals.PersistedBiomechanicsRepDto
import com.devil.phoenixproject.data.integration.intervals.PersistedCompletedSetDto
import com.devil.phoenixproject.data.integration.intervals.PersistedRepMetricDto
import com.devil.phoenixproject.data.integration.intervals.PersistedSessionDto
import com.devil.phoenixproject.data.repository.BiomechanicsRepository
import com.devil.phoenixproject.data.repository.CompletedSetRepository
import com.devil.phoenixproject.data.repository.RepMetricRepository
import com.devil.phoenixproject.data.repository.WorkoutRepository
import com.devil.phoenixproject.database.PhoenixDatabase
import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.WorkoutSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

interface FitnessHubTelemetry {
    /** Qualify recorded reps, completed timers and saved bodyweight intervals. */
    suspend fun revisions(sessions: List<WorkoutSession>): Map<String, String>
    suspend fun encode(session: WorkoutSession, revision: String): String
}

@Serializable
private data class Recording(
    val version: Int = 1,
    val revision: String,
    val session: PersistedSessionDto,
    val completedSets: List<PersistedCompletedSetDto>,
    val repMetrics: List<PersistedRepMetricDto>,
    val repBiomechanics: List<PersistedBiomechanicsRepDto>,
    val samples: List<JsonArray>,
    val phases: List<JsonArray>,
    val beats: List<JsonArray>,
    val ecg: List<JsonArray>,
)

internal class SqlFitnessHubTelemetry(
    database: PhoenixDatabase,
    private val completedSets: CompletedSetRepository,
    private val metrics: RepMetricRepository,
    private val biomechanics: BiomechanicsRepository,
    private val workouts: WorkoutRepository,
) : FitnessHubTelemetry {
    private val queries = database.phoenixDatabaseQueries
    private val json = Json { encodeDefaults = true }

    // Child rows can arrive after the session was saved, without bumping its edit timestamp.
    override suspend fun revisions(sessions: List<WorkoutSession>): Map<String, String> = withContext(Dispatchers.IO) {
        val byId = sessions.associateBy { it.id }
        byId.keys.chunked(500).flatMap { ids ->
            queries.selectHubRevisions(ids).executeAsList()
        }.filter { row ->
            val session = byId.getValue(row.id)
            // Zero-rep bodyweight confirmations save a session without a CompletedSet.
            session.workingReps > 0 || session.totalReps > 0 ||
                (session.duration > 0 && (row.timedCount > 0 || (row.completedCount == 0L && isBodyweightInterval(session))))
        }.associate { row ->
            val session = byId.getValue(row.id)
            check(row.profile_id == session.profileId)
            row.id to listOf(
                1, summaryDigest(session), row.local_sync_generation, row.completedCount, row.repCount,
                row.biomechanicsCount, row.sampleCount, row.phaseCount, row.beatCount, row.ecgCount,
            ).joinToString(".")
        }
    }

    private fun summaryDigest(session: WorkoutSession): String = try {
        // Kotlin's data class hash treats missing recovery and a measured zero alike.
        val summary = json.encodeToString(PersistedSessionDto.from(session))
        sha256(summary.encodeToByteArray()).toBase64UrlNoPad()
    } catch (_: SerializationException) {
        // Keep this set pending. The upload loop handles encoding errors one set at a time.
        "unencodable"
    }

    private fun isBodyweightInterval(session: WorkoutSession): Boolean {
        if (session.routineSessionId == null) return false
        val id = session.exerciseId ?: return false
        val routine = session.routineId?.let { routineId ->
            queries.selectExercisesByRoutine(routineId).executeAsList().firstOrNull { it.exerciseId == id }
        }
        val catalog = queries.selectExerciseById(id).executeAsOneOrNull()
        return Exercise(
            name = session.exerciseName.orEmpty(),
            muscleGroup = "",
            equipment = catalog?.equipment ?: routine?.exerciseEquipment ?: return false,
            isBodyweightOverride = (routine?.isBodyweight ?: catalog?.isBodyweight)?.let { it != 0L },
        ).isBodyweight
    }

    override suspend fun encode(session: WorkoutSession, revision: String): String = withContext(Dispatchers.IO) {
        val id = session.id
        val reps = metrics.getRepMetrics(id)
        // The analytics read treats a decode error as no data. Never acknowledge it as a complete export.
        check(reps.size.toLong() == queries.countRepMetricsBySession(id).executeAsOne())
        val recording = Recording(
            revision = revision,
            session = PersistedSessionDto.from(session),
            completedSets = completedSets.getCompletedSets(id).map { PersistedCompletedSetDto.from(it) },
            repMetrics = reps.map { PersistedRepMetricDto.from(it) },
            repBiomechanics = biomechanics.getRepBiomechanics(id).map { PersistedBiomechanicsRepDto.from(it) },
            samples = queries.selectMetricsBySession(id).executeAsList().map { m ->
                // v1 positional columns follow MetricSample. Omit the optional Polar tail on trainer-only rows.
                val values = listOf(
                    m.timestamp, m.position, m.positionB, m.velocity, m.velocityB, m.load, m.loadB, m.power, m.status,
                    m.heartRateBpm, m.rrIntervalMs, m.torsoPitchDeg, m.torsoRollDeg, m.dynamicAccMg,
                    m.chestAccXMg, m.chestAccYMg, m.chestAccZMg,
                )
                val columns = if (values.subList(9, values.size).all { it == null }) values.take(9) else values
                JsonArray(columns.map { JsonPrimitive(it) })
            },
            phases = queries.selectPhaseStatsBySessionIds(listOf(id)).executeAsList().map { p ->
                JsonArray(listOf(
                    p.timestamp, p.concentricKgAvg, p.concentricKgMax, p.concentricVelAvg, p.concentricVelMax,
                    p.concentricWattAvg, p.concentricWattMax, p.eccentricKgAvg, p.eccentricKgMax,
                    p.eccentricVelAvg, p.eccentricVelMax, p.eccentricWattAvg, p.eccentricWattMax,
                ).map { JsonPrimitive(it) })
            },
            beats = queries.selectPolarBeatSamplesBySession(id).executeAsList().map { b ->
                JsonArray(listOf(
                    JsonPrimitive(b.timestampMs), JsonPrimitive(b.phase), JsonPrimitive(b.hrBpm), JsonPrimitive(b.rrMs),
                    JsonPrimitive(b.rmssdMs), JsonPrimitive(b.torsoPitchDeg), JsonPrimitive(b.torsoRollDeg),
                    JsonPrimitive(b.dynamicAccMg),
                ))
            },
            ecg = queries.selectPolarEcgSegmentsBySession(id).executeAsList().map { e ->
                // Nanoseconds can exceed JavaScript's exact integer range.
                JsonArray(listOf(
                    JsonPrimitive(e.sensorTimestampNs.toString()), JsonPrimitive(e.wallClockTimestampMs),
                    JsonPrimitive(e.phase), JsonPrimitive(e.samplesUvCsv),
                ))
            },
        )
        // A recovery-only Polar update changes the parent without adding samples.
        val current = checkNotNull(workouts.getSession(id))
        check(current == session && revisions(listOf(current))[id] == revision)
        json.encodeToString(recording)
    }
}
