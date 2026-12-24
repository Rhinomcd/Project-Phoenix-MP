package com.devil.phoenixproject.presentation.manager

import com.devil.phoenixproject.data.repository.ActiveWorkoutRuntimeDocument
import com.devil.phoenixproject.data.repository.ActiveWorkoutRuntimeResumeResult
import com.devil.phoenixproject.data.repository.ExerciseSubstitutionSnapshot
import com.devil.phoenixproject.data.repository.RestoredRetrySourceAuthoritySnapshot
import com.devil.phoenixproject.data.repository.RestoredTeardownSeedSnapshot
import com.devil.phoenixproject.data.repository.RestoredWorkoutCommandTemplateSnapshot
import com.devil.phoenixproject.domain.model.CompletedSet
import com.devil.phoenixproject.domain.model.DropPercentage
import com.devil.phoenixproject.domain.model.DropSetCandidate
import com.devil.phoenixproject.domain.model.DropSetConfiguration
import com.devil.phoenixproject.domain.model.DropSetFeatureGate
import com.devil.phoenixproject.domain.model.EccentricLoad
import com.devil.phoenixproject.domain.model.ExerciseLoadOverlay
import com.devil.phoenixproject.domain.model.LogicalSetKey
import com.devil.phoenixproject.domain.model.PlannedSetAttemptState
import com.devil.phoenixproject.domain.model.ProgramMode
import com.devil.phoenixproject.domain.model.RackItem
import com.devil.phoenixproject.domain.model.RackItemBehavior
import com.devil.phoenixproject.domain.model.RepCount
import com.devil.phoenixproject.domain.model.Routine
import com.devil.phoenixproject.domain.model.RoutineExecutionIdentity
import com.devil.phoenixproject.domain.model.RoutineExercise
import com.devil.phoenixproject.domain.model.RoutineFlowState
import com.devil.phoenixproject.domain.model.RoutineLaunchOrigin
import com.devil.phoenixproject.domain.model.SetEndReason
import com.devil.phoenixproject.domain.model.SetType
import com.devil.phoenixproject.domain.model.WarmupSet
import com.devil.phoenixproject.domain.model.WorkoutParameters
import com.devil.phoenixproject.domain.model.WorkoutState
import com.devil.phoenixproject.domain.usecase.DropSetCandidateResolver
import com.devil.phoenixproject.domain.usecase.DropSetEligibilityPolicy
import com.devil.phoenixproject.domain.usecase.RemainingSetTargets
import com.devil.phoenixproject.domain.usecase.WorkoutProgressCalculator
import com.devil.phoenixproject.testutil.DWSMTestHarness
import com.devil.phoenixproject.testutil.WorkoutStateFixtures
import com.devil.phoenixproject.testutil.WorkoutStateFixtures.setReadyDWSM
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class RestoredRuntimeTimerTest {
    private enum class TimerPlanCase { NORMAL, DECLINED, UNRESOLVED, ACCEPTED }

    @Test
    fun `active persisted rest owns one timer job and counts down from a monotonic deadline`() = runTest {
        val wallClockEpochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val harness = DWSMTestHarness(this, wallClockMillisProvider = { wallClockEpochMs })
        try {
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "active-timer",
                restDeadlineEpochMs = wallClockEpochMs + 30_000L,
            )

            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                harness.dwsm.resumeRoutine(installed.handle),
            )
            runCurrent()

            val restoredOwner = assertNotNull(harness.activeSessionEngine.currentRestoredRuntimeOwnerForTest())
            assertEquals(restoredOwner, harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
            val timerJob = assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())
            assertTrue(timerJob.isActive)
            assertEquals(30, harness.coordinator._restSecondsRemaining.value)
            assertEquals(
                30,
                assertIs<WorkoutState.Resting>(harness.coordinator.workoutState.value).restSecondsRemaining,
            )
            assertFalse(harness.coordinator.isRestPaused.value)
            assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest())
            assertNull(harness.coordinator.restTimerJob)
            assertNull(harness.coordinator.restDeadlineElapsedRealtimeMs)

            advanceTimeBy(1_100L)
            runCurrent()

            assertEquals(29, harness.coordinator._restSecondsRemaining.value)
            assertEquals(
                29,
                assertIs<WorkoutState.Resting>(harness.coordinator.workoutState.value).restSecondsRemaining,
            )
            assertTrue(harness.activeSessionEngine.currentRestoredRestTimerJobForTest() === timerJob)
            assertTrue(timerJob.isActive)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `a restored rest keeps the finished set's command without marking it as an edit for the next set`() = runTest {
        val wallClockEpochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val harness = DWSMTestHarness(this, wallClockMillisProvider = { wallClockEpochMs })
        try {
            val base = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 3, weightKg = 25f)
            val routine = base.copy(exercises = base.exercises.map { it.copy(setReps = listOf(12, 8, 8)) })
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "restored-up-next",
                loadOverlays = listOf(ExerciseLoadOverlay(routine.exercises.first().id, 0.8f)),
                restDeadlineEpochMs = wallClockEpochMs + 30_000L,
                routineOverride = routine,
            )

            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(harness.dwsm.resumeRoutine(installed.handle))
            runCurrent()

            val resting = assertIs<WorkoutState.Resting>(harness.coordinator.workoutState.value)
            val params = harness.coordinator.workoutParameters.value
            assertEquals(12, params.reps, "The restored rest holds the finished set's command")
            assertFalse(harness.coordinator.nextSetUsesEditedParameters.value)
            assertEquals(
                "8 × 2",
                RemainingSetTargets.format(
                    RemainingSetTargets.forRest(
                        routine.exercises.first(),
                        fromSetIndex = resting.currentSet,
                        params = params,
                        paramsEdited = harness.coordinator.nextSetUsesEditedParameters.value,
                    ),
                ),
            )

            assertTrue(resting.isRestored)
            val watch = harness.coordinator.watchSetProgress(formatWeight = { "${it.toInt()} kg" }).first()
            assertEquals(8, watch.targetReps)
            assertEquals("20 kg/cable", watch.load)
            val plan = assertNotNull(harness.restTransitionPlan.value)
            assertIs<RestTransitionReduction.DispatchNormal>(
                harness.activeSessionEngine.applyRestTransitionAwait(RestTransitionCommand.SkipRest(plan.actionIdentity())),
            )
            runCurrent()
            assertEquals(8, harness.coordinator.workoutParameters.value.reps)
            assertEquals(20f, harness.coordinator.workoutParameters.value.weightPerCableKg)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `resuming rest retains its owner when the next exercise has rack defaults`() = runTest {
        val wallClockEpochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val harness = DWSMTestHarness(this, wallClockMillisProvider = { wallClockEpochMs })
        try {
            val upcomingRackId = "restored-upcoming-rack"
            harness.fakeEquipmentRackRepo.saveItems(
                listOf(RackItem(id = upcomingRackId, name = "Upcoming Rack", weightKg = 10f)),
            )
            runCurrent()
            assertEquals(listOf(upcomingRackId), harness.fakeEquipmentRackRepo.rackItems.value.map { it.id })
            val routine = WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 1).let { baseRoutine ->
                baseRoutine.copy(
                    exercises = baseRoutine.exercises.mapIndexed { index, exercise ->
                        exercise.copy(
                            exercise = if (index == 0) exercise.exercise else baseRoutine.exercises.first().exercise,
                            defaultRackItemIds = if (index == 0) emptyList() else listOf(upcomingRackId),
                        )
                    },
                )
            }
            assertFalse(routine.exercises[1].exercise.isBodyweight)
            assertEquals(listOf(upcomingRackId), routine.exercises[1].defaultRackItemIds)
            routine.exercises.forEach { harness.fakeExerciseRepo.addExercise(it.exercise) }
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "restored-rack-defaults",
                restDeadlineEpochMs = wallClockEpochMs + 30_000L,
                routineOverride = routine,
            )

            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                harness.dwsm.resumeRoutine(installed.handle),
            )
            runCurrent()

            assertEquals(0, harness.dwsm.restTransitionNavigationLookupsForTest)
            val restoredOwner = assertNotNull(harness.activeSessionEngine.currentRestoredRuntimeOwnerForTest())
            assertEquals(restoredOwner, harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
            assertTrue(assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest()).isActive)
            val preview = assertIs<WorkoutState.Resting>(harness.coordinator.workoutState.value)
            assertEquals(1, preview.nextExerciseIndex)
            assertEquals(0, preview.currentSet)
            assertEquals(routine.exercises[1].exercise.displayName, preview.nextExerciseName)
            assertEquals(listOf(upcomingRackId), harness.coordinator.activeRackItemIds.value)

            harness.dwsm.extendRestTime(10)
            runCurrent()

            assertEquals(0, harness.dwsm.restTransitionNavigationLookupsForTest)
            assertEquals(restoredOwner, harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
            assertEquals(40, harness.coordinator._restSecondsRemaining.value)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `rest resumes after a working rep edit and a custom warmup without queued sets`() = runTest {
        val plan = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 2, repsPerSet = 8)
        val routine = plan.copy(exercises = plan.exercises.map { it.copy(warmupSets = listOf(WarmupSet(5, 50))) })
        val live = setReadyDWSM(routine)
        val fresh = DWSMTestHarness(this)
        try {
            live.setActiveSummaryCountdownSeconds(10)
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.updateSetReadyReps(10)
            live.dwsm.startSetFromReady()
            runCurrent()
            assertEquals(5, live.coordinator.workoutParameters.value.reps)
            val engine = live.activeSessionEngine
            engine.handleSetCompletion(engine.currentExecutionLeaseForTest(), SetEndReason.TARGET_REPS_REACHED)
            advanceTimeBy(1_000)
            val saved = finishToRest(live, reps = 10)
            assertEquals(10, saved.sourceAuthority.targetReps)
            resumeAfterRest(fresh, routine, saved)
            assertEquals(1, fresh.coordinator.currentSetIndex.value)
            assertEquals(8, fresh.coordinator.workoutParameters.value.reps)
        } finally {
            live.cleanup()
            fresh.cleanup()
        }
    }

    @Test
    fun `adding during a custom warmup queues the working set and survives rest recovery`() = runTest {
        val plan = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 1, repsPerSet = 8)
        val lift = plan.exercises.single().copy(
            weightPerCableKg = 25f,
            setWeightsPerCableKg = listOf(25f),
            warmupSets = listOf(WarmupSet(5, 50)),
        )
        val routine = plan.copy(exercises = listOf(lift))
        val live = setReadyDWSM(routine)
        val fresh = DWSMTestHarness(this)
        try {
            live.setActiveSummaryCountdownSeconds(10)
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.updateSetReadyReps(10)
            live.dwsm.updateSetReadyWeight(20f)
            live.dwsm.startSetFromReady()
            runCurrent()
            val current = assertNotNull(live.coordinator.loadedRoutine.value).exercises.single()
            live.dwsm.addSetDuringWorkout(current, 0)
            live.dwsm.addSetDuringWorkout(current, 0)
            val queued = assertNotNull(live.coordinator.loadedRoutine.value).exercises.single()
            assertEquals(listOf<Int?>(8, 10), queued.setReps)
            assertEquals(5, live.coordinator.workoutParameters.value.reps)
            val engine = live.activeSessionEngine
            engine.handleSetCompletion(engine.currentExecutionLeaseForTest(), SetEndReason.TARGET_REPS_REACHED)
            advanceTimeBy(1_000)
            assertEquals(20f, live.coordinator.workoutParameters.value.weightPerCableKg)
            val saved = finishToRest(live, reps = 10)
            live.dwsm.addSetDuringWorkout(queued, 0)
            assertEquals(queued, live.coordinator.loadedRoutine.value?.exercises?.single())
            resumeAfterRest(fresh, routine, saved)
            assertEquals(1, fresh.coordinator.currentSetIndex.value)
            assertEquals(10, fresh.coordinator.workoutParameters.value.reps)
            assertEquals(20f, fresh.coordinator.workoutParameters.value.weightPerCableKg)
        } finally {
            live.cleanup()
            fresh.cleanup()
        }
    }

    @Test
    fun `repeat keeps both attempts and resumes the original sequence after the second attempt`() = runTest {
        val base = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 2)
        val press = base.exercises.single().copy(programMode = ProgramMode.Echo, setReps = listOf(8, 5))
        val live = setReadyDWSM(base.copy(exercises = listOf(press)))
        try {
            live.setActiveSummaryCountdownSeconds(10)
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.updateSetReadyReps(6)
            live.dwsm.updateSetReadyEccentricLoad(0)
            live.dwsm.startSetFromReady()
            runCurrent()
            val saved = finishToRest(live, 6)
            val id = assertNotNull(saved.restTransitionPlan).actionIdentity()
            val repo = live.fakeCompletedSetRepo
            repo.setSessionRoutine(saved.sourceStableSessionId, saved.routineSessionId)
            val sent = live.fakeBleRepo.commandsReceived.size
            val repeat = RestTransitionCommand.RepeatLast(id)
            assertIs<RestTransitionReduction.Changed>(live.dwsm.applyRestTransitionAwait(repeat))
            assertIs<RestTransitionReduction.NoOp>(live.dwsm.applyRestTransitionAwait(repeat))
            advanceTimeBy(1_500)
            val queued = assertNotNull(live.activeSessionEngine.activeRuntimeDocumentForTest())
            assertEquals(saved.restDeadlineEpochMs, queued.restDeadlineEpochMs)
            assertEquals(0, assertIs<WorkoutState.Resting>(live.coordinator.workoutState.value).currentSet)
            assertEquals(6, live.coordinator.workoutParameters.value.reps)
            advanceTimeBy(61_000)
            runCurrent()
            val ready = assertIs<RoutineFlowState.SetReady>(live.coordinator.routineFlowState.value)
            assertEquals(2, ready.setIndex)
            assertEquals(6, ready.adjustedReps)
            assertEquals(0, ready.eccentricLoadPercent)
            assertEquals(sent, live.fakeBleRepo.commandsReceived.size)
            assertIs<WorkoutState.Idle>(live.coordinator.workoutState.value)
            live.dwsm.updateSetReadyEccentricLoad(100)
            live.dwsm.startSetFromReady()
            runCurrent()
            assertIs<WorkoutState.Active>(live.coordinator.workoutState.value)
            assertEquals(0, live.coordinator.repCount.value.workingReps)
            assertFalse(live.coordinator.repCount.value.isWarmupComplete)
            val second = finishToRest(live, 6)
            assertFalse(0 in live.coordinator.completedExercises.value, "The five-rep set is still pending")
            assertEquals(saved.logicalSetKey.copy(setIndex = 2), second.logicalSetKey)
            assertEquals(EccentricLoad.LOAD_0.name, saved.sourceAuthority.commandTemplate.eccentricLoadName)
            assertEquals(EccentricLoad.LOAD_100.name, second.sourceAuthority.commandTemplate.eccentricLoadName)
            val exerciseId = assertNotNull(press.exercise.id)
            repo.setSessionRoutine(second.sourceStableSessionId, saved.routineSessionId)
            for (attempt in listOf(saved, second)) {
                repo.registerSessionContext(attempt.sourceStableSessionId, exerciseId, mode = "Echo")
            }
            val history = repo.getRecentCompletedSetsForExercise(exerciseId, 10, saved.profileId)
            assertEquals(listOf(0, 2), history.map { it.setNumber }.sorted())
            val loaded = assertNotNull(live.coordinator.loadedRoutine.value)
            assertEquals(1, WorkoutProgressCalculator.compute(loaded, 0, 1, emptySet(), emptySet()).setsLeft)
            assertEquals("5 × 1", RemainingSetTargets.format(RemainingSetTargets.of(loaded.exercises.single(), 1)))
            assertNull(live.dwsm.routineFlowManager.getNextStep(loaded, 0, 1))
            assertIs<RestTransitionReduction.NoOp>(live.dwsm.applyRestTransitionAwait(repeat))
            assertEquals(1, assertIs<WorkoutState.Resting>(live.coordinator.workoutState.value).currentSet)
            assertEquals(5, live.coordinator.workoutParameters.value.reps)
        } finally {
            live.cleanup()
        }
    }

    @Test
    fun `repeat returns to the unfinished superset partner and stays out of later rounds`() = runTest {
        val live = setReadyDWSM(WorkoutStateFixtures.createSupersetRoutine())
        try {
            live.setActiveSummaryCountdownSeconds(10)
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            val saved = finishToRest(live, 10)
            val id = assertNotNull(saved.restTransitionPlan).actionIdentity()
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.RepeatLast(id))
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.SkipRest(id))
            runCurrent()
            val loaded = assertNotNull(live.coordinator.loadedRoutine.value)
            val flow = live.routineFlowManager
            assertEquals(3, live.coordinator.currentSetIndex.value)
            assertEquals(1 to 0, flow.getNextStep(loaded, 0, 3))
            assertEquals(2 to 0, flow.getNextStep(loaded, 1, 2))
            live.dwsm.setReadySkip()
            val ready = assertIs<RoutineFlowState.SetReady>(live.coordinator.routineFlowState.value)
            assertEquals(1 to 0, ready.exerciseIndex to ready.setIndex)
            live.coordinator._completedRoutineSetKeys.value += 0 to 1
            live.dwsm.enterSetReady(0, 2)
            live.dwsm.startSetFromReady()
            runCurrent()
            finishToRest(live, 10)
            assertTrue(0 in live.coordinator.completedExercises.value, "Skipping the repeat leaves no pending set")
        } finally {
            live.cleanup()
        }
    }

    @Test
    fun `repeat retains a session-only counterweight through Set Ready and recovery`() = runTest {
        val routine = WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 1, repsPerSet = 6)
        val live = setReadyDWSM(routine)
        val fresh = DWSMTestHarness(this)
        val items = listOf(RackItem(id = "assist", name = "Band", weightKg = 10f))
        val overrides = mapOf("assist" to RackItemBehavior.COUNTERWEIGHT)
        try {
            live.setActiveSummaryCountdownSeconds(10)
            live.fakeEquipmentRackRepo.saveItems(items)
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.updateActiveRackSelection(listOf("assist"))
            live.dwsm.updateActiveRackBehaviorOverrides(overrides)
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            val saved = finishToRest(live, 6)
            assertEquals(10f, saved.sourceAuthority.commandTemplate.counterweightKg)
            val id = assertNotNull(saved.restTransitionPlan).actionIdentity()
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.RepeatLast(id))
            val queued = assertNotNull(live.activeSessionEngine.activeRuntimeDocumentForTest())
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.SkipRest(id))
            runCurrent()

            fun checkCounterweight(harness: DWSMTestHarness) {
                assertIs<RoutineFlowState.SetReady>(harness.coordinator.routineFlowState.value)
                assertEquals(listOf("assist"), harness.coordinator.activeRackItemIds.value)
                assertEquals(overrides, harness.coordinator.activeRackBehaviorOverrides.value)
                assertEquals(10f, harness.coordinator.workoutParameters.value.counterweightKg)
                assertEquals(0f, harness.coordinator.workoutParameters.value.externalAddedLoadKg)
                assertTrue(assertNotNull(harness.coordinator.loadedRoutine.value).exercises.first().defaultRackItemIds.isEmpty())
            }
            checkCounterweight(live)
            fresh.fakeEquipmentRackRepo.saveItems(items)
            resumeAfterRest(fresh, routine, queued, expectedSets = 1)
            checkCounterweight(fresh)
            live.dwsm.startSetFromReady()
            runCurrent()
            val completed = finishToRest(live, 6)
            assertEquals(10f, completed.sourceAuthority.commandTemplate.counterweightKg)
            val after = DWSMTestHarness(this)
            try {
                after.fakeEquipmentRackRepo.saveItems(items)
                resumeAfterRest(after, routine, completed)
                assertEquals(1, after.coordinator.currentExerciseIndex.value)
                assertTrue(after.coordinator.activeRackBehaviorOverrides.value.isEmpty())
            } finally {
                after.cleanup()
            }
        } finally {
            live.cleanup()
            fresh.cleanup()
        }
    }

    @Test
    fun `repeat can be recovered at Set Ready after live and restored handoffs`() = runTest {
        val routine = WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 1, repsPerSet = 6)
        val live = setReadyDWSM(routine)
        try {
            live.setActiveSummaryCountdownSeconds(10)
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            val saved = finishToRest(live, 6)
            val id = assertNotNull(saved.restTransitionPlan).actionIdentity()
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.RepeatLast(id))
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.SkipRest(id))
            runCurrent()
            fun checkpoint(harness: DWSMTestHarness) = assertNotNull(
                harness.fakeActiveWorkoutRuntimeRepository.committedDocument(saved.profileId, saved.routineSessionId),
            )
            var pending = checkpoint(live)
            repeat(2) {
                val fresh = DWSMTestHarness(this)
                try {
                    assertTrue(assertIs<RestTransitionPlan.NormalAdvance>(pending.restTransitionPlan).repeatLast)
                    assertEquals(0, pending.pausedRestRemainingSeconds)
                    resumeAfterRest(fresh, routine, pending, expectedSets = 1)
                    val ready = assertIs<RoutineFlowState.SetReady>(fresh.coordinator.routineFlowState.value)
                    assertEquals(0 to 1, ready.exerciseIndex to ready.setIndex)
                    val loaded = assertNotNull(fresh.coordinator.loadedRoutine.value)
                    assertEquals(2, loaded.exercises.first().sets)
                    assertEquals(1 to 0, fresh.routineFlowManager.getNextStep(loaded, 0, 1))
                    assertTrue(fresh.fakeBleRepo.commandsReceived.isEmpty())
                    assertNull(fresh.restTransitionPlan.value)
                    pending = checkpoint(fresh)
                } finally {
                    fresh.cleanup()
                }
            }
            live.dwsm.setReadySkip()
            runCurrent()
            assertFalse(assertIs<RestTransitionPlan.NormalAdvance>(checkpoint(live).restTransitionPlan).repeatLast)
        } finally {
            live.cleanup()
        }
    }

    @Test
    fun `repeat survives a restart before a different exercise with rest paused`() = runTest {
        val routine = WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 1, repsPerSet = 8)
        val live = setReadyDWSM(routine)
        val fresh = DWSMTestHarness(this)
        try {
            live.setActiveSummaryCountdownSeconds(10)
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.updateSetReadyReps(6)
            live.dwsm.startSetFromReady()
            runCurrent()
            val saved = finishToRest(live, 6)
            live.dwsm.toggleRestPause()
            runCurrent()
            val id = assertNotNull(saved.restTransitionPlan).actionIdentity()
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.RepeatLast(id))
            val queued = assertNotNull(live.activeSessionEngine.activeRuntimeDocumentForTest())
            assertTrue(queued.isRestPaused)
            resumeAfterRest(fresh, routine, queued, expectedSets = 1)
            val ready = assertIs<RoutineFlowState.SetReady>(fresh.coordinator.routineFlowState.value)
            assertEquals(0, ready.exerciseIndex)
            assertEquals(1, ready.setIndex)
            assertEquals(6, ready.adjustedReps)
            val loaded = assertNotNull(fresh.coordinator.loadedRoutine.value)
            assertEquals(1 to 0, fresh.dwsm.routineFlowManager.getNextStep(loaded, 0, ready.setIndex))
            assertFalse(fresh.coordinator.isRestPaused.value)
        } finally {
            live.cleanup()
            fresh.cleanup()
        }
    }

    @Test
    fun `skipping a repeat of the last set finishes the routine`() = runTest {
        val live = setReadyDWSM(WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 1))
        try {
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            val id = assertNotNull(finishToRest(live).restTransitionPlan).actionIdentity()
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.RepeatLast(id))
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.SkipRest(id))
            runCurrent()
            assertIs<RoutineFlowState.SetReady>(live.coordinator.routineFlowState.value)
            assertTrue(live.dwsm.canSkipFromReady())
            live.dwsm.setReadySkip()
            runCurrent()
            assertIs<RoutineFlowState.Complete>(live.coordinator.routineFlowState.value)
        } finally {
            live.cleanup()
        }
    }

    @Test
    fun `repeating clears the rack edit for the upcoming set`() = runTest {
        val base = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 2)
        val live = setReadyDWSM(base)
        try {
            live.fakeEquipmentRackRepo.saveItems(listOf(RackItem(id = "assist", name = "Band", weightKg = 10f)))
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            val id = assertNotNull(finishToRest(live).restTransitionPlan).actionIdentity()
            live.dwsm.updateActiveRackSelection(listOf("assist"))
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.RepeatLast(id))
            live.dwsm.applyRestTransitionAwait(RestTransitionCommand.SkipRest(id))
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            finishToRest(live)
            advanceTimeBy(61_000)
            runCurrent()
            assertEquals(1, live.coordinator.currentSetIndex.value)
            assertEquals(emptyList(), live.coordinator.activeRackItemIds.value)
        } finally {
            live.cleanup()
        }
    }

    @Test
    fun `restart during rest keeps sets added on set ready`() = checkAddedSetsAfterRestart(addWhileActive = false)

    @Test
    fun `restart during rest keeps sets added during the lift`() = checkAddedSetsAfterRestart(addWhileActive = true)

    private fun checkAddedSetsAfterRestart(addWhileActive: Boolean) = runTest {
        val plan = WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 1, repsPerSet = 8)
        val press = plan.exercises.first().copy(programMode = ProgramMode.Echo)
        for (amrap in listOf(false, true)) {
            val routine = plan.copy(exercises = listOf(press.copy(isAMRAP = amrap), plan.exercises.last()))
            val live = setReadyDWSM(routine)
            try {
                live.setActiveSummaryCountdownSeconds(10)
                live.fakeBleRepo.simulateConnect("Vee_Test")
                runCurrent()
                live.dwsm.updateSetReadyEccentricLoad(50)
                if (!amrap) live.dwsm.updateSetReadyReps(6)
                if (!addWhileActive) live.dwsm.addSetFromReady()
                live.dwsm.startSetFromReady()
                runCurrent()
                if (addWhileActive) {
                    val exercise = assertNotNull(live.coordinator.loadedRoutine.value).exercises.first()
                    live.dwsm.addSetDuringWorkout(exercise, 0)
                }
                for (index in 0..1) {
                    val saved = finishToRest(live, reps = if (amrap) 8 else 6)
                    assertEquals(index, saved.sourceSetIndex)
                    assertEquals(amrap, saved.sourceAuthority.isAmrap)
                    val fresh = DWSMTestHarness(this)
                    try {
                        resumeAfterRest(fresh, routine, saved)
                        assertEquals(2, assertNotNull(fresh.coordinator.loadedRoutine.value).exercises.first().sets)
                        val next = if (index == 0) 0 to 1 else 1 to 0
                        assertEquals(next, fresh.coordinator.currentExerciseIndex.value to fresh.coordinator.currentSetIndex.value)
                        if (index == 0) {
                            assertEquals(EccentricLoad.LOAD_50, fresh.coordinator.workoutParameters.value.eccentricLoad)
                        }
                    } finally {
                        fresh.cleanup()
                    }
                    if (index == 0) {
                        advanceTimeBy(61_000)
                        runCurrent()
                        assertIs<WorkoutState.Active>(live.coordinator.workoutState.value)
                        assertEquals(EccentricLoad.LOAD_50, live.coordinator.workoutParameters.value.eccentricLoad)
                    }
                }
                assertEquals(1, routine.exercises.first().sets)
            } finally {
                live.cleanup()
                runCurrent()
            }
        }
    }

    @Test
    fun `restart keeps the queued Echo set independent of later edits to the original`() = runTest {
        val plan = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 1, repsPerSet = 8)
        val press = plan.exercises.single().copy(programMode = ProgramMode.Echo)
        val routine = plan.copy(exercises = listOf(press))
        for (originalReps in listOf(8, 7)) {
            val live = setReadyDWSM(routine)
            val fresh = DWSMTestHarness(this)
            val changed = DWSMTestHarness(this)
            try {
                live.setActiveSummaryCountdownSeconds(10)
                live.fakeBleRepo.simulateConnect("Vee_Test")
                runCurrent()
                live.dwsm.updateSetReadyReps(6)
                live.dwsm.updateSetReadyEccentricLoad(50)
                live.dwsm.addSetFromReady()
                live.dwsm.updateSetReadyReps(originalReps)
                live.dwsm.startSetFromReady()
                runCurrent()
                val saved = finishToRest(live, reps = originalReps)
                assertEquals(originalReps, saved.sourceAuthority.targetReps)
                resumeAfterRest(fresh, routine, saved)
                assertEquals(1, fresh.coordinator.currentSetIndex.value)
                assertEquals(6, fresh.coordinator.workoutParameters.value.reps)
                assertEquals(EccentricLoad.LOAD_50, fresh.coordinator.workoutParameters.value.eccentricLoad)

                val edited = routine.copy(exercises = listOf(press.copy(setReps = listOf(9))))
                changed.fakeExerciseRepo.addExercise(press.exercise)
                installExistingTimerRuntime(changed, edited, saved)
                runCurrent()
                val handle = assertIs<RoutineResumeDiscovery.Candidate>(
                    changed.dwsm.discoverRoutineResume(edited, RoutineLaunchOrigin.DAILY_ROUTINES),
                ).handle
                assertIs<ActiveWorkoutRuntimeResumeResult.ManualSetReady>(changed.dwsm.resumeRoutine(handle))
            } finally {
                live.cleanup()
                fresh.cleanup()
                changed.cleanup()
                runCurrent()
            }
        }
    }

    @Test
    fun `restart honors edits made on the added set after it was queued`() = runTest {
        val plan = WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 1, repsPerSet = 8)
        val routine = plan.copy(exercises = plan.exercises.map {
            it.copy(exercise = it.exercise.copy(isBodyweightOverride = false), programMode = ProgramMode.Echo)
        })
        val live = setReadyDWSM(routine)
        val fresh = DWSMTestHarness(this)
        try {
            live.setActiveSummaryCountdownSeconds(10)
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.addSetFromReady()
            live.dwsm.setReadySkip()
            live.dwsm.updateSetReadyReps(6)
            live.dwsm.updateSetReadyEccentricLoad(50)
            live.dwsm.startSetFromReady()
            runCurrent()
            val saved = finishToRest(live, reps = 6)
            assertEquals(6, saved.sourceAuthority.targetReps)
            resumeAfterRest(fresh, routine, saved)
            val press = assertNotNull(fresh.coordinator.loadedRoutine.value).exercises.first()
            assertEquals(listOf(8, 6), press.setReps)
            assertEquals(EccentricLoad.LOAD_50, press.getEccentricLoadForSet(1))
            assertEquals(1, fresh.coordinator.currentExerciseIndex.value)
        } finally {
            live.cleanup()
            fresh.cleanup()
        }
    }

    @Test
    fun `restart before adding a set still returns to the unfinished curl`() = runTest {
        val plan = WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 1, repsPerSet = 8)
        val curl = plan.exercises.last().copy(
            exercise = plan.exercises.last().exercise.copy(isBodyweightOverride = false),
            setReps = listOf(8, 8),
        )
        val routine = plan.copy(exercises = listOf(plan.exercises.first(), curl))
        val live = setReadyDWSM(routine)
        val fresh = DWSMTestHarness(this)
        try {
            live.setActiveSummaryCountdownSeconds(10)
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            finishToRest(live)
            advanceTimeBy(61_000)
            runCurrent()
            val saved = finishToRest(live)
            assertEquals(1, saved.sourceExerciseIndex)
            resumeAfterRest(fresh, routine, saved)
            assertEquals(1, fresh.coordinator.currentSetIndex.value)
            fresh.dwsm.setReadyPrev()
            fresh.dwsm.setReadyPrev()
            fresh.dwsm.addSetFromReady()
            assertEquals(1, fresh.coordinator.currentSetIndex.value)
            val loaded = assertNotNull(fresh.coordinator.loadedRoutine.value)
            assertEquals(1 to 1, fresh.routineFlowManager.getNextStep(loaded, 0, 1))
        } finally {
            live.cleanup()
            fresh.cleanup()
        }
    }

    @Test
    fun `choosing another set keeps the clock and marks and opens Set Ready instead of starting`() = runTest {
        val live = setReadyDWSM(WorkoutStateFixtures.createTestRoutine(exerciseCount = 3, setsPerExercise = 2))
        try {
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            val saved = finishToRest(live)
            val sent = live.fakeBleRepo.commandsReceived.size

            live.dwsm.chooseNextSet(2, 1)
            runCurrent()
            val resting = assertIs<WorkoutState.Resting>(live.coordinator.workoutState.value)
            assertEquals(2 to 1, resting.nextExerciseIndex to resting.currentSet)
            assertTrue(resting.nextSetChosen)
            assertEquals(saved.restDeadlineEpochMs, live.activeSessionEngine.activeRuntimeDocumentForTest()?.restDeadlineEpochMs)

            // Back to the routine's own next set, then away again.
            live.dwsm.chooseNextSet(0, 1)
            runCurrent()
            assertFalse(assertIs<WorkoutState.Resting>(live.coordinator.workoutState.value).nextSetChosen)
            live.dwsm.chooseNextSet(2, 1)
            advanceTimeBy(61_000)
            runCurrent()

            assertIs<WorkoutState.Idle>(live.coordinator.workoutState.value)
            val ready = assertIs<RoutineFlowState.SetReady>(live.coordinator.routineFlowState.value)
            assertEquals(2 to 1, ready.exerciseIndex to ready.setIndex)
            assertEquals(sent, live.fakeBleRepo.commandsReceived.size, "a chosen set never starts the trainer")
            assertEquals(emptySet(), live.coordinator.completedExercises.value)
            assertEquals(emptySet(), live.coordinator.skippedExercises.value)
            assertEquals(setOf(0 to 0), live.coordinator.completedRoutineSets.value)
        } finally {
            live.cleanup()
        }
    }

    @Test
    fun `a chosen set survives a restart during rest`() = runTest {
        val routine = WorkoutStateFixtures.createTestRoutine(exerciseCount = 3, setsPerExercise = 2)
        val live = setReadyDWSM(routine)
        val fresh = DWSMTestHarness(this)
        try {
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            finishToRest(live)
            live.dwsm.chooseNextSet(1, 1)
            runCurrent()
            val saved = assertNotNull(live.activeSessionEngine.activeRuntimeDocumentForTest())
            resumeAfterRest(fresh, routine, saved)
            val ready = assertIs<RoutineFlowState.SetReady>(fresh.coordinator.routineFlowState.value)
            assertEquals(1 to 1, ready.exerciseIndex to ready.setIndex)
            assertEquals(setOf(0 to 0), fresh.coordinator.completedRoutineSets.value)
        } finally {
            live.cleanup()
            fresh.cleanup()
        }
    }

    @Test
    fun `choosing a finished set repeats it without replacing the first attempt`() = runTest {
        val live = setReadyDWSM(WorkoutStateFixtures.createTestRoutine(exerciseCount = 3, setsPerExercise = 2))
        try {
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.enterSetReady(2, 0)
            live.coordinator._completedRoutineSetKeys.value = setOf(0 to 0, 0 to 1, 1 to 0, 1 to 1)
            live.dwsm.startSetFromReady()
            runCurrent()
            finishToRest(live)
            live.dwsm.chooseNextSet(0, 0)
            advanceTimeBy(61_000)
            runCurrent()
            val ready = assertIs<RoutineFlowState.SetReady>(live.coordinator.routineFlowState.value)
            assertEquals(0 to 2, ready.exerciseIndex to ready.setIndex)
            val routine = assertNotNull(live.coordinator.loadedRoutine.value)
            assertEquals(0, routine.exercises.first().repeatedSetIndex(2))
            // The first two exercises are finished, so the routine picks up at the set still open.
            assertEquals(2 to 1, live.routineFlowManager.getNextStep(routine, 0, 2))
        } finally {
            live.cleanup()
        }
    }

    @Test
    fun `a set chosen on the summary follows a full rest`() = runTest {
        val live = setReadyDWSM(WorkoutStateFixtures.createTestRoutine(exerciseCount = 3, setsPerExercise = 2))
        try {
            live.setActiveSummaryCountdownSeconds(10)
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            live.coordinator._repCount.value = RepCount(workingReps = 8, isWarmupComplete = true)
            val engine = live.activeSessionEngine
            engine.handleSetCompletion(engine.currentExecutionLeaseForTest(), SetEndReason.TARGET_REPS_REACHED)
            advanceTimeBy(1_000)
            assertIs<WorkoutState.SetSummary>(live.coordinator.workoutState.value)
            live.dwsm.chooseNextSet(2, 0)
            advanceTimeBy(1_000)
            val resting = assertIs<WorkoutState.Resting>(live.coordinator.workoutState.value)
            assertEquals(2 to 0, resting.nextExerciseIndex to resting.currentSet)
            assertTrue(resting.nextSetChosen)
        } finally {
            live.cleanup()
        }
    }

    @Test
    fun `rest that runs out behind an open sheet opens Set Ready when it closes`() = runTest {
        val live = setReadyDWSM(WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 2))
        try {
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            finishToRest(live)
            val sent = live.fakeBleRepo.commandsReceived.size
            live.dwsm.setRestHold(RestHold.DIALOG, true)
            advanceTimeBy(70_000)
            assertIs<WorkoutState.Resting>(live.coordinator.workoutState.value)
            live.dwsm.setRestHold(RestHold.DIALOG, false)
            advanceTimeBy(1_000)
            runCurrent()
            assertIs<WorkoutState.Idle>(live.coordinator.workoutState.value)
            val ready = assertIs<RoutineFlowState.SetReady>(live.coordinator.routineFlowState.value)
            assertEquals(0 to 1, ready.exerciseIndex to ready.setIndex)
            assertEquals(sent, live.fakeBleRepo.commandsReceived.size)
        } finally {
            live.cleanup()
        }
    }

    @Test
    fun `a single exercise rest that ran out behind a dialog waits for Skip Rest`() = runTest {
        val source = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 2)
        val live = setReadyDWSM(source.copy(id = DefaultWorkoutSessionManager.TEMP_SINGLE_EXERCISE_PREFIX + "x"))
        try {
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            live.coordinator._repCount.value = RepCount(workingReps = 8, isWarmupComplete = true)
            val engine = live.activeSessionEngine
            engine.handleSetCompletion(engine.currentExecutionLeaseForTest(), SetEndReason.TARGET_REPS_REACHED)
            advanceTimeBy(1_000)
            live.dwsm.proceedFromSummary()
            advanceTimeBy(1_000)
            live.dwsm.setRestHold(RestHold.DIALOG, true)
            advanceTimeBy(90_000)
            live.dwsm.setRestHold(RestHold.DIALOG, false)
            advanceTimeBy(5_000)
            assertIs<WorkoutState.Resting>(live.coordinator.workoutState.value)
            live.dwsm.skipRest()
            advanceTimeBy(1_000)
            runCurrent()
            assertIs<WorkoutState.Active>(live.coordinator.workoutState.value)
            assertEquals(1, live.coordinator.currentSetIndex.value)
        } finally {
            live.cleanup()
        }
    }

    @Test
    fun `an exercise is completed by its last open set and not its last numbered one`() = runTest {
        val live = setReadyDWSM(WorkoutStateFixtures.createTestRoutine(exerciseCount = 3, setsPerExercise = 2))
        try {
            live.fakeBleRepo.simulateConnect("Vee_Test")
            runCurrent()
            live.dwsm.enterSetReady(0, 1)
            live.dwsm.startSetFromReady()
            runCurrent()
            finishToRest(live)
            assertEquals(emptySet(), live.coordinator.completedExercises.value, "set 1 is still open")
            live.dwsm.chooseNextSet(0, 0)
            advanceTimeBy(61_000)
            runCurrent()
            live.dwsm.startSetFromReady()
            runCurrent()
            finishToRest(live)
            assertEquals(setOf(0), live.coordinator.completedExercises.value)
        } finally {
            live.cleanup()
        }
    }

    private suspend fun TestScope.finishToRest(live: DWSMTestHarness, reps: Int = 8): ActiveWorkoutRuntimeDocument {
        live.coordinator._repCount.value = RepCount(workingReps = reps, isWarmupComplete = true)
        val engine = live.activeSessionEngine
        engine.handleSetCompletion(engine.currentExecutionLeaseForTest(), SetEndReason.TARGET_REPS_REACHED)
        advanceTimeBy(1_000)
        live.dwsm.proceedFromSummary()
        advanceTimeBy(1_000)
        assertIs<WorkoutState.Resting>(live.coordinator.workoutState.value)
        return assertNotNull(engine.activeRuntimeDocumentForTest())
    }

    private suspend fun TestScope.resumeAfterRest(
        fresh: DWSMTestHarness,
        routine: Routine,
        saved: ActiveWorkoutRuntimeDocument,
        expectedSets: Int = 2,
    ) {
        val restored = Json.decodeFromString<ActiveWorkoutRuntimeDocument>(Json.encodeToString(saved))
        routine.exercises.forEach { fresh.fakeExerciseRepo.addExercise(it.exercise) }
        installExistingTimerRuntime(fresh, routine, restored)
        runCurrent()
        val handle = assertIs<RoutineResumeDiscovery.Candidate>(
            fresh.dwsm.discoverRoutineResume(routine, RoutineLaunchOrigin.DAILY_ROUTINES),
        ).handle
        assertEquals(expectedSets, handle.progressInfo.totalSets)
        assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(fresh.dwsm.resumeRoutine(handle))
        runCurrent()
        val rest = assertIs<RestTransitionPlan.NormalAdvance>(fresh.restTransitionPlan.value)
        if (rest.repeatLast) {
            val watch = fresh.coordinator.watchSetProgress(formatWeight = { it.toString() }).first()
            assertEquals(WatchSetPhase.REST, watch.phase)
            assertEquals(6, watch.targetReps)
            assertEquals(1, watch.exerciseNumber)
        }
        fresh.dwsm.applyRestTransitionAwait(RestTransitionCommand.SkipRest(rest.actionIdentity()))
        runCurrent()
    }

    @Test
    fun `a swap made after set 1 of the same exercise survives a restart and the restored rest refuses new swaps`() = runTest {
        val wallClockEpochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val harness = DWSMTestHarness(this, wallClockMillisProvider = { wallClockEpochMs })
        try {
            val routine = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 2, weightKg = 25f)
            val prescribed = routine.exercises.first().exercise
            val alternate = com.devil.phoenixproject.testutil.TestFixtures.squat
            harness.fakeExerciseRepo.addExercise(prescribed)
            harness.fakeExerciseRepo.addExercise(alternate)
            // Set 1 ran (and recorded) the prescribed exercise; the remaining sets were swapped.
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "restored-swap",
                restDeadlineEpochMs = wallClockEpochMs + 30_000L,
                routineOverride = routine,
                exerciseSubstitutions = listOf(
                    ExerciseSubstitutionSnapshot(routine.exercises.first().id, alternate.id, alternate.name),
                ),
            )

            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(harness.dwsm.resumeRoutine(installed.handle))
            runCurrent()

            val restored = assertNotNull(harness.coordinator.loadedRoutine.value).exercises.first()
            assertEquals(alternate.id, restored.exercise.id, "the restart keeps running the alternate")
            assertEquals(prescribed.id, restored.swappedFrom?.id)
            assertFalse(harness.dwsm.canSwapExercise(0), "a restored rest refuses new swaps")
            assertFalse(harness.dwsm.swapExercise(0, null))
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `a restart rejects a recorded exercise this session never ran as an alternate`() = runTest {
        val wallClockEpochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val harness = DWSMTestHarness(this, wallClockMillisProvider = { wallClockEpochMs })
        try {
            val routine = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 2, weightKg = 25f)
            val stale = com.devil.phoenixproject.testutil.TestFixtures.squat
            harness.fakeExerciseRepo.addExercise(routine.exercises.first().exercise)
            harness.fakeExerciseRepo.addExercise(stale)
            // The recorded command names an exercise the template no longer prescribes and no
            // set of this session ran as an alternate (e.g. the routine was edited).
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "restored-stale",
                restDeadlineEpochMs = wallClockEpochMs + 30_000L,
                routineOverride = routine,
                recordedExercise = stale,
            )

            assertFalse(harness.dwsm.resumeRoutine(installed.handle) is ActiveWorkoutRuntimeResumeResult.RestoredRest)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `a restart never restores a swap to another exercise type`() = runTest {
        val wallClockEpochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val harness = DWSMTestHarness(this, wallClockMillisProvider = { wallClockEpochMs })
        try {
            val routine = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 2, weightKg = 25f)
            val plank = com.devil.phoenixproject.domain.model.Exercise(
                id = "plank-001",
                name = "Plank",
                muscleGroup = "Core",
                isBodyweightOverride = true,
            )
            harness.fakeExerciseRepo.addExercise(routine.exercises.first().exercise)
            harness.fakeExerciseRepo.addExercise(plank)
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "restored-swap-bodyweight",
                restDeadlineEpochMs = wallClockEpochMs + 30_000L,
                routineOverride = routine,
                exerciseSubstitutions = listOf(
                    ExerciseSubstitutionSnapshot(routine.exercises.first().id, plank.id, plank.name),
                ),
            )

            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(harness.dwsm.resumeRoutine(installed.handle))
            runCurrent()

            // Live swaps keep the exercise type; a stored cross-type swap (older document, or a
            // library entry whose type changed) is dropped and the prescribed exercise runs.
            assertEquals(routine.exercises.first().exercise.id, assertNotNull(harness.coordinator.loadedRoutine.value).exercises.first().exercise.id)
            assertFalse(harness.coordinator.sessionBodyweightState.value.routineHasBodyweight)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `a restart after swapping back to the prescribed exercise validates the set that ran on the alternate`() = runTest {
        val wallClockEpochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val harness = DWSMTestHarness(this, wallClockMillisProvider = { wallClockEpochMs })
        try {
            val routine = WorkoutStateFixtures.createTestRoutine(exerciseCount = 1, setsPerExercise = 2, weightKg = 25f)
            val prescribed = routine.exercises.first().exercise
            val alternate = com.devil.phoenixproject.testutil.TestFixtures.squat
            harness.fakeExerciseRepo.addExercise(prescribed)
            harness.fakeExerciseRepo.addExercise(alternate)
            // Set 1 ran on the alternate; the user then swapped back (no substitution left).
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "restored-swap-back",
                restDeadlineEpochMs = wallClockEpochMs + 30_000L,
                routineOverride = routine,
                recordedExercise = alternate,
                performedAlternates = listOf(
                    ExerciseSubstitutionSnapshot(routine.exercises.first().id, alternate.id, alternate.name),
                ),
            )

            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(harness.dwsm.resumeRoutine(installed.handle))
            runCurrent()

            val restored = assertNotNull(harness.coordinator.loadedRoutine.value).exercises.first()
            assertEquals(prescribed.id, restored.exercise.id, "the remaining sets run as prescribed")
            assertNull(restored.swappedFrom)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `backward wall clock clamps once then the restored monotonic timer decreases`() = runTest {
        val frozenWallClockEpochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val harness = DWSMTestHarness(this, wallClockMillisProvider = { frozenWallClockEpochMs })
        try {
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "backward-clock",
                restDeadlineEpochMs = frozenWallClockEpochMs + 3_600_000L,
            )

            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                harness.dwsm.resumeRoutine(installed.handle),
            )
            runCurrent()

            assertEquals(60, harness.coordinator._restSecondsRemaining.value)
            assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())

            advanceTimeBy(1_100L)
            runCurrent()

            assertEquals(59, harness.coordinator._restSecondsRemaining.value)
            assertEquals(
                59,
                assertIs<WorkoutState.Resting>(harness.coordinator.workoutState.value).restSecondsRemaining,
            )
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `paused restored rest retains owner and exact remaining time without a job`() = runTest {
        val wallClockEpochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val harness = DWSMTestHarness(this, wallClockMillisProvider = { wallClockEpochMs })
        try {
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "paused-timer",
                restDeadlineEpochMs = null,
                pausedRestRemainingSeconds = 17,
                isRestPaused = true,
            )

            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                harness.dwsm.resumeRoutine(installed.handle),
            )
            runCurrent()

            val restoredOwner = assertNotNull(harness.activeSessionEngine.currentRestoredRuntimeOwnerForTest())
            assertEquals(restoredOwner, harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
            assertEquals(17, harness.coordinator._restSecondsRemaining.value)
            assertEquals(
                17,
                assertIs<WorkoutState.Resting>(harness.coordinator.workoutState.value).restSecondsRemaining,
            )
            assertTrue(harness.coordinator.isRestPaused.value)
            assertNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())
            assertNull(harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest())
            assertNull(harness.coordinator.restTimerJob)
            assertNull(harness.coordinator.restDeadlineElapsedRealtimeMs)

            advanceTimeBy(5_000L)
            runCurrent()

            assertEquals(17, harness.coordinator._restSecondsRemaining.value)
            assertNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())
            assertNull(harness.coordinator.restTimerJob)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `forward expired and missing deadlines retain owner at zero without a job`() = runTest {
        val epochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val cases = listOf(
            ZeroDeadlineCase(
                label = "forward wall clock",
                nowEpochMs = epochMs + 3_600_000L,
                deadlineEpochMs = epochMs + 30_000L,
            ),
            ZeroDeadlineCase(
                label = "expired deadline",
                nowEpochMs = epochMs,
                deadlineEpochMs = epochMs,
            ),
            ZeroDeadlineCase(
                label = "missing deadline",
                nowEpochMs = epochMs,
                deadlineEpochMs = null,
            ),
        )

        cases.forEachIndexed { index, case ->
            val harness = DWSMTestHarness(this, wallClockMillisProvider = { case.nowEpochMs })
            try {
                val installed = installTimerRuntime(
                    harness = harness,
                    routineSessionId = "zero-deadline-$index",
                    restDeadlineEpochMs = case.deadlineEpochMs,
                )

                assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                    harness.dwsm.resumeRoutine(installed.handle),
                    case.label,
                )
                runCurrent()

                val restoredOwner = assertNotNull(
                    harness.activeSessionEngine.currentRestoredRuntimeOwnerForTest(),
                    case.label,
                )
                assertEquals(
                    restoredOwner,
                    harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest(),
                    case.label,
                )
                assertEquals(0, harness.coordinator._restSecondsRemaining.value, case.label)
                assertEquals(
                    0,
                    assertIs<WorkoutState.Resting>(harness.coordinator.workoutState.value).restSecondsRemaining,
                    case.label,
                )
                assertNull(harness.coordinator.restTimerJob, case.label)
                assertNull(harness.coordinator.restDeadlineElapsedRealtimeMs, case.label)
                assertNull(
                    harness.activeSessionEngine.currentRestoredRestTimerJobForTest(),
                    case.label,
                )
                assertNull(
                    harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest(),
                    case.label,
                )
                assertEquals(installed.document.restTransitionPlan, harness.restTransitionPlan.value, case.label)
            } finally {
                harness.cleanup()
                runCurrent()
            }
        }
    }

    @Test
    fun `duplicate exact Resume retains identical restored timer owner and job`() = runTest {
        val wallClockEpochMs = DWSMTestHarness.TEST_WALL_CLOCK_EPOCH_MS
        val harness = DWSMTestHarness(this, wallClockMillisProvider = { wallClockEpochMs })
        try {
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "duplicate-resume",
                restDeadlineEpochMs = wallClockEpochMs + 30_000L,
            )

            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                harness.dwsm.resumeRoutine(installed.handle),
            )
            runCurrent()
            val firstOwner = assertNotNull(
                harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest(),
            )
            val firstJob: Job = assertNotNull(
                harness.activeSessionEngine.currentRestoredRestTimerJobForTest(),
            )

            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                harness.dwsm.resumeRoutine(installed.handle),
            )
            runCurrent()

            assertEquals(firstOwner, harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
            assertTrue(harness.activeSessionEngine.currentRestoredRestTimerJobForTest() === firstJob)
            assertNull(harness.coordinator.restTimerJob)
            assertNull(harness.coordinator.restDeadlineElapsedRealtimeMs)
            assertTrue(firstJob.isActive)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun `restored active timer expiry stays manual for every durable plan even with autoplay enabled`() = runTest {
        enumValues<TimerPlanCase>().forEach { planCase ->
            val harness = enabledTimerHarness()
            try {
                harness.setActiveSummaryCountdownSeconds(10)
                runCurrent()
                harness.fakeBleRepo.simulateConnect("Vee_Test")
                val installed = installTimerRuntime(
                    harness = harness,
                    routineSessionId = "manual-expiry-${planCase.name.lowercase()}",
                    restDeadlineEpochMs = harness.nowMs + 2_000L,
                    planCase = planCase,
                )

                assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                    harness.dwsm.resumeRoutine(installed.handle),
                    planCase.name,
                )
                runCurrent()
                assertIs<MachineTeardownState.Ready>(harness.dwsm.machineTeardownState.value, planCase.name)
                val timerOwner = assertNotNull(
                    harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest(),
                    planCase.name,
                )
                val timerJob = assertNotNull(
                    harness.activeSessionEngine.currentRestoredRestTimerJobForTest(),
                    planCase.name,
                )
                val timerDeadline = assertNotNull(
                    harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest(),
                    planCase.name,
                )
                val durablePlan = assertNotNull(installed.document.restTransitionPlan, planCase.name)
                val replacementsBeforeExpiry = harness.fakeActiveWorkoutRuntimeRepository.replacements.size
                val navigationLookupsBeforeExpiry = harness.dwsm.restTransitionNavigationLookupsForTest
                val commandsBeforeExpiry = harness.fakeBleRepo.commandsReceived.size
                val configurationsBeforeExpiry = harness.fakeBleRepo.programCommands.size

                assertTrue(timerJob.isActive, planCase.name)
                assertTrue(timerDeadline > 0L, planCase.name)
                assertNull(
                    harness.activeSessionEngine.currentRestoredAcceptedRetryPermissionOwnerForTest(),
                    planCase.name,
                )
                assertNull(harness.activeSessionEngine.currentExecutionLeaseOrNull(), planCase.name)

                advanceTimeBy(2_100L)
                runCurrent()

                assertEquals(
                    0,
                    assertIs<WorkoutState.Resting>(
                        harness.coordinator.workoutState.value,
                        planCase.name,
                    ).restSecondsRemaining,
                    planCase.name,
                )
                assertEquals(
                    timerOwner,
                    harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest(),
                    planCase.name,
                )
                assertNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest(), planCase.name)
                assertNull(
                    harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest(),
                    planCase.name,
                )
                assertFalse(timerJob.isActive, planCase.name)
                assertEquals(installed.document, harness.activeSessionEngine.activeRuntimeDocumentForTest(), planCase.name)
                assertEquals(durablePlan, harness.restTransitionPlan.value, planCase.name)
                assertEquals(
                    installed.document,
                    harness.fakeActiveWorkoutRuntimeRepository.committedDocument(
                        installed.document.profileId,
                        installed.document.routineSessionId,
                    ),
                    planCase.name,
                )
                assertEquals(
                    replacementsBeforeExpiry,
                    harness.fakeActiveWorkoutRuntimeRepository.replacements.size,
                    planCase.name,
                )
                assertEquals(navigationLookupsBeforeExpiry, harness.dwsm.restTransitionNavigationLookupsForTest, planCase.name)
                assertNull(
                    harness.activeSessionEngine.currentRestoredAcceptedRetryPermissionOwnerForTest(),
                    planCase.name,
                )
                assertNull(harness.activeSessionEngine.currentExecutionLeaseOrNull(), planCase.name)
                assertEquals(commandsBeforeExpiry, harness.fakeBleRepo.commandsReceived.size, planCase.name)
                assertEquals(configurationsBeforeExpiry, harness.fakeBleRepo.programCommands.size, planCase.name)
            } finally {
                harness.cleanup()
                runCurrent()
            }
        }
    }

    @Test
    fun `restored unresolved decisions migrate the exact active timer without restarting it`() = runTest {
        listOf(false, true).forEach { accept ->
            val harness = enabledTimerHarness()
            try {
                harness.fakeBleRepo.simulateConnect("Vee_Test")
                val installed = installTimerRuntime(
                    harness = harness,
                    routineSessionId = if (accept) "timer-decision-accept" else "timer-decision-decline",
                    restDeadlineEpochMs = harness.nowMs + 30_000L,
                    planCase = TimerPlanCase.UNRESOLVED,
                )
                assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                    harness.dwsm.resumeRoutine(installed.handle),
                )
                runCurrent()

                val unresolved = assertIs<RestTransitionPlan.UnresolvedDropOffer>(harness.restTransitionPlan.value)
                val timerOwner = assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
                val timerJob = assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())
                val timerDeadline = assertNotNull(
                    harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest(),
                )
                val initialRemaining = harness.coordinator._restSecondsRemaining.value
                val command = if (accept) {
                    RestTransitionCommand.Accept(unresolved.actionIdentity(), DropPercentage.TWENTY)
                } else {
                    RestTransitionCommand.Decline(unresolved.actionIdentity())
                }

                assertIs<RestTransitionReduction.Changed>(
                    harness.activeSessionEngine.applyRestTransitionAwait(command),
                )

                assertEquals(timerOwner, harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
                assertTrue(harness.activeSessionEngine.currentRestoredRestTimerJobForTest() === timerJob)
                assertEquals(
                    timerDeadline,
                    harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest(),
                )
                assertTrue(timerJob.isActive)
                if (accept) {
                    assertIs<RestTransitionPlan.AcceptedRetry>(harness.restTransitionPlan.value)
                } else {
                    assertIs<RestTransitionPlan.Declined>(harness.restTransitionPlan.value)
                }

                advanceTimeBy(1_100L)
                runCurrent()

                assertTrue(harness.activeSessionEngine.currentRestoredRestTimerJobForTest() === timerJob)
                assertTrue(harness.coordinator._restSecondsRemaining.value < initialRemaining)
            } finally {
                harness.cleanup()
                runCurrent()
            }
        }
    }

    @Test
    fun `restored decision timer preserves precommit cancellation and reconciles postcommit cancellation`() = runTest {
        listOf(false, true).forEach { committed ->
            val harness = enabledTimerHarness()
            try {
                harness.fakeBleRepo.simulateConnect("Vee_Test")
                val installed = installTimerRuntime(
                    harness = harness,
                    routineSessionId = if (committed) {
                        "timer-decision-postcommit-cancel"
                    } else {
                        "timer-decision-precommit-cancel"
                    },
                    restDeadlineEpochMs = harness.nowMs + 30_000L,
                    planCase = TimerPlanCase.UNRESOLVED,
                )
                assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                    harness.dwsm.resumeRoutine(installed.handle),
                )
                runCurrent()

                val unresolved = assertIs<RestTransitionPlan.UnresolvedDropOffer>(harness.restTransitionPlan.value)
                val timerOwner = assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
                val timerJob = assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())
                val timerDeadline = assertNotNull(
                    harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest(),
                )
                val cancellation = CancellationException(
                    if (committed) "decision-postcommit" else "decision-precommit",
                )
                if (committed) {
                    harness.fakeActiveWorkoutRuntimeRepository.afterReplaceCommit = { document ->
                        if (document.restTransitionPlan is RestTransitionPlan.AcceptedRetry) {
                            harness.fakeActiveWorkoutRuntimeRepository.afterReplaceCommit = null
                            throw cancellation
                        }
                    }
                } else {
                    harness.fakeActiveWorkoutRuntimeRepository.cancellationOnNextReplace = cancellation
                }

                val thrown = assertFailsWith<CancellationException> {
                    harness.activeSessionEngine.applyRestTransitionAwait(
                        RestTransitionCommand.Accept(
                            identity = unresolved.actionIdentity(),
                            percentage = DropPercentage.TWENTY,
                        ),
                    )
                }

                assertEquals(cancellation.message, thrown.message)
                assertEquals(timerOwner, harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
                assertTrue(harness.activeSessionEngine.currentRestoredRestTimerJobForTest() === timerJob)
                assertEquals(
                    timerDeadline,
                    harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest(),
                )
                assertTrue(timerJob.isActive)
                val durable = assertNotNull(
                    harness.fakeActiveWorkoutRuntimeRepository.committedDocument(
                        installed.document.profileId,
                        installed.document.routineSessionId,
                    ),
                )
                if (committed) {
                    assertIs<RestTransitionPlan.AcceptedRetry>(durable.restTransitionPlan)
                    assertIs<RestTransitionPlan.AcceptedRetry>(harness.restTransitionPlan.value)
                    assertEquals(durable, harness.activeSessionEngine.activeRuntimeDocumentForTest())
                } else {
                    assertEquals(installed.document, durable)
                    assertEquals(unresolved, harness.restTransitionPlan.value)
                    assertEquals(installed.document, harness.activeSessionEngine.activeRuntimeDocumentForTest())
                }
            } finally {
                harness.cleanup()
                runCurrent()
            }
        }
    }

    @Test
    fun `durable restored normal clear immediately detaches only its exact timer`() = runTest {
        val harness = enabledTimerHarness()
        try {
            harness.fakeBleRepo.simulateConnect("Vee_Test")
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "timer-normal-clear",
                restDeadlineEpochMs = harness.nowMs + 30_000L,
            )
            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                harness.dwsm.resumeRoutine(installed.handle),
            )
            runCurrent()
            val plan = assertIs<RestTransitionPlan.NormalAdvance>(harness.restTransitionPlan.value)
            val timerJob = assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())

            assertIs<RestTransitionReduction.DispatchNormal>(
                harness.activeSessionEngine.applyRestTransitionAwait(
                    RestTransitionCommand.SkipRest(plan.actionIdentity()),
                ),
            )
            runCurrent()

            assertNull(harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
            assertNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())
            assertNull(harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest())
            assertFalse(timerJob.isActive)
            assertNull(harness.restTransitionPlan.value)
            assertNull(
                harness.fakeActiveWorkoutRuntimeRepository.committedDocument(
                    installed.document.profileId,
                    installed.document.routineSessionId,
                )?.restTransitionPlan,
            )
        } finally {
            harness.cleanup()
            runCurrent()
        }
    }

    @Test
    fun `restored timer controls persist and retain exactly one monotonic owner`() = runTest {
        val harness = enabledTimerHarness()
        try {
            harness.fakeBleRepo.simulateConnect("Vee_Test")
            val installed = installTimerRuntime(
                harness = harness,
                routineSessionId = "timer-controls",
                restDeadlineEpochMs = harness.nowMs + 30_000L,
            )
            assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                harness.dwsm.resumeRoutine(installed.handle),
            )
            runCurrent()

            val owner = assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
            val initialJob = assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())
            val initialDeadline = assertNotNull(
                harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest(),
            )

            harness.dwsm.extendRestTime(10)
            runCurrent()

            assertEquals(owner, harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
            assertTrue(harness.activeSessionEngine.currentRestoredRestTimerJobForTest() === initialJob)
            assertEquals(initialDeadline + 10_000L, harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest())
            assertEquals(40, harness.coordinator._restSecondsRemaining.value)
            assertEquals(70, harness.coordinator._restOriginalDuration.value)
            val extended = assertNotNull(
                harness.fakeActiveWorkoutRuntimeRepository.committedDocument(
                    installed.document.profileId,
                    installed.document.routineSessionId,
                ),
            )
            assertEquals(70, extended.originalRestDurationSeconds)
            assertFalse(extended.isRestPaused)
            assertNull(extended.pausedRestRemainingSeconds)

            harness.dwsm.toggleRestPause()
            runCurrent()

            assertEquals(owner, harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
            assertTrue(harness.coordinator.isRestPaused.value)
            assertEquals(40, harness.coordinator._restSecondsRemaining.value)
            assertNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())
            assertNull(harness.activeSessionEngine.currentRestoredRestTimerDeadlineElapsedRealtimeMsForTest())
            assertFalse(initialJob.isActive)
            val paused = assertNotNull(
                harness.fakeActiveWorkoutRuntimeRepository.committedDocument(
                    installed.document.profileId,
                    installed.document.routineSessionId,
                ),
            )
            assertTrue(paused.isRestPaused)
            assertEquals(40, paused.pausedRestRemainingSeconds)
            assertNull(paused.restDeadlineEpochMs)

            harness.dwsm.toggleRestPause()
            runCurrent()

            val resumedJob = assertNotNull(harness.activeSessionEngine.currentRestoredRestTimerJobForTest())
            assertTrue(resumedJob !== initialJob)
            assertTrue(resumedJob.isActive)
            assertFalse(harness.coordinator.isRestPaused.value)
            assertEquals(40, harness.coordinator._restSecondsRemaining.value)

            advanceTimeBy(1_100L)
            runCurrent()
            assertEquals(39, harness.coordinator._restSecondsRemaining.value)

            harness.dwsm.resetRestTimer()
            runCurrent()

            assertEquals(owner, harness.activeSessionEngine.currentRestoredRestTimerOwnerForTest())
            assertTrue(harness.activeSessionEngine.currentRestoredRestTimerJobForTest() === resumedJob)
            assertTrue(resumedJob.isActive)
            assertFalse(harness.coordinator.isRestPaused.value)
            assertEquals(70, harness.coordinator._restSecondsRemaining.value)
            assertEquals(70, harness.coordinator._restOriginalDuration.value)
            val reset = assertNotNull(
                harness.fakeActiveWorkoutRuntimeRepository.committedDocument(
                    installed.document.profileId,
                    installed.document.routineSessionId,
                ),
            )
            assertFalse(reset.isRestPaused)
            assertEquals(70, reset.originalRestDurationSeconds)
            assertNull(reset.pausedRestRemainingSeconds)
        } finally {
            harness.cleanup()
            runCurrent()
        }
    }

    @Test
    fun `extended normal unresolved and declined rests remain cold resumable`() = runTest {
        listOf(TimerPlanCase.NORMAL, TimerPlanCase.UNRESOLVED, TimerPlanCase.DECLINED).forEach { planCase ->
            val sourceHarness = enabledTimerHarness()
            var freshHarness: DWSMTestHarness? = null
            try {
                sourceHarness.fakeBleRepo.simulateConnect("Vee_Test")
                val installed = installTimerRuntime(
                    harness = sourceHarness,
                    routineSessionId = "cold-extended-${planCase.name.lowercase()}",
                    restDeadlineEpochMs = sourceHarness.nowMs + 30_000L,
                    planCase = planCase,
                )
                assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                    sourceHarness.dwsm.resumeRoutine(installed.handle),
                    planCase.name,
                )
                runCurrent()

                sourceHarness.dwsm.extendRestTime(10)
                runCurrent()

                val extended = assertNotNull(
                    sourceHarness.fakeActiveWorkoutRuntimeRepository.committedDocument(
                        installed.document.profileId,
                        installed.document.routineSessionId,
                    ),
                    planCase.name,
                )
                assertEquals(70, extended.originalRestDurationSeconds, planCase.name)
                assertEquals(70, embeddedNormalPlan(extended.restTransitionPlan).restDurationSeconds, planCase.name)

                sourceHarness.cleanup()
                runCurrent()

                freshHarness = enabledTimerHarness()
                installExistingTimerRuntime(
                    harness = freshHarness,
                    routine = installed.routine,
                    document = extended,
                )
                val freshHandle = assertIs<RoutineResumeHandle.Persisted>(
                    assertIs<RoutineResumeDiscovery.Candidate>(
                        freshHarness.dwsm.discoverRoutineResume(
                            installed.routine,
                            RoutineLaunchOrigin.DAILY_ROUTINES,
                        ),
                        planCase.name,
                    ).handle,
                    planCase.name,
                )

                assertIs<ActiveWorkoutRuntimeResumeResult.RestoredRest>(
                    freshHarness.dwsm.resumeRoutine(freshHandle),
                    planCase.name,
                )
                runCurrent()
                assertEquals(70, freshHarness.coordinator._restOriginalDuration.value, planCase.name)
                assertEquals(extended.restTransitionPlan, freshHarness.restTransitionPlan.value, planCase.name)
            } finally {
                freshHarness?.cleanup()
                sourceHarness.cleanup()
                runCurrent()
            }
        }
    }

    private data class ZeroDeadlineCase(
        val label: String,
        val nowEpochMs: Long,
        val deadlineEpochMs: Long?,
    )

    private data class InstalledTimerRuntime(
        val document: ActiveWorkoutRuntimeDocument,
        val handle: RoutineResumeHandle.Persisted,
        val routine: Routine,
    )

    private suspend fun installTimerRuntime(
        harness: DWSMTestHarness,
        routineSessionId: String,
        restDeadlineEpochMs: Long?,
        pausedRestRemainingSeconds: Int? = null,
        isRestPaused: Boolean = false,
        planCase: TimerPlanCase = TimerPlanCase.NORMAL,
        routineOverride: Routine? = null,
        exerciseSubstitutions: List<ExerciseSubstitutionSnapshot> = emptyList(),
        recordedExercise: com.devil.phoenixproject.domain.model.Exercise? = null,
        performedAlternates: List<ExerciseSubstitutionSnapshot> = emptyList(),
        loadOverlays: List<ExerciseLoadOverlay> = emptyList(),
    ): InstalledTimerRuntime {
        val routine = routineOverride ?: WorkoutStateFixtures.createTestRoutine(
            exerciseCount = 1,
            setsPerExercise = 2,
            weightKg = 25f,
        )
        val exercise = routine.exercises.first()
        val profileId = harness.fakeUserProfileRepo.activeProfile.value?.id ?: "default"
        val sourceStableSessionId = "source-$routineSessionId"
        val logicalSetKey = LogicalSetKey(
            routineSessionId = routineSessionId,
            routineExerciseId = exercise.id,
            setIndex = 0,
            setKind = SetType.STANDARD,
        )
        val document = timerDocument(
            profileId = profileId,
            routine = routine,
            sourceExercise = recordedExercise?.let { exercise.copy(exercise = it) } ?: exercise,
            sourceStableSessionId = sourceStableSessionId,
            logicalSetKey = logicalSetKey,
            restDeadlineEpochMs = restDeadlineEpochMs,
            pausedRestRemainingSeconds = pausedRestRemainingSeconds,
            isRestPaused = isRestPaused,
            planCase = planCase,
            loadOverlays = loadOverlays,
        ).copy(exerciseSubstitutions = exerciseSubstitutions, performedAlternates = performedAlternates)
        harness.fakeCompletedSetRepo.setSessionRoutine(sourceStableSessionId, routineSessionId)
        harness.fakeCompletedSetRepo.insertCompletedSet(
            CompletedSet(
                id = "durable-$routineSessionId",
                sessionId = sourceStableSessionId,
                plannedSetId = null,
                setNumber = 0,
                setType = SetType.STANDARD,
                actualReps = 6,
                actualWeightKg = 25f,
                loggedRpe = null,
                isPr = false,
                completedAt = 1L,
                setEndReason = SetEndReason.STALL_FAILURE,
                routineExerciseId = exercise.id,
                attemptNumber = 1,
            ),
        )
        harness.fakeActiveWorkoutRuntimeRepository.replace(profileId, routineSessionId, document)
        val handle = assertIs<RoutineResumeHandle.Persisted>(
            assertIs<RoutineResumeDiscovery.Candidate>(
                harness.dwsm.discoverRoutineResume(routine, RoutineLaunchOrigin.DAILY_ROUTINES),
            ).handle,
        )
        return InstalledTimerRuntime(document, handle, routine)
    }

    private suspend fun installExistingTimerRuntime(
        harness: DWSMTestHarness,
        routine: Routine,
        document: ActiveWorkoutRuntimeDocument,
    ) {
        harness.fakeBleRepo.simulateConnect("Vee_Test")
        harness.fakeCompletedSetRepo.setSessionRoutine(
            document.sourceStableSessionId,
            document.routineSessionId,
        )
        harness.fakeCompletedSetRepo.insertCompletedSet(
            CompletedSet(
                id = "durable-${document.routineSessionId}",
                sessionId = document.sourceStableSessionId,
                plannedSetId = document.plannedSetId,
                setNumber = document.sourceSetIndex,
                setType = document.logicalSetKey.setKind,
                actualReps = document.sourceAuthority.actualReps,
                actualWeightKg = 25f,
                loggedRpe = null,
                isPr = false,
                completedAt = 1L,
                setEndReason = SetEndReason.STALL_FAILURE,
                routineExerciseId = document.routineExerciseId,
                attemptNumber = document.sourceAttemptNumber,
            ),
        )
        harness.fakeActiveWorkoutRuntimeRepository.replace(
            document.profileId,
            document.routineSessionId,
            document,
        )
        check(routine.id == document.routineId)
    }

    private fun embeddedNormalPlan(plan: RestTransitionPlan?): RestTransitionPlan.NormalAdvance = when (plan) {
        is RestTransitionPlan.NormalAdvance -> plan
        is RestTransitionPlan.UnresolvedDropOffer -> plan.normalAdvance
        is RestTransitionPlan.Declined -> plan.normalAdvance
        is RestTransitionPlan.AcceptedRetry, null -> error("Plan has no embedded normal advance")
    }

    private fun timerDocument(
        profileId: String,
        routine: Routine,
        sourceExercise: RoutineExercise,
        sourceStableSessionId: String,
        logicalSetKey: LogicalSetKey,
        restDeadlineEpochMs: Long?,
        pausedRestRemainingSeconds: Int?,
        isRestPaused: Boolean,
        planCase: TimerPlanCase,
        loadOverlays: List<ExerciseLoadOverlay>,
    ): ActiveWorkoutRuntimeDocument {
        val sourceExecutionId = "42"
        val normalPlan = RestTransitionPlan.NormalAdvance(
            transitionId = "timer-transition-${logicalSetKey.routineSessionId}",
            sourceExecutionId = sourceExecutionId,
            logicalSetKey = logicalSetKey,
            sourceCoordinates = RestTransitionPlan.Coordinates(0, 0),
            plannedSetId = null,
            restDurationSeconds = 60,
        )
        val sourceAuthority = sourceAuthority(
            profileId = profileId,
            routine = routine,
            sourceExercise = sourceExercise,
            sourceStableSessionId = sourceStableSessionId,
            sourceExecutionId = sourceExecutionId,
            logicalSetKey = logicalSetKey,
        )
        val baseDocument = ActiveWorkoutRuntimeDocument(
            profileId = profileId,
            routineId = routine.id,
            routineSessionId = logicalSetKey.routineSessionId,
            routineExerciseId = sourceExercise.id,
            sourceExecutionId = sourceExecutionId,
            sourceStableSessionId = sourceStableSessionId,
            sourceAttemptNumber = 1,
            logicalSetKey = logicalSetKey,
            plannedSetId = null,
            sourceExerciseIndex = 0,
            sourceSetIndex = 0,
            sourceAuthority = sourceAuthority,
            exerciseLoadOverlays = loadOverlays,
            teardownSeed = RestoredTeardownSeedSnapshot(
                sourceExecutionId = sourceExecutionId.toLong(),
                sourceStableSessionId = sourceStableSessionId,
                profileId = profileId,
                requiresMachine = true,
            ),
            attemptStates = listOf(
                PlannedSetAttemptState(
                    logicalSetKey = logicalSetKey,
                    nextAttemptNumber = 2,
                    acceptedDropCount = 0,
                ),
            ),
            restTransitionPlan = normalPlan,
            restDeadlineEpochMs = restDeadlineEpochMs,
            pausedRestRemainingSeconds = pausedRestRemainingSeconds,
            isRestPaused = isRestPaused,
            originalRestDurationSeconds = 60,
        )
        return documentWithPlan(baseDocument, normalPlan, planCase)
    }

    private fun documentWithPlan(
        document: ActiveWorkoutRuntimeDocument,
        normal: RestTransitionPlan.NormalAdvance,
        planCase: TimerPlanCase,
    ): ActiveWorkoutRuntimeDocument {
        val unresolved = RestTransitionPlan.UnresolvedDropOffer(
            transitionId = normal.transitionId,
            sourceExecutionId = normal.sourceExecutionId,
            logicalSetKey = normal.logicalSetKey,
            offerId = "offer-${normal.logicalSetKey.routineSessionId}",
            plannedSetId = normal.plannedSetId,
            candidates = listOf(
                DropSetCandidate(DropPercentage.TEN, 22.5f, 0.9f),
                DropSetCandidate(DropPercentage.TWENTY, 20f, 0.8f),
                DropSetCandidate(DropPercentage.THIRTY, 17.5f, 0.7f),
            ),
            normalAdvance = normal,
        )
        return when (planCase) {
            TimerPlanCase.NORMAL -> document

            TimerPlanCase.DECLINED -> document.copy(
                restTransitionPlan = RestTransitionPlan.Declined(
                    transitionId = unresolved.transitionId,
                    sourceExecutionId = unresolved.sourceExecutionId,
                    logicalSetKey = unresolved.logicalSetKey,
                    offerId = unresolved.offerId,
                    normalAdvance = normal,
                ),
            )

            TimerPlanCase.UNRESOLVED -> document.copy(restTransitionPlan = unresolved)

            TimerPlanCase.ACCEPTED -> document.copy(
                restTransitionPlan = acceptedPlan(unresolved),
                attemptStates = listOf(
                    PlannedSetAttemptState(
                        logicalSetKey = document.logicalSetKey,
                        nextAttemptNumber = 3,
                        acceptedDropCount = 1,
                    ),
                ),
                exerciseLoadOverlays = listOf(
                    ExerciseLoadOverlay(
                        routineExerciseId = document.routineExerciseId,
                        multiplier = 0.8f,
                    ),
                ),
            )
        }
    }

    private fun acceptedPlan(unresolved: RestTransitionPlan.UnresolvedDropOffer) = RestTransitionPlan.AcceptedRetry(
        transitionId = unresolved.transitionId,
        sourceExecutionId = unresolved.sourceExecutionId,
        logicalSetKey = unresolved.logicalSetKey,
        offerId = unresolved.offerId,
        sourceCoordinates = unresolved.normalAdvance.sourceCoordinates,
        plannedSetId = unresolved.plannedSetId,
        percentage = DropPercentage.TWENTY,
        resolvedWeightPerCableKg = 20f,
        resultingExerciseMultiplier = 0.8f,
        nextAttemptNumber = 2,
    )

    private fun kotlinx.coroutines.test.TestScope.enabledTimerHarness() = DWSMTestHarness(
        testScope = this,
        dropSetEligibilityPolicy = DropSetEligibilityPolicy(
            DropSetFeatureGate { true },
            DropSetCandidateResolver(),
        ),
        dropSetConfigurationProvider = {
            DropSetConfiguration(enabled = true, minimumWeightPerCableKg = 5f)
        },
    )

    private fun sourceAuthority(
        profileId: String,
        routine: Routine,
        sourceExercise: RoutineExercise,
        sourceStableSessionId: String,
        sourceExecutionId: String,
        logicalSetKey: LogicalSetKey,
    ): RestoredRetrySourceAuthoritySnapshot {
        val targetReps = requireNotNull(sourceExercise.setReps.first())
        val command = WorkoutParameters(
            programMode = sourceExercise.programMode,
            reps = targetReps,
            weightPerCableKg = sourceExercise.weightPerCableKg,
            progressionRegressionKg = sourceExercise.progressionKg,
            stopAtTop = sourceExercise.stopAtTop,
            warmupReps = 3,
            selectedExerciseId = sourceExercise.exercise.id,
            isAMRAP = false,
            stallDetectionEnabled = sourceExercise.stallDetectionEnabled,
            repCountTiming = sourceExercise.repCountTiming,
            echoLevel = sourceExercise.getEchoLevelForSet(0),
            eccentricLoad = sourceExercise.eccentricLoad,
        )
        return RestoredRetrySourceAuthoritySnapshot(
            sourceStableSessionId = sourceStableSessionId,
            sourceExecutionId = sourceExecutionId,
            profileId = profileId,
            routineIdentity = RoutineExecutionIdentity(
                profileId = profileId,
                routineId = routine.id,
                routineSessionId = logicalSetKey.routineSessionId,
                routineExerciseId = sourceExercise.id,
                logicalSetKey = logicalSetKey,
                plannedSetId = null,
                exerciseIndex = 0,
                setIndex = 0,
            ),
            reasonName = SetEndReason.STALL_FAILURE.name,
            attemptNumber = 1,
            acceptedDropCount = 0,
            plannedSetTypeName = SetType.STANDARD.name,
            programModeName = "OLD_SCHOOL",
            programmedBaseWeightPerCableKg = sourceExercise.weightPerCableKg,
            configuredStartWeightPerCableKg = sourceExercise.weightPerCableKg,
            progressionKg = sourceExercise.progressionKg,
            actualReps = 6,
            targetReps = targetReps,
            isWarmup = false,
            isEcho = false,
            isJustLift = false,
            isBodyweight = false,
            isTimed = false,
            isAmrap = false,
            isCableExercise = true,
            physicalCableCount = sourceExercise.exercise.preferredCableCount,
            commandTemplate = RestoredWorkoutCommandTemplateSnapshot.from(command),
        )
    }
}
