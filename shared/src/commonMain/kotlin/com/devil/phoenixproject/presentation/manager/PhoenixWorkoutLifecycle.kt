package com.devil.phoenixproject.presentation.manager

import com.devil.phoenixproject.domain.model.currentTimeMillis
import kotlin.concurrent.Volatile
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** A Phoenix workout began or ended. Each workout has its own [workoutId]. */
internal sealed interface PhoenixWorkoutEvent {
    val workoutId: Long

    data class Started(override val workoutId: Long) : PhoenixWorkoutEvent

    data class Ended(override val workoutId: Long) : PhoenixWorkoutEvent
}

/**
 * One Phoenix workout, from the countdown of its first set (the set start when there is no countdown)
 * to completion, End Workout, or abandonment. The engine reports those moments explicitly; [events]
 * delivers them in order and never conflates them, unlike workout state.
 */
internal class PhoenixWorkoutLifecycle(private val clock: () -> Long = ::currentTimeMillis) {
    private val lock = reentrantLock()
    private val _events = MutableSharedFlow<PhoenixWorkoutEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<PhoenixWorkoutEvent> = _events.asSharedFlow()

    private var runningId: Long? = null
    private var runningJustLift = false

    /** The running workout, or the last one after it ended. Health exports are attributed to it. */
    @Volatile
    var latestWorkoutId: Long? = null
        private set

    /** A set is starting. Starts a workout unless one is running. */
    fun begin(justLift: Boolean): Unit = lock.withLock {
        if (runningId != null) return
        // Wall-clock ms: unique per workout and exact as a Double, which is how it travels to the watch.
        val id = maxOf(clock(), (latestWorkoutId ?: 0L) + 1)
        runningId = id
        runningJustLift = justLift
        latestWorkoutId = id
        _events.tryEmit(PhoenixWorkoutEvent.Started(id))
    }

    fun end(): Unit = lock.withLock {
        val id = runningId ?: return
        runningId = null
        _events.tryEmit(PhoenixWorkoutEvent.Ended(id))
    }

    /** The user left Just Lift. Just Lift has no completion, so this ends its workout. */
    fun endJustLift(): Unit = lock.withLock {
        if (runningJustLift) end()
    }
}
