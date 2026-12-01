package com.devil.phoenixproject.presentation.manager

import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.Routine
import com.devil.phoenixproject.domain.model.RoutineExercise
import com.devil.phoenixproject.domain.model.RoutineFlowState
import com.devil.phoenixproject.domain.model.WorkoutState
import com.devil.phoenixproject.testutil.DWSMTestHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

/** Autoplay from a bodyweight set into a cable set while the trainer is off (UX-22). */
class UxBodyweightOfflineAutoplayTest {

    private val pushUp = Exercise(name = "Push Up", muscleGroup = "Chest", equipment = "", id = "push-up-ux22", isBodyweightOverride = true)
    private val cableRow = Exercise(name = "Cable Row", muscleGroup = "Back", equipment = "Cable", id = "cable-row-ux22", isBodyweightOverride = false)

    private val routine = Routine(
        id = "ux22-mixed",
        name = "Mixed",
        exercises = listOf(
            RoutineExercise(id = "re-push-up", exercise = pushUp, orderIndex = 0, setReps = listOf(10), weightPerCableKg = 0f),
            RoutineExercise(id = "re-row", exercise = cableRow, orderIndex = 1, setReps = listOf(10, 10), weightPerCableKg = 20f),
        ),
    )

    private suspend fun TestScope.restingAfterTheBodyweightSet(connected: Boolean): DWSMTestHarness {
        val harness = DWSMTestHarness(this)
        routine.exercises.forEach { harness.fakeExerciseRepo.addExercise(it.exercise) }
        if (connected) harness.fakeBleRepo.simulateConnect("Vee_Test")
        harness.setActiveSummaryCountdownSeconds(10)
        advanceUntilIdle()
        harness.dwsm.loadRoutine(routine)
        advanceUntilIdle()
        harness.coordinator._currentExerciseIndex.value = 0
        harness.coordinator._currentSetIndex.value = 0
        harness.coordinator._workoutState.value = WorkoutState.Resting(
            restSecondsRemaining = 0,
            nextExerciseName = cableRow.displayName,
            isLastExercise = false,
            currentSet = 1,
            totalSets = 1,
            nextExerciseIndex = 1,
        )
        return harness
    }

    @Test
    fun `skip rest into a cable set with the trainer off opens Set Ready for that set`() = runTest {
        val harness = restingAfterTheBodyweightSet(connected = false)
        try {
            harness.dwsm.skipRest()
            advanceUntilIdle()

            assertIs<WorkoutState.Idle>(harness.coordinator.workoutState.value, "Rest must hand over to Set Ready")
            val ready = assertIs<RoutineFlowState.SetReady>(harness.coordinator.routineFlowState.value)
            assertEquals(1 to 0, ready.exerciseIndex to ready.setIndex)

            harness.dwsm.skipRest()
            advanceUntilIdle()
            assertEquals(
                1 to 0,
                harness.coordinator.currentExerciseIndex.value to harness.coordinator.currentSetIndex.value,
                "A second Skip Rest must not skip the unstarted cable set",
            )
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `rest screen edits carry into Set Ready for the offline cable set`() = runTest {
        val harness = restingAfterTheBodyweightSet(connected = false)
        try {
            harness.dwsm.updateWorkoutParameters(
                harness.coordinator.workoutParameters.value.copy(weightPerCableKg = 42f, reps = 11),
            )

            harness.dwsm.skipRest()
            advanceUntilIdle()

            val ready = assertIs<RoutineFlowState.SetReady>(harness.coordinator.routineFlowState.value)
            assertEquals(42f to 11, ready.adjustedWeight to ready.adjustedReps)
            assertEquals(42f, harness.coordinator.workoutParameters.value.weightPerCableKg)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `skip rest into a cable set with the trainer on still autoplays it`() = runTest {
        val harness = restingAfterTheBodyweightSet(connected = true)
        try {
            val commandsBefore = harness.fakeBleRepo.commandsReceived.size

            harness.dwsm.skipRest()
            advanceUntilIdle()

            assertEquals(1 to 0, harness.coordinator.currentExerciseIndex.value to harness.coordinator.currentSetIndex.value)
            assertTrue(harness.fakeBleRepo.commandsReceived.size > commandsBefore, "Autoplay must start the cable set")
            assertFalse(harness.coordinator.routineFlowState.value is RoutineFlowState.SetReady)
        } finally {
            harness.cleanup()
        }
    }
}
