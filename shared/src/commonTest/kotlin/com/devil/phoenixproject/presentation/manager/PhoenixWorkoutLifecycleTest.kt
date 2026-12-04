package com.devil.phoenixproject.presentation.manager

import com.devil.phoenixproject.domain.model.WorkoutState
import com.devil.phoenixproject.testutil.DWSMTestHarness
import com.devil.phoenixproject.testutil.WorkoutStateFixtures.setReadyDWSM
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class PhoenixWorkoutLifecycleTest {
    private fun TestScope.record(lifecycle: PhoenixWorkoutLifecycle): List<PhoenixWorkoutEvent> {
        val events = mutableListOf<PhoenixWorkoutEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { lifecycle.events.toList(events) }
        return events
    }

    // ---- Lifecycle ----

    @Test
    fun eachWorkoutGetsANewIdAndEndsOnce() = runTest {
        var clock = 5_000L
        val lifecycle = PhoenixWorkoutLifecycle(clock = { clock })
        val events = record(lifecycle)

        lifecycle.begin(justLift = false)
        lifecycle.begin(justLift = false) // the next set of the same workout
        lifecycle.end()
        lifecycle.end()
        lifecycle.begin(justLift = false) // started in the same millisecond
        lifecycle.end()

        assertEquals(
            listOf(
                PhoenixWorkoutEvent.Started(5_000L),
                PhoenixWorkoutEvent.Ended(5_000L),
                PhoenixWorkoutEvent.Started(5_001L),
                PhoenixWorkoutEvent.Ended(5_001L),
            ),
            events,
        )
        assertEquals(5_001L, lifecycle.latestWorkoutId, "exports after the end still belong to the last workout")
    }

    @Test
    fun leavingJustLiftEndsOnlyAJustLiftWorkout() = runTest {
        val lifecycle = PhoenixWorkoutLifecycle(clock = { 1L })
        val events = record(lifecycle)

        lifecycle.begin(justLift = false)
        lifecycle.endJustLift()
        assertEquals(1, events.size)

        lifecycle.end()
        lifecycle.begin(justLift = true)
        lifecycle.endJustLift()
        assertIs<PhoenixWorkoutEvent.Ended>(events.last())
        assertEquals(4, events.size)
    }

    // ---- Engine ----

    @Test
    fun backingOutDuringInitializingNeverStartsAWorkout() = runTest {
        val harness = DWSMTestHarness(this)
        val events = record(harness.dwsm.coordinator.phoenixWorkout)
        harness.fakeBleRepo.simulateConnect("Vee_Test")

        harness.dwsm.startWorkout(skipCountdown = false)
        harness.dwsm.resetForNewWorkout()
        advanceUntilIdle()

        assertTrue(events.isEmpty(), "Initializing then Idle must not start a watch workout: $events")
        harness.cleanup()
    }

    @Test
    fun setReadyAloneNeverStartsAWorkout() = runTest {
        val harness = setReadyDWSM()
        val events = record(harness.dwsm.coordinator.phoenixWorkout)

        harness.dwsm.exitRoutineFlow()
        advanceUntilIdle()

        assertTrue(events.isEmpty(), "Set Ready then exit must not start a watch workout: $events")
        harness.cleanup()
    }

    @Test
    fun theCountdownStartsTheWorkoutAndEndWorkoutEndsIt() = runTest {
        val harness = DWSMTestHarness(this)
        val events = record(harness.dwsm.coordinator.phoenixWorkout)
        harness.fakeBleRepo.simulateConnect("Vee_Test")

        harness.dwsm.startWorkout(skipCountdown = false)
        advanceTimeBy(1_000)
        runCurrent()
        assertIs<WorkoutState.Countdown>(harness.dwsm.coordinator.workoutState.value)
        val started = assertIs<PhoenixWorkoutEvent.Started>(events.single())

        harness.dwsm.stopWorkout(exitingWorkout = true)
        advanceUntilIdle()

        assertEquals(listOf(started, PhoenixWorkoutEvent.Ended(started.workoutId)), events)
        harness.cleanup()
    }

    @Test
    fun endWorkoutThenAnImmediateNewWorkoutAreTwoWorkouts() = runTest {
        val harness = DWSMTestHarness(this)
        val events = record(harness.dwsm.coordinator.phoenixWorkout)
        harness.fakeBleRepo.simulateConnect("Vee_Test")
        harness.dwsm.startWorkout(skipCountdown = true)
        advanceUntilIdle()

        harness.dwsm.stopWorkout(exitingWorkout = true)
        advanceUntilIdle()
        harness.dwsm.startWorkout(skipCountdown = true)
        advanceUntilIdle()

        assertEquals(3, events.size, "$events")
        val first = assertIs<PhoenixWorkoutEvent.Started>(events[0])
        assertEquals(PhoenixWorkoutEvent.Ended(first.workoutId), events[1])
        val second = assertIs<PhoenixWorkoutEvent.Started>(events[2])
        assertNotEquals(first.workoutId, second.workoutId)
        harness.cleanup()
    }
}
