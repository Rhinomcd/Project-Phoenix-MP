package com.devil.phoenixproject.data.integration

import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/** Watch heart-rate samples older than this on arrival are dropped. */
internal const val WATCH_HR_MAX_AGE_MS = 10_000L

/** The live watch BPM is cleared when no fresh sample arrives for this long. */
internal const val WATCH_HR_EXPIRY_MS = 15_000L

private const val MAX_RECORDED_WORKOUTS = 20

/**
 * One JSON message on the mirrored session. Every message names the Phoenix [workoutId] it belongs to.
 * Watch → phone: [started] once the watch is recording, then [heartRate] measured at [timeMs].
 * Phone → watch: [end].
 */
@Serializable
internal data class WatchWorkoutMessage(
    val workoutId: Long? = null,
    val started: Boolean? = null,
    val heartRate: Double? = null,
    val timeMs: Long? = null,
    val end: Boolean? = null,
)

/**
 * Pairs each Phoenix workout with the watch workout launched for it, by workout id.
 * Not thread-safe: callers confine it to one thread.
 */
internal class WatchWorkoutTracker<S : Any>(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val launch: (workoutId: Long) -> Unit,
    private val send: (S, WatchWorkoutMessage) -> Unit,
    private val onHeartRate: (Int) -> Unit,
    private val onHeartRateEnded: () -> Unit,
) {
    private var currentId: Long? = null
    private var currentStartMs = 0L
    private var mirror: S? = null
    private val recordedByWatch = ArrayDeque<Long>()
    private var heartRateExpiry: Job? = null

    fun workoutStarted(workoutId: Long) {
        if (workoutId == currentId) return
        currentId?.let(::workoutEnded)
        currentId = workoutId
        currentStartMs = now()
        launch(workoutId)
    }

    fun workoutEnded(workoutId: Long) {
        if (workoutId != currentId) return
        currentId = null
        mirror?.let { send(it, endMessage(workoutId)) }
        mirror = null
        clearHeartRate()
    }

    /** A message from a mirrored watch session, new or reconnected. Its id decides where it belongs. */
    fun receive(session: S, message: WatchWorkoutMessage) {
        val workoutId = message.workoutId ?: return
        if (workoutId !in recordedByWatch) {
            recordedByWatch.addLast(workoutId)
            if (recordedByWatch.size > MAX_RECORDED_WORKOUTS) recordedByWatch.removeFirst()
        }
        if (workoutId != currentId) {
            // A workout Phoenix already ended (its end was lost, or it reconnected): end it again.
            if (mirror === session) detach(session)
            send(session, endMessage(workoutId))
            return
        }
        mirror = session
        forwardHeartRate(message)
    }

    fun detach(session: S) {
        if (mirror !== session) return
        mirror = null
        clearHeartRate()
    }

    /** True when the watch recorded [workoutId], so it saves that workout to Apple Health and Phoenix must not. */
    fun recordedByWatch(workoutId: Long): Boolean = workoutId in recordedByWatch

    private fun endMessage(workoutId: Long) = WatchWorkoutMessage(workoutId = workoutId, end = true)

    private fun forwardHeartRate(message: WatchWorkoutMessage) {
        val bpm = message.heartRate ?: return
        val sampledAt = message.timeMs ?: return
        if (sampledAt < currentStartMs || now() - sampledAt > WATCH_HR_MAX_AGE_MS) return
        onHeartRate(bpm.roundToInt())
        heartRateExpiry?.cancel()
        heartRateExpiry = scope.launch {
            delay(WATCH_HR_EXPIRY_MS)
            onHeartRateEnded()
        }
    }

    private fun clearHeartRate() {
        heartRateExpiry?.cancel()
        heartRateExpiry = null
        onHeartRateEnded()
    }
}
