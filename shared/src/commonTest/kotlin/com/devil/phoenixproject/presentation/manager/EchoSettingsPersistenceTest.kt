package com.devil.phoenixproject.presentation.manager

import com.devil.phoenixproject.data.integration.CsvExporter
import com.devil.phoenixproject.domain.model.EccentricLoad
import com.devil.phoenixproject.domain.model.EchoLevel
import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.ProgramMode
import com.devil.phoenixproject.domain.model.RepCount
import com.devil.phoenixproject.domain.model.Routine
import com.devil.phoenixproject.domain.model.RoutineExercise
import com.devil.phoenixproject.domain.model.SetEndReason
import com.devil.phoenixproject.domain.model.WeightUnit
import com.devil.phoenixproject.domain.model.WorkoutParameters
import com.devil.phoenixproject.testutil.DWSMTestHarness
import com.devil.phoenixproject.testutil.TestFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Both set-save paths must persist the Echo level and eccentric load that actually ran,
 * not the WorkoutSession defaults (HARDEST, 100%), and mark the row as trusted so the
 * Strong CSV Notes cell can publish them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EchoSettingsPersistenceTest {

    @Test
    fun completedEchoSetPersistsEpic130AndExportsItInNotes() = runTest {
        val harness = DWSMTestHarness(this)
        try {
            val exerciseId = requireNotNull(TestFixtures.benchPress.id)
            harness.fakeBleRepo.simulateConnect("Vee_Test")
            harness.fakeExerciseRepo.addExercise(TestFixtures.benchPress)
            harness.dwsm.updateWorkoutParameters(
                WorkoutParameters(
                    programMode = ProgramMode.Echo,
                    reps = 8,
                    warmupReps = 0,
                    weightPerCableKg = 20f,
                    selectedExerciseId = exerciseId,
                    echoLevel = EchoLevel.EPIC,
                    eccentricLoad = EccentricLoad.LOAD_130,
                ),
            )
            harness.dwsm.startWorkout(skipCountdown = true)
            advanceUntilIdle()

            harness.coordinator._repCount.value = RepCount(workingReps = 8, totalReps = 8, isWarmupComplete = true)
            harness.activeSessionEngine.handleSetCompletion(
                harness.activeSessionEngine.currentExecutionLeaseForTest(),
                SetEndReason.TARGET_REPS_REACHED,
            )
            advanceUntilIdle()

            val session = harness.fakeWorkoutRepo.allSessions().single()
            assertEquals(EchoLevel.EPIC.levelValue, session.echoLevel)
            assertEquals(130, session.eccentricLoad)
            assertTrue(session.echoSettingsRecorded)
            assertEquals("Echo EPIC, eccentric 130%", CsvExporter.formatSetNotes(session))
            val row = CsvExporter.generateStrongCsv(listOf(session), WeightUnit.KG).lines()[1]
            assertTrue(row.endsWith(",\"Echo EPIC, eccentric 130%\","), row)
        } finally {
            harness.cleanup()
        }
    }

    /**
     * The manual-stop branch runs only without a current lease: run a set, end the
     * workout, then press Stop again (see ManualStopProfileAttributionTest).
     */
    @Test
    fun manualStopEchoSetPersistsTheActualLevelAndEccentricLoad() = runTest {
        val harness = DWSMTestHarness(this)
        try {
            val routine = Routine(
                id = "echo-routine",
                name = "Echo",
                exercises = listOf(
                    RoutineExercise(
                        id = "rex-echo",
                        exercise = Exercise(
                            id = "ex-echo",
                            name = "Cable Row",
                            muscleGroup = "Back",
                            muscleGroups = "Back",
                            equipment = "Cable",
                        ),
                        orderIndex = 0,
                        setReps = listOf(8, 8),
                        weightPerCableKg = 20f,
                        programMode = ProgramMode.Echo,
                        echoLevel = EchoLevel.HARD,
                        eccentricLoad = EccentricLoad.LOAD_120,
                    ),
                ),
            )
            harness.fakeBleRepo.simulateConnect("Vee_Test")
            harness.dwsm.loadRoutineAsync(routine)
            advanceUntilIdle()
            harness.dwsm.startWorkout(skipCountdown = true)
            advanceUntilIdle()
            harness.coordinator._repCount.value = RepCount(workingReps = 8, totalReps = 8, isWarmupComplete = true)
            harness.activeSessionEngine.handleSetCompletion(
                harness.activeSessionEngine.currentExecutionLeaseForTest(),
                SetEndReason.TARGET_REPS_REACHED,
            )
            advanceUntilIdle()
            harness.dwsm.stopWorkout(exitingWorkout = true)
            advanceUntilIdle()

            harness.coordinator._repCount.value = RepCount(workingReps = 5, totalReps = 5, isWarmupComplete = true)
            harness.coordinator.workoutStartTime = harness.nowMs - 10_000
            harness.dwsm.stopWorkout()
            advanceUntilIdle()

            val sessions = harness.fakeWorkoutRepo.allSessions()
            val stopped = sessions.single { it.totalReps == 5 }
            assertEquals(ProgramMode.Echo.displayName, stopped.mode)
            assertEquals(EchoLevel.HARD.levelValue, stopped.echoLevel)
            assertEquals(120, stopped.eccentricLoad)
            assertTrue(stopped.echoSettingsRecorded)
            assertEquals("Echo HARD, eccentric 120%", CsvExporter.formatSetNotes(stopped))
            sessions.forEach {
                assertEquals(EchoLevel.HARD.levelValue, it.echoLevel, "every saved Echo set keeps its level")
            }
        } finally {
            harness.cleanup()
        }
    }
}
