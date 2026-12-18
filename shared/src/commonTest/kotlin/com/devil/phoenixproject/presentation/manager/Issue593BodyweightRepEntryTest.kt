package com.devil.phoenixproject.presentation.manager

import com.devil.phoenixproject.data.ble.HrmBleManager
import com.devil.phoenixproject.domain.model.EccentricLoad
import com.devil.phoenixproject.domain.model.EchoLevel
import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.HapticEvent
import com.devil.phoenixproject.domain.model.ProgramMode
import com.devil.phoenixproject.domain.model.RackLoadAdjustment
import com.devil.phoenixproject.domain.model.RepCount
import com.devil.phoenixproject.domain.model.Routine
import com.devil.phoenixproject.domain.model.RoutineExercise
import com.devil.phoenixproject.domain.model.WorkoutMetric
import com.devil.phoenixproject.domain.model.WorkoutState
import com.devil.phoenixproject.testutil.DWSMTestHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Issue #593: Custom bodyweight+equipment routine absent from Analytics;
 * Recent Activity shows 0 reps. Reporter: KB Swings routine with KB
 * equipment load, 3 sets, reps mode (duration == null), v0.9.2 on
 * Android 17 / Pixel 9 XL. Completed routine surfaced in Home Recent
 * Activity as "0 reps · 11.0 lbs" rows but disappeared from Analytics
 * under every time filter.
 *
 * Root cause: `ActiveSessionEngine.handleSetCompletion` only
 * prompted for bodyweight rep entry when the routine exercise had
 * `duration > 0`. Default-reps-mode routine exercises leave
 * `duration == null`, so the 30-second bodyweight fallback timer
 * auto-completed every set and `saveWorkoutSession()` persisted
 * `workingReps=0, totalReps=0`. PR #592's
 * `selectHistoryVisibleSessions` filter then excluded the entire
 * routine from Analytics, while Home Recent Activity still showed
 * the misleading "0 reps · <load>" rows.
 *
 * Fix: extend the rep-entry gate so it fires for any routine
 * bodyweight set whose reps have not been confirmed via the
 * rep-entry dialog — not only when `currentExercise.duration > 0`.
 * The recursion guard (`bodyweightCompletionVariantOverride`)
 * ensures `confirmBodyweightSetResult` -> `handleSetCompletion`
 * falls through to save.
 *
 * Regression coverage:
 *  - Bodyweight routine with `duration == null` (KB Swings / KB load)
 *    enters `WorkoutState.BodyweightRepEntry` on first set completion
 *    instead of silently saving zero reps.
 *  - After user confirms reps, the second `handleSetCompletion`
 *    falls through to `saveWorkoutSession()` and persists
 *    `workingReps > 0` and `totalReps > 0` rows so the routine
 *    shows up in `groupedWorkoutHistory`.
 *  - Bodyweight routine with `duration > 0` (existing PR #592 path)
 *    continues to enter the rep-entry dialog.
 *  - Cable / non-bodyweight routines are never routed into the
 *    bodyweight rep-entry dialog.
 */
class Issue593BodyweightRepEntryTest {

    /**
     * Custom KB Swings exercise: empty `equipment` means it has no
     * cable accessory, so `isBodyweight` is true even with KB load
     * added through the routine editor.
     */
    private val kbSwings = Exercise(
        name = "KB Swings",
        muscleGroup = "Full Body",
        muscleGroups = "Full Body,Glutes,Hamstrings",
        equipment = "",
        id = "kb-swing-custom-001",
        isCustom = true,
    )

    private fun kbSwingsRoutine(
        setsPerExercise: Int = 3,
        duration: Int? = null,
        weightKg: Float = 11.0f,
        repsPerSet: Int = 10,
    ): Routine = Routine(
        id = "kb-routine",
        name = "KB Swings Routine",
        exercises = listOf(
            RoutineExercise(
                id = "re-kb-0",
                exercise = kbSwings,
                orderIndex = 0,
                setReps = List(setsPerExercise) { repsPerSet },
                weightPerCableKg = weightKg,
                programMode = ProgramMode.OldSchool,
                eccentricLoad = EccentricLoad.LOAD_100,
                echoLevel = EchoLevel.HARDER,
                duration = duration,
            ),
        ),
    )

    @Test
    fun stoppingAPausedIntervalDoesNotMuteTheNextStart() = runTest {
        val harness = DWSMTestHarness(this)
        try {
            harness.fakeExerciseRepo.addExercise(kbSwings)
            harness.dwsm.loadRoutine(kbSwingsRoutine(duration = 15))
            advanceUntilIdle()
            harness.dwsm.enterSetReady(0, 0)
            advanceUntilIdle()
            harness.dwsm.startWorkout(skipCountdown = true)
            runCurrent()
            harness.dwsm.pauseExerciseTimer()
            assertTrue(harness.coordinator._isExerciseTimerPaused.value)
            harness.dwsm.stopAndReturnToSetReady()
            advanceUntilIdle()
            val ticks = mutableListOf<Int>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.coordinator.hapticEvents.collect { event ->
                    if (event is HapticEvent.COUNTDOWN_TICK) ticks.add(event.secondsRemaining)
                }
            }
            harness.dwsm.startWorkout(skipCountdown = false)
            advanceTimeBy(5_000)
            assertEquals(listOf(5, 4, 3, 2, 1), ticks)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun restartingAnEarlyHangStopDropsTheAttemptAndKeepsTheSameSet() = runTest {
        val harness = DWSMTestHarness(this)
        try {
            val hang = Exercise(id = "Dead_Hang", name = "Dead Hang", muscleGroup = "Forearms", isBodyweightOverride = true)
            val routine = kbSwingsRoutine(duration = 20, setsPerExercise = 2, repsPerSet = 1, weightKg = 0f)
            harness.fakeExerciseRepo.addExercise(hang)
            harness.dwsm.loadRoutine(routine.copy(exercises = listOf(routine.exercises.single().copy(exercise = hang))))
            advanceUntilIdle()
            harness.dwsm.enterSetReady(0, 0)
            advanceUntilIdle()
            harness.dwsm.startWorkout(skipCountdown = true)
            advanceTimeBy(3_000)
            harness.dwsm.stopAndReturnToSetReady()
            runCurrent()
            harness.dwsm.resetExerciseTimer()
            runCurrent()
            assertEquals(WorkoutState.Countdown(5), harness.coordinator.workoutState.value)
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(20, harness.coordinator._timedExerciseRemainingSeconds.value)
            advanceTimeBy(20_000)
            runCurrent()
            val entry = harness.coordinator.workoutState.value as WorkoutState.BodyweightRepEntry
            assertEquals(1, entry.currentSet)
            assertTrue(harness.fakeWorkoutRepo.allSessions().isEmpty())
            harness.dwsm.confirmBodyweightSetResult(1, entry.selectedVariant)
            runCurrent()
            assertEquals(1, harness.fakeWorkoutRepo.allSessions().single().workingReps)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun earlyDeadHangStopSavesOneHoldEvenIfTheCallerSendsZero() = runTest {
        var offset = 0L
        val hrm = HrmBleManager(scope = backgroundScope)
        val harness = DWSMTestHarness(this, hrmBleManager = hrm, wallClockMillisProvider = { offset + testScheduler.currentTime })
        try {
            val hang = Exercise(id = "Dead_Hang", name = "Dead Hang", muscleGroup = "Forearms", isBodyweightOverride = true)
            val routine = kbSwingsRoutine(duration = 20, repsPerSet = 1, weightKg = 0f)
            harness.fakeExerciseRepo.addExercise(hang)
            harness.dwsm.loadRoutine(routine.copy(exercises = listOf(routine.exercises.single().copy(exercise = hang))))
            advanceUntilIdle()
            harness.dwsm.enterSetReady(0, 0)
            advanceUntilIdle()
            harness.dwsm.startWorkout(skipCountdown = true)
            runCurrent()
            hrm.onExternalHeartRate(120)
            offset = harness.coordinator.workoutStartTime - testScheduler.currentTime
            advanceTimeBy(5_000)
            harness.dwsm.stopAndReturnToSetReady()
            runCurrent()
            val entry = harness.coordinator.workoutState.value as WorkoutState.BodyweightRepEntry
            assertTrue(entry.isTimedHang && entry.canRestartTimer)
            advanceTimeBy(60_000)
            hrm.onExternalHeartRate(170)
            harness.dwsm.confirmBodyweightSetResult(0, entry.selectedVariant)
            runCurrent()
            val saved = harness.fakeWorkoutRepo.allSessions().single()
            val summary = harness.coordinator.workoutState.value as WorkoutState.SetSummary
            assertEquals(5_000L, saved.duration)
            assertEquals(saved.duration, summary.durationMs)
            assertEquals(120, saved.maxHeartRateBpm)
            assertEquals(saved.timestamp + saved.duration, harness.fakeCompletedSetRepo.saved.single().completedAt)
            assertEquals(1, saved.workingReps)
            assertEquals(true, saved.bodyweightAtStart)
            assertNull(saved.heaviestLiftKg)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun fullCounterweightKeepsARealZeroThroughConfirmationAndSave() = runTest {
        var offset = 0L
        val hrm = HrmBleManager(scope = backgroundScope)
        val harness = DWSMTestHarness(this, hrmBleManager = hrm, wallClockMillisProvider = { offset + testScheduler.currentTime })
        try {
            val hang = Exercise(id = "Dead_Hang", name = "Dead Hang", muscleGroup = "Forearms", isBodyweightOverride = true)
            val routine = kbSwingsRoutine(duration = 20, repsPerSet = 1, weightKg = 0f)
            harness.fakeExerciseRepo.addExercise(hang)
            harness.dwsm.loadRoutine(routine.copy(exercises = listOf(routine.exercises.single().copy(exercise = hang))))
            advanceUntilIdle()
            harness.dwsm.enterSetReady(0, 0)
            advanceUntilIdle()
            harness.dwsm.confirmSessionBodyWeight(80f)
            harness.dwsm.startWorkout(skipCountdown = true)
            runCurrent()
            hrm.onExternalHeartRate(120)
            offset = harness.coordinator.workoutStartTime - testScheduler.currentTime
            harness.coordinator._currentRackLoadAdjustment.value = RackLoadAdjustment(counterweightKg = 80f)
            advanceTimeBy(20_000)
            runCurrent()
            val entry = harness.coordinator.workoutState.value as WorkoutState.BodyweightRepEntry
            advanceTimeBy(12_000)
            assertTrue(harness.fakeWorkoutRepo.allSessions().isEmpty())
            assertNull(harness.restTransitionPlan.value)
            hrm.onExternalHeartRate(150)
            harness.dwsm.confirmBodyweightSetResult(1, entry.selectedVariant)
            runCurrent()
            val summary = harness.coordinator.workoutState.value as WorkoutState.SetSummary
            assertTrue(summary.hasBodyweightEstimate)
            assertEquals(0f, summary.heaviestLiftKgPerCable)
            val saved = harness.fakeWorkoutRepo.allSessions().single()
            assertEquals(32_000L, saved.duration)
            assertEquals(saved.duration, summary.durationMs)
            assertEquals(150, saved.maxHeartRateBpm)
            assertEquals(0f, saved.heaviestLiftKg)
            assertEquals(80f, saved.counterweightKg)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun unknownBodyweightNeverUsesTheConfiguredCableFallback() = runTest {
        val harness = DWSMTestHarness(this)
        try {
            val cable = WorkoutState.SetSummary(
                metrics = emptyList(), peakLoadKgPerCable = 15f, avgLoadKgPerCable = 15f, repCount = 2,
                configuredWeightKgPerCable = 15f, heaviestLiftKgPerCable = 15f, totalVolumeKg = 30f,
            )
            val summary = harness.activeSessionEngine.applyBodyweightVolume(cable, kbSwingsRoutine().exercises.single(), 0f)
            assertTrue(summary.isBodyweight)
            assertEquals(0f, summary.heaviestLiftKgPerCable)
            assertEquals(0f, summary.configuredWeightKgPerCable)
            assertEquals(0f, summary.totalVolumeKg)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun restartAfterExpiryRunsTheSameIntervalAndSavesOnlyOnce() = runTest {
        val harness = DWSMTestHarness(this)
        try {
            harness.fakeExerciseRepo.addExercise(kbSwings)
            harness.dwsm.loadRoutine(kbSwingsRoutine(duration = 15, setsPerExercise = 4))
            advanceUntilIdle()
            harness.dwsm.enterSetReady(0, 0)
            advanceUntilIdle()
            harness.dwsm.startWorkout(skipCountdown = true)
            runCurrent()
            advanceTimeBy(15_000)
            runCurrent()
            assertTrue(harness.coordinator.workoutState.value is WorkoutState.BodyweightRepEntry)
            val ticks = mutableListOf<Pair<Int, Long>>()
            val start = testScheduler.currentTime
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.coordinator.hapticEvents.collect { event ->
                    if (event is HapticEvent.COUNTDOWN_TICK && event.secondsRemaining <= 5) {
                        ticks.add(event.secondsRemaining to testScheduler.currentTime - start)
                    }
                }
            }
            harness.dwsm.resetExerciseTimer()
            runCurrent()
            assertEquals(WorkoutState.Countdown(5), harness.coordinator.workoutState.value)
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(WorkoutState.Active, harness.coordinator.workoutState.value)
            assertEquals(15, harness.coordinator._timedExerciseRemainingSeconds.value)
            advanceTimeBy(14_500)
            runCurrent()
            assertEquals(1, harness.coordinator._timedExerciseRemainingSeconds.value)
            advanceTimeBy(500)
            runCurrent()
            val entry = harness.coordinator.workoutState.value as WorkoutState.BodyweightRepEntry
            val spoken = (5 downTo 1).map { it to (5 - it) * 1_000L }
            assertEquals(spoken + spoken.map { (number, ms) -> number to ms + 15_000L }, ticks)
            assertTrue(entry.canRestartTimer)
            assertEquals(1, entry.currentSet)
            assertEquals(4, entry.totalSets)
            assertTrue(harness.fakeWorkoutRepo.allSessions().isEmpty())
            harness.dwsm.confirmBodyweightSetResult(7, entry.selectedVariant)
            advanceUntilIdle()
            assertEquals(7, harness.fakeWorkoutRepo.allSessions().single().workingReps)
        } finally {
            harness.cleanup()
        }
    }

    /**
     * Regression: pre-fix the first completion of a routine-bodyweight
     * set with `duration == null` fell through to `saveWorkoutSession()`
     * with `workingReps=0`. Post-fix the same completion must enter
     * `WorkoutState.BodyweightRepEntry` so the user can enter reps.
     *
     * The fixture starts the bodyweight set through the public routine
     * path so completion runs under the current execution lease.
     */
    @Test
    fun `routine bodyweight set with null duration enters rep entry dialog instead of saving zero reps`() = runTest {
        val harness = DWSMTestHarness(this)
        try {
            val routine = kbSwingsRoutine(duration = null, setsPerExercise = 3)
            harness.fakeExerciseRepo.addExercise(kbSwings)
            harness.dwsm.loadRoutine(routine)
            advanceUntilIdle()
            harness.dwsm.enterSetReady(0, 0)
            advanceUntilIdle()
            harness.dwsm.startWorkout(skipCountdown = true)
            runCurrent()

            // The fix must prompt on the very first handleSetCompletion call
            // for this routine-bodyweight set. The user has not yet confirmed
            // any rep count.
            assertNull(
                harness.dwsm.coordinator.bodyweightCompletionVariantOverride,
                "Rep-entry gate precondition: override must start null before any set completes",
            )

            harness.activeSessionEngine.handleSetCompletion(

                harness.activeSessionEngine.currentExecutionLeaseForTest(),

                com.devil.phoenixproject.domain.model.SetEndReason.TARGET_REPS_REACHED,

            )
            runCurrent()

            val state = harness.dwsm.coordinator.workoutState.value
            assertTrue(
                state is WorkoutState.BodyweightRepEntry,
                "Issue #593 regression: handleSetCompletion for routine-bodyweight KB Swings " +
                    "(duration == null) must enter the rep-entry dialog. Got: $state",
            )
            assertEquals(kbSwings.id, state.exerciseKey, "Exercise key should match KB Swings")
            assertEquals(1, state.currentSet, "currentSet should be 1 on the first set")
            assertEquals(3, state.totalSets, "totalSets should reflect the routine's 3-set config")

            // Critical: no zero-rep session should have been written. The
            // gate fires before saveWorkoutSession() runs, so the analytics
            // filter cannot drop the routine. startWorkout() established
            // the session above, so the zero-session assertion specifically
            // proves the rep-entry gate prevented premature persistence.
            assertEquals(
                0,
                harness.fakeWorkoutRepo.allSessions().size,
                "handleSetCompletion must not persist any session before the user enters reps",
            )
        } finally {
            harness.cleanup()
        }
    }

    /**
     * Behavior preservation: the timed-bodyweight path (existing PR
     * #592 / pre-#593 behavior) must keep working. With `duration > 0`
     * the rep-entry dialog still fires.
     */
    @Test
    fun `routine bodyweight set with non-null duration still enters rep entry dialog`() = runTest {
        val harness = DWSMTestHarness(this)
        try {
            val routine = kbSwingsRoutine(duration = 30)
            harness.fakeExerciseRepo.addExercise(kbSwings)
            harness.dwsm.loadRoutine(routine)
            advanceUntilIdle()
            harness.dwsm.enterSetReady(0, 0)
            advanceUntilIdle()
            harness.dwsm.startWorkout(skipCountdown = true)
            runCurrent()

            harness.activeSessionEngine.handleSetCompletion(

                harness.activeSessionEngine.currentExecutionLeaseForTest(),

                com.devil.phoenixproject.domain.model.SetEndReason.TARGET_REPS_REACHED,

            )
            runCurrent()

            val state = harness.dwsm.coordinator.workoutState.value
            assertTrue(
                state is WorkoutState.BodyweightRepEntry,
                "Timed-bodyweight path must still enter rep-entry dialog. Got: $state",
            )
        } finally {
            harness.cleanup()
        }
    }

    /**
     * After `confirmBodyweightSetResult` sets the override, the second
     * `handleSetCompletion` call must skip the dialog and fall
     * through to `saveWorkoutSession()`. This guards the recursion
     * guard introduced by the fix.
     *
     * The harness is wired to simulate a full BLE workout: connect,
     * load a routine, set up a set with a 1-second duration so the
     * timer fires within `advanceTimeBy(1_500)`, then confirm reps.
     * The pre-fix bug persisted `workingReps=0` for this exact path
     * when `duration` was null or 0; the fix ensures the entered rep
     * count survives regardless of the duration value.
     */
    @Test
    fun `confirmBodyweightSetResult lets second handleSetCompletion fall through to save with entered reps`() = runTest {
        val harness = DWSMTestHarness(this)
        try {
            harness.fakeBleRepo.simulateConnect("Vee_Test")
            val routine = kbSwingsRoutine(duration = 1, setsPerExercise = 3)
            harness.fakeExerciseRepo.addExercise(kbSwings)
            harness.dwsm.loadRoutine(routine)
            advanceUntilIdle()
            harness.dwsm.enterSetReady(0, 0)
            advanceUntilIdle()
            harness.dwsm.startWorkout(skipCountdown = true)
            advanceUntilIdle()

            // Drive the 1-second timer to completion so the production
            // path calls handleSetCompletion the way the user's
            // routine does.
            advanceTimeBy(1_500)
            runCurrent()

            val first = harness.dwsm.coordinator.workoutState.value
            assertTrue(
                first is WorkoutState.BodyweightRepEntry,
                "After the bodyweight timer fires, the rep-entry dialog must show. Got: $first",
            )

            // Simulate the user entering 12 reps in the dialog. The
            // confirm path sets the override and re-enters
            // handleSetCompletion, which should fall through to
            // saveWorkoutSession() (the recursion guard).
            val variant = com.devil.phoenixproject.domain.usecase.BodyweightVolumeCalculator
                .getDefaultVariantForExercise(kbSwings.name)
            harness.activeSessionEngine.confirmBodyweightSetResult(reps = 12, variant = variant)
            advanceUntilIdle()

            val sessions = harness.fakeWorkoutRepo.allSessions()
            assertEquals(1, sessions.size, "Exactly one session must be persisted for the entered set")
            val persisted = sessions.first()
            assertEquals(12, persisted.workingReps, "Entered rep count must be persisted as workingReps")
            assertEquals(12, persisted.totalReps, "Entered rep count must be persisted as totalReps")
            assertTrue(
                persisted.weightPerCableKg > 0f,
                "KB load (11.0 lbs) must be preserved alongside the entered reps",
            )
        } finally {
            harness.cleanup()
        }
    }

    /**
     * Cable / non-bodyweight routines are never routed into the
     * bodyweight rep-entry dialog. The harness uses a built-in
     * cable Bench Press fixture (equipment = "BAR") so the routine
     * contains a real cable exercise.
     */
    @Test
    fun `cable routine set is never routed into bodyweight rep entry dialog`() = runTest {
        val harness = DWSMTestHarness(this)
        try {
            // Build a single-cable-routine with a Bench Press that
            // uses "BAR" equipment. We construct the exercise inline
            // so the test does not depend on TestFixtures.allExercises.
            val bench = Exercise(
                name = "Bench Press (cable)",
                muscleGroup = "Chest",
                muscleGroups = "Chest,Triceps,Shoulders",
                equipment = "BAR",
                id = "cable-bench-001",
            )
            val routine = Routine(
                id = "cable-routine",
                name = "Cable Routine",
                exercises = listOf(
                    RoutineExercise(
                        id = "re-cable-0",
                        exercise = bench,
                        orderIndex = 0,
                        setReps = listOf(8),
                        weightPerCableKg = 40f,
                        programMode = ProgramMode.OldSchool,
                    ),
                ),
            )
            harness.fakeExerciseRepo.addExercise(bench)
            harness.fakeBleRepo.simulateConnect("Vee_Test", "AA:BB:CC:DD:EE:FF")
            harness.dwsm.loadRoutine(routine)
            advanceUntilIdle()
            harness.dwsm.enterSetReady(0, 0)
            advanceUntilIdle()
            harness.dwsm.startWorkout(skipCountdown = true)
            runCurrent()

            // Pre-seed a non-zero rep count and a metric so the cable
            // completion path has data to persist (mirrors the existing
            // cable-handleSetCompletion tests in DWSMWorkoutLifecycleTest).
            harness.dwsm.coordinator._repCount.value = RepCount(
                warmupReps = 0,
                workingReps = 8,
                totalReps = 8,
                isWarmupComplete = true,
            )
            harness.dwsm.coordinator.collectedMetrics.seed(
                WorkoutMetric(
                    timestamp = 100L,
                    loadA = 40f,
                    loadB = 40f,
                    positionA = 100f,
                    positionB = 100f,
                    velocityA = 50.0,
                    velocityB = 50.0,
                ),
            )

            harness.activeSessionEngine.handleSetCompletion(

                harness.activeSessionEngine.currentExecutionLeaseForTest(),

                com.devil.phoenixproject.domain.model.SetEndReason.TARGET_REPS_REACHED,

            )
            advanceUntilIdle()

            val state = harness.dwsm.coordinator.workoutState.value
            assertTrue(
                state !is WorkoutState.BodyweightRepEntry,
                "Cable routine sets must not be routed into the bodyweight rep-entry dialog. Got: $state",
            )
        } finally {
            harness.cleanup()
        }
    }
}
