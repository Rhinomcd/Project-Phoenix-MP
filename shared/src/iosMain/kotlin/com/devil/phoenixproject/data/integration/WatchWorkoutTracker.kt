package com.devil.phoenixproject.data.integration

import com.devil.phoenixproject.domain.model.RoutineFlowState
import com.devil.phoenixproject.domain.model.WorkoutState
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/** How long Phoenix may leave its session between sets (outside Set Ready) before the watch workout ends. */
internal const val WATCH_END_DEBOUNCE_MS = 5_000L

/** How long after Phoenix ends a workout it waits for the watch to report what it saved. */
internal const val WATCH_OUTCOME_TIMEOUT_MS = 120_000L

/** How often the phone tells a running watch workout that Phoenix still wants it. The watch ends itself after 10 min without. */
internal const val WATCH_KEEPALIVE_MS = 60_000L

/** Watch heart-rate samples older than this on arrival are dropped. */
internal const val WATCH_HR_MAX_AGE_MS = 10_000L

/** The live watch BPM is cleared when no fresh sample arrives for this long. */
internal const val WATCH_HR_EXPIRY_MS = 15_000L

/** Tolerance for the watch and phone clocks when matching a watch session to the Phoenix workout that launched it. */
internal const val WATCH_CLOCK_SLACK_MS = 2_000L

private const val MAX_HISTORY = 20

/**
 * One JSON message on the mirrored session.
 * Watch → phone: [heartRate] at [timeMs]; when its workout ends, [saved] with the session's [startMs]..[endMs].
 * Phone → watch: [end], or [active] as a keepalive.
 */
@Serializable
internal data class WatchWorkoutMessage(
    val heartRate: Double? = null,
    val timeMs: Long? = null,
    val saved: Boolean? = null,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val end: Boolean? = null,
    val active: Boolean? = null,
)

/**
 * Whether Phoenix wants a watch workout running.
 * It starts at the first set (so backing out of Set Ready never starts one), stays on between sets and
 * on Set Ready, ends at once when a workout or routine completes, and ends [WATCH_END_DEBOUNCE_MS]
 * after any other exit, so a brief state gap between sets does not end it.
 */
internal fun watchWorkoutActivity(
    workoutState: Flow<WorkoutState>,
    routineFlowState: Flow<RoutineFlowState>,
    inWorkoutSession: Flow<Boolean>,
): Flow<Boolean> = channelFlow {
    var active = false
    combine(workoutState, routineFlowState, inWorkoutSession, ::watchSignal)
        .distinctUntilChanged()
        .collectLatest { signal ->
            val next = when (signal) {
                WatchSignal.InSet -> true
                WatchSignal.BetweenSets -> active
                WatchSignal.Finished -> false
                WatchSignal.Left -> {
                    if (active) delay(WATCH_END_DEBOUNCE_MS)
                    false
                }
            }
            if (next != active) {
                active = next
                send(next)
            }
        }
}

private enum class WatchSignal { InSet, BetweenSets, Finished, Left }

private fun watchSignal(state: WorkoutState, flow: RoutineFlowState, inSession: Boolean): WatchSignal = when {
    state is WorkoutState.Completed || state is WorkoutState.RoutineComplete || flow is RoutineFlowState.Complete ->
        WatchSignal.Finished
    state !is WorkoutState.Idle -> WatchSignal.InSet
    inSession -> WatchSignal.BetweenSets
    else -> WatchSignal.Left
}

/** One Phoenix workout that wanted a watch workout. */
internal class WatchRun(val startMs: Long) {
    var endMs: Long? = null
        internal set

    /** Completes when the watch reported this run's outcome, could not be launched, or stopped answering. */
    internal val settled = CompletableDeferred<Unit>()
}

/**
 * Pairs Phoenix workouts with the mirrored watch sessions of type [S] they launch.
 * Not thread-safe: callers confine it to one thread.
 */
internal class WatchWorkoutTracker<S : Any>(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val send: (S, WatchWorkoutMessage) -> Unit,
    private val onHeartRate: (Int) -> Unit,
    private val onHeartRateEnded: () -> Unit,
) {
    private val runs = ArrayDeque<WatchRun>()
    private val savedWorkouts = ArrayDeque<LongRange>()
    private var mirrored: S? = null
    private var mirroredStartMs = 0L
    private var keepAlive: Job? = null
    private var heartRateExpiry: Job? = null

    private val current: WatchRun? get() = runs.lastOrNull()?.takeIf { it.endMs == null }

    val wanted: Boolean get() = current != null

    /** Phoenix started a workout; the caller launches the watch app and reports [launchFailed] if it could not. */
    fun start(): WatchRun {
        current?.let { return it }
        val run = WatchRun(now())
        runs.addLast(run)
        if (runs.size > MAX_HISTORY) runs.removeFirst()
        keepAlive = scope.launch {
            while (true) {
                delay(WATCH_KEEPALIVE_MS)
                mirrored?.takeIf(::isCurrent)?.let { send(it, WatchWorkoutMessage(active = true)) }
            }
        }
        return run
    }

    fun launchFailed(run: WatchRun) {
        run.settled.complete(Unit)
    }

    fun end() {
        val run = current ?: return
        run.endMs = now()
        keepAlive?.cancel()
        mirrored?.let { send(it, WatchWorkoutMessage(end = true)) }
        clearHeartRate()
        scope.launch {
            delay(WATCH_OUTCOME_TIMEOUT_MS)
            run.settled.complete(Unit)
        }
    }

    /** A mirrored session arrived, either new or reconnecting. One from an earlier or ended workout is told to end. */
    fun attach(session: S, startMs: Long?) {
        mirrored = session
        mirroredStartMs = startMs ?: now()
        if (!isCurrent(session)) send(session, WatchWorkoutMessage(end = true))
    }

    fun detach(session: S) {
        if (mirrored !== session) return
        mirrored = null
        clearHeartRate()
    }

    fun receive(session: S, message: WatchWorkoutMessage) {
        if (message.heartRate != null && session === mirrored) {
            // The watch is still recording a workout Phoenix no longer wants: ask again until it stops.
            if (!isCurrent(session)) send(session, WatchWorkoutMessage(end = true)) else forwardHeartRate(message)
        }
        if (message.saved != null) settle(message)
    }

    /**
     * True when the watch saved a workout covering at least 90% of [startMs]..[endMs], so Phoenix must not
     * save its own. Waits until every watch workout that could overlap that range has reported or timed out.
     */
    suspend fun savedWorkoutCovers(startMs: Long, endMs: Long): Boolean {
        runs.filter { it.startMs <= endMs && (it.endMs ?: Long.MAX_VALUE) >= startMs }
            .forEach { it.settled.await() }
        val duration = endMs - startMs
        return savedWorkouts.any { saved ->
            val overlap = min(saved.last, endMs) - max(saved.first, startMs)
            overlap > 0 && overlap * 10 >= duration * 9
        }
    }

    private fun isCurrent(session: S): Boolean {
        val run = current ?: return false
        return session === mirrored && mirroredStartMs >= run.startMs - WATCH_CLOCK_SLACK_MS
    }

    private fun forwardHeartRate(message: WatchWorkoutMessage) {
        val bpm = message.heartRate ?: return
        val sampledAt = message.timeMs ?: return
        val run = current ?: return
        if (sampledAt < run.startMs || now() - sampledAt > WATCH_HR_MAX_AGE_MS) return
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

    /** The watch reported how its workout ended; it belongs to the run that launched it. */
    private fun settle(message: WatchWorkoutMessage) {
        val startMs = message.startMs ?: return
        val endMs = message.endMs ?: return
        if (message.saved == true) {
            savedWorkouts.addLast(startMs..endMs)
            if (savedWorkouts.size > MAX_HISTORY) savedWorkouts.removeFirst()
        }
        runs.lastOrNull { it.startMs - WATCH_CLOCK_SLACK_MS <= startMs }?.settled?.complete(Unit)
    }
}
