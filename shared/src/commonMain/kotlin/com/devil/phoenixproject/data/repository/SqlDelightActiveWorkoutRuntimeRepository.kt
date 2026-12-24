package com.devil.phoenixproject.data.repository

import com.devil.phoenixproject.database.PhoenixDatabase
import com.devil.phoenixproject.domain.model.currentTimeMillis
import com.devil.phoenixproject.presentation.manager.RestTransitionPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// Version 2 readers delete rejected records they can attribute to a routine. Nest checkpoints
// with a queued step so those readers leave the row alone during a downgrade.
private const val QUEUED_STEP_CHECKPOINT_VERSION = 3

private val RestTransitionPlan?.hasQueuedStep: Boolean
    get() = when (this) {
        is RestTransitionPlan.NormalAdvance -> repeatLast || destination != null
        is RestTransitionPlan.UnresolvedDropOffer -> normalAdvance.hasQueuedStep
        is RestTransitionPlan.Declined -> normalAdvance.hasQueuedStep
        is RestTransitionPlan.AcceptedRetry, null -> false
    }

private val ActiveWorkoutRuntimeDocument.hasQueuedStepData: Boolean
    get() = restTransitionPlan.hasQueuedStep ||
        sourceRackBehaviorOverrides != null || addedSets.values.any { sets -> sets.any { it.isRepeat } }

class SqlDelightActiveWorkoutRuntimeRepository internal constructor(
    database: PhoenixDatabase,
    private val nowEpochMs: () -> Long,
    private val codec: ActiveWorkoutRuntimeJsonCodec,
) : ActiveWorkoutRuntimeRepository {
    private val queries = database.phoenixDatabaseQueries

    constructor(
        database: PhoenixDatabase,
        nowEpochMs: () -> Long = ::currentTimeMillis,
    ) : this(database, nowEpochMs, StrictActiveWorkoutRuntimeJsonCodec)

    override suspend fun discover(
        profileId: String,
        routineId: String,
    ): ActiveWorkoutRuntimeDiscoveryResult = withContext(Dispatchers.IO) {
        queries.selectActiveWorkoutRuntimesByProfile(profileId).executeAsList().forEach { row ->
            val loadResult = decode(row.document_version, row.runtime_json, row.updated_at_epoch_ms)
            val matchesSelectedRoutine = when (loadResult) {
                ActiveWorkoutRuntimeLoadResult.Missing -> false

                is ActiveWorkoutRuntimeLoadResult.Loaded ->
                    loadResult.document.profileId == profileId && loadResult.document.routineId == routineId

                is ActiveWorkoutRuntimeLoadResult.Rejected ->
                    loadResult.attribution?.profileId == profileId &&
                        loadResult.attribution.routineId == routineId
            }
            if (matchesSelectedRoutine) {
                return@withContext ActiveWorkoutRuntimeDiscoveryResult.Found(
                    lookupKey = ActiveWorkoutRuntimeLookupKey(
                        profileId = row.profile_id,
                        routineSessionId = row.routine_session_id,
                    ),
                    loadResult = loadResult,
                )
            }
        }
        ActiveWorkoutRuntimeDiscoveryResult.Missing
    }

    override suspend fun load(
        profileId: String,
        routineSessionId: String,
    ): ActiveWorkoutRuntimeLoadResult = withContext(Dispatchers.IO) {
        val row = queries.selectActiveWorkoutRuntime(profileId, routineSessionId).executeAsOneOrNull()
            ?: return@withContext ActiveWorkoutRuntimeLoadResult.Missing
        decode(row.document_version, row.runtime_json, row.updated_at_epoch_ms)
    }

    override suspend fun replace(
        profileId: String,
        routineSessionId: String,
        document: ActiveWorkoutRuntimeDocument,
    ) = withContext(Dispatchers.IO) {
        require(profileId == document.profileId)
        require(routineSessionId == document.routineSessionId)
        val encoded = codec.encode(document)
        val version = if (document.hasQueuedStepData) QUEUED_STEP_CHECKPOINT_VERSION else document.version
        val payload = if (version == QUEUED_STEP_CHECKPOINT_VERSION) {
            buildJsonObject {
                put("version", version)
                put("document", requireNotNull(codec.parseObject(encoded)))
            }.toString()
        } else encoded
        queries.replaceActiveWorkoutRuntime(
            profile_id = profileId,
            routine_session_id = routineSessionId,
            document_version = version.toLong(),
            runtime_json = payload,
            updated_at_epoch_ms = nowEpochMs(),
        )
        Unit
    }

    override suspend fun delete(profileId: String, routineSessionId: String) = withContext(Dispatchers.IO) {
        queries.deleteActiveWorkoutRuntime(profileId, routineSessionId)
        Unit
    }

    override suspend fun deleteIfRevisionMatches(
        profileId: String,
        routineSessionId: String,
        expectedRevision: ActiveWorkoutRuntimeRowRevision,
    ): Boolean = withContext(Dispatchers.IO) {
        var deleted = false
        queries.transaction {
            val row = queries.selectActiveWorkoutRuntime(profileId, routineSessionId).executeAsOneOrNull()
            if (row != null) {
                val currentRevision = ActiveWorkoutRuntimeRowRevision(
                    documentVersion = row.document_version,
                    updatedAtEpochMs = row.updated_at_epoch_ms,
                    encodedPayloadIdentity = row.runtime_json,
                )
                if (currentRevision == expectedRevision) {
                    queries.deleteActiveWorkoutRuntime(profileId, routineSessionId)
                    deleted = true
                }
            }
        }
        deleted
    }

    private fun decode(
        storedVersion: Long,
        payload: String,
        updatedAtEpochMs: Long,
    ): ActiveWorkoutRuntimeLoadResult {
        val rowRevision = ActiveWorkoutRuntimeRowRevision(
            documentVersion = storedVersion,
            updatedAtEpochMs = updatedAtEpochMs,
            encodedPayloadIdentity = payload,
        )
        val parsed = try {
            codec.parseObject(payload)
                ?: return ActiveWorkoutRuntimeLoadResult.Rejected(
                    ActiveWorkoutRuntimeRejection.CORRUPT_JSON,
                    rowRevision,
                )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            return ActiveWorkoutRuntimeLoadResult.Rejected(
                ActiveWorkoutRuntimeRejection.CORRUPT_JSON,
                rowRevision,
            )
        }
        val nested = parsed["document"] as? JsonObject
        val attribution = parsed.attributionEnvelopeOrNull()
            ?: nested?.takeIf { storedVersion == QUEUED_STEP_CHECKPOINT_VERSION.toLong() }?.attributionEnvelopeOrNull()

        val payloadVersion = try {
            codec.version(parsed)
                ?: return ActiveWorkoutRuntimeLoadResult.Rejected(
                    ActiveWorkoutRuntimeRejection.CORRUPT_JSON,
                    rowRevision,
                    attribution,
                )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            return ActiveWorkoutRuntimeLoadResult.Rejected(
                ActiveWorkoutRuntimeRejection.CORRUPT_JSON,
                rowRevision,
                attribution,
            )
        }

        val isQueuedStepCheckpoint = payloadVersion == QUEUED_STEP_CHECKPOINT_VERSION &&
            nested != null && parsed.size == 2
        if (storedVersion != payloadVersion.toLong() ||
            (payloadVersion != ActiveWorkoutRuntimeDocument.CURRENT_VERSION && !isQueuedStepCheckpoint)
        ) {
            return ActiveWorkoutRuntimeLoadResult.Rejected(
                ActiveWorkoutRuntimeRejection.UNSUPPORTED_VERSION,
                rowRevision,
                attribution,
            )
        }

        return try {
            val document = if (isQueuedStepCheckpoint) {
                require(codec.version(requireNotNull(nested)) == ActiveWorkoutRuntimeDocument.CURRENT_VERSION)
                codec.decode(nested.toString())
            } else codec.decode(payload)
            ActiveWorkoutRuntimeLoadResult.Loaded(document, rowRevision)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            ActiveWorkoutRuntimeLoadResult.Rejected(
                ActiveWorkoutRuntimeRejection.CORRUPT_JSON,
                rowRevision,
                attribution,
            )
        }
    }

    private fun JsonObject.attributionEnvelopeOrNull(): ActiveWorkoutRuntimeAttributionEnvelope? {
        val profileId = requiredNonBlankString("profileId") ?: return null
        val routineId = requiredNonBlankString("routineId") ?: return null
        return ActiveWorkoutRuntimeAttributionEnvelope(
            profileId = profileId,
            routineId = routineId,
            routineSessionId = optionalNonBlankString("routineSessionId"),
            routineExerciseId = optionalNonBlankString("routineExerciseId"),
            sourceExerciseIndex = optionalNonNegativeInt("sourceExerciseIndex"),
            sourceSetIndex = optionalNonNegativeInt("sourceSetIndex"),
        )
    }

    private fun JsonObject.requiredNonBlankString(name: String): String? = (get(name) as? JsonPrimitive)
        ?.takeIf(JsonPrimitive::isString)
        ?.content
        ?.takeIf(String::isNotBlank)

    private fun JsonObject.optionalNonBlankString(name: String): String? = requiredNonBlankString(name)

    private fun JsonObject.optionalNonNegativeInt(name: String): Int? = (get(name) as? JsonPrimitive)
        ?.takeUnless(JsonPrimitive::isString)
        ?.intOrNull
        ?.takeIf { it >= 0 }
}

internal interface ActiveWorkoutRuntimeJsonCodec {
    fun encode(document: ActiveWorkoutRuntimeDocument): String
    fun parseObject(payload: String): JsonObject?
    fun version(document: JsonObject): Int?
    fun decode(payload: String): ActiveWorkoutRuntimeDocument
}

private object StrictActiveWorkoutRuntimeJsonCodec : ActiveWorkoutRuntimeJsonCodec {
    private val json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        coerceInputValues = false
        encodeDefaults = true
        explicitNulls = true
    }

    override fun encode(document: ActiveWorkoutRuntimeDocument): String = json.encodeToString(document)

    override fun parseObject(payload: String): JsonObject? = json.parseToJsonElement(payload) as? JsonObject

    override fun version(document: JsonObject): Int? = document["version"]?.jsonPrimitive?.intOrNull

    override fun decode(payload: String): ActiveWorkoutRuntimeDocument = json.decodeFromString(payload)
}
