package com.devil.phoenixproject.presentation.screen

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.rules.ActivityScenarioRule
import com.devil.phoenixproject.data.ble.HrmBleManager
import com.devil.phoenixproject.data.repository.GamificationRepository
import com.devil.phoenixproject.data.repository.UserProfileRepository
import com.devil.phoenixproject.domain.model.EchoLevel
import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.ProgramMode
import com.devil.phoenixproject.domain.model.RepCount
import com.devil.phoenixproject.domain.model.RoutineFlowState
import com.devil.phoenixproject.domain.model.SetEndReason
import com.devil.phoenixproject.domain.model.WorkoutState
import com.devil.phoenixproject.domain.usecase.RoutineTimeEstimator
import com.devil.phoenixproject.domain.voice.SafeWordDetectionManager
import com.devil.phoenixproject.presentation.manager.completionFixture
import com.devil.phoenixproject.presentation.navigation.NavigationRoutes
import com.devil.phoenixproject.testutil.WorkoutStateFixtures
import com.devil.phoenixproject.ui.theme.PhoenixTheme
import com.devil.phoenixproject.ui.theme.ThemeMode
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UxSetReadySetPickerTest {

    @get:Rule
    val rule: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity> =
        createAndroidComposeRule()

    @Test
    fun setPickerIsAGloveSizedButtonThatPicksASet() {
        var picked: Int? = null
        rule.setContent {
            MaterialTheme { SetPicker(setIndex = 1, setCount = 4, onPickSet = { picked = it }) }
        }
        val picker = rule.onNodeWithText("Set 2 of 4")
        val bounds = picker.getUnclippedBoundsInRoot()
        saveScreenshot("set-ready-set-picker.png")

        assertTrue("picker is ${bounds.bottom - bounds.top} tall", bounds.bottom - bounds.top >= 48.dp)
        assertTrue("picker is ${bounds.right - bounds.left} wide", bounds.right - bounds.left >= 48.dp)
        picker.assertContentDescriptionEquals("Set selector, currently set 2 of 4")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.DropdownList))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Tap to choose a different set"))
        picker.assertHasClickAction().performClick()
        rule.onNodeWithText("Set 1").performClick()

        assertEquals(0, picked)
    }

    @Test
    fun addSetQueuesAnotherPressWithoutSkippingTheFirstOrChangingTheSavedRoutine() {
        val fixture = RoutineCompleteRuntimeFixture()
        try {
            val vm = fixture.viewModel
            val plan = WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 1, repsPerSet = 8)
            val first = plan.exercises.first()
            val press = first.copy(
                exercise = first.exercise.copy(name = "Standing Military Press"),
                programMode = ProgramMode.Echo,
                echoLevel = EchoLevel.HARD,
                setRestSeconds = listOf(90),
            )
            val routine = plan.copy(exercises = listOf(press, plan.exercises.last()))
            routine.exercises.forEach { fixture.fakeExerciseRepository.addExercise(it.exercise) }
            fixture.fakeWorkoutRepository.addRoutine(routine)
            fixture.fakeBleRepository.simulateConnect("Vee_Test")
            vm.enterRoutineOverview(routine)
            rule.waitUntil(5_000) { vm.routineFlowState.value is RoutineFlowState.Overview }
            vm.skipSessionBodyWeightPrompt()
            vm.enterSetReady(0, 0)
            rule.setContent {
                PhoenixTheme { SetReadyScreen(rememberNavController(), vm, fixture.fakeExerciseRepository) }
            }

            rule.onNodeWithText("Set 1 of 1").assertIsDisplayed()
            saveScreenshot("add-set-before.png")
            rule.onNodeWithText("Harder").performClick()
            val ready = vm.routineFlowState.value
            rule.onNodeWithText("Add set").assertIsDisplayed().performClick()
            rule.onNodeWithText("Set 1 of 2").assertIsDisplayed()
            assertEquals(ready, vm.routineFlowState.value)
            saveScreenshot("add-set-after.png")

            rule.onNodeWithContentDescription("Next").performClick()
            rule.onNodeWithText("Set 2 of 2").assertIsDisplayed()
            val extra = vm.routineFlowState.value as RoutineFlowState.SetReady
            assertEquals(0, extra.exerciseIndex)
            assertEquals(8, extra.adjustedReps)
            assertEquals(EchoLevel.HARDER, extra.echoLevel)
            assertEquals(90, vm.loadedRoutine.value!!.exercises.first().getRestForSet(1))
            rule.onNodeWithContentDescription("Next").performClick()
            rule.onNodeWithText(routine.exercises.last().exercise.name).assertIsDisplayed()

            rule.runOnIdle {
                val state = vm.workoutSessionManager.coordinator
                state._completedExercises.value = setOf(0)
                state._completedRoutineSetKeys.value = setOf(0 to 0, 0 to 1)
            }
            rule.onNodeWithContentDescription("Previous").performClick()
            rule.onNodeWithText("Set 2 of 2").assertIsDisplayed()
            rule.onNodeWithText("Add set").assertIsDisplayed().performClick()
            rule.onNodeWithText("Set 3 of 3").assertIsDisplayed()
            saveScreenshot("add-set-finished.png")
            assertEquals(routine, runBlocking { fixture.fakeWorkoutRepository.getRoutineById(routine.id) })
        } finally {
            fixture.close()
        }
    }

    @Test
    @Config(qualifiers = "w402dp-h874dp-xxhdpi")
    fun addSetDuringCalibrationKeepsTheCurrentSetRunning() {
        val fixture = RoutineCompleteRuntimeFixture()
        val vm = fixture.viewModel
        try {
            startWorkoutKoin(fixture)
            val base = WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 1)
            val first = base.exercises.first()
            val curls = first.copy(
                exercise = first.exercise.copy(name = "Cable Hammer Curls - Rope Attachment"),
                programMode = ProgramMode.Echo,
                echoLevel = EchoLevel.HARD,
                setRestSeconds = listOf(90),
            )
            val routine = base.copy(exercises = listOf(curls, base.exercises.last()))
            routine.exercises.forEach { fixture.fakeExerciseRepository.addExercise(it.exercise) }
            fixture.fakeWorkoutRepository.addRoutine(routine)
            fixture.fakeBleRepository.simulateConnect("Vee_Test")
            vm.enterRoutineOverview(routine)
            rule.waitUntil(5_000) { vm.routineFlowState.value is RoutineFlowState.Overview }
            vm.skipSessionBodyWeightPrompt()
            vm.enterSetReady(0, 0)
            vm.startSetFromReady()
            rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Active }
            rule.setContent {
                PhoenixTheme(ThemeMode.DARK) {
                    ActiveWorkoutScreen(rememberNavController(), vm, fixture.fakeExerciseRepository, "live-curls")
                }
            }
            rule.onNodeWithText("Set 1 / 1").assertIsDisplayed()
            rule.onNodeWithText("2 sets left", substring = true).assertIsDisplayed()
            rule.onNodeWithText("Then 10 working reps").assertIsDisplayed()
            saveScreenshot("live-set-before.png")
            val sent = fixture.fakeBleRepository.commandsReceived.size
            val reps = vm.repCount.value
            rule.onNodeWithText("Add set").assertIsDisplayed().performClick()
            rule.onNodeWithText("Set 1 / 2").assertIsDisplayed()
            rule.onNodeWithText("3 sets left", substring = true).assertIsDisplayed()
            rule.onNodeWithText("Then 10 working reps").assertIsDisplayed()
            saveScreenshot("live-set-after.png")
            assertEquals(WorkoutState.Active, vm.workoutState.value)
            assertEquals(sent, fixture.fakeBleRepository.commandsReceived.size)
            assertEquals(reps, vm.repCount.value)
            val extended = requireNotNull(vm.loadedRoutine.value).exercises.first()
            assertEquals(listOf(10, 10), extended.setReps)
            assertEquals(90, extended.getRestForSet(1))
            assertEquals(EchoLevel.HARD, extended.getEchoLevelForSet(1))

            val engine = vm.workoutSessionManager.activeSessionEngine
            val lease = engine.currentExecutionLeaseForTest()
            val completion = completionFixture(lease, SetEndReason.TARGET_REPS_REACHED)
            assertTrue(engine.executionGuard.tryClaimCompletion(completion))
            rule.onNodeWithText("Add set").assertIsNotEnabled()
            engine.executionGuard.releaseCompletionClaim(lease)
            rule.onNodeWithText("Add set").assertIsEnabled()
            assertEquals(routine, runBlocking { fixture.fakeWorkoutRepository.getRoutineById(routine.id) })
        } finally {
            fixture.close()
            stopKoin()
        }
    }

    private fun startWorkoutKoin(fixture: RoutineCompleteRuntimeFixture) {
        startKoin {
            modules(module {
                single<UserProfileRepository> { fixture.fakeUserProfileRepository }
                single<GamificationRepository> { fixture.fakeGamificationRepository }
                single { RoutineTimeEstimator(fixture.fakeWorkoutRepository) }
                single { HrmBleManager() }
                single { SafeWordDetectionManager(get(), UnavailableSafeWordListenerFactory) }
            })
        }
    }

    @Test
    @Config(qualifiers = "w402dp-h874dp-xxhdpi")
    fun repeatLastSetDuringRestQueuesSquatBeforeBench() {
        val fixture = RoutineCompleteRuntimeFixture()
        val vm = fixture.viewModel
        try {
            startWorkoutKoin(fixture)
            val base = WorkoutStateFixtures.createTestRoutine(exerciseCount = 2, setsPerExercise = 2, repsPerSet = 8)
            val squat = base.exercises.first().copy(
                exercise = Exercise("Barbell Squat", "Legs", equipment = "BAR", id = "Barbell_Squat"),
                programMode = ProgramMode.Echo,
                echoLevel = EchoLevel.HARD,
                setReps = listOf(6, 6),
                setRestSeconds = listOf(120, 120),
            )
            val bench = base.exercises.last().copy(
                exercise = Exercise("Barbell Bench Press - Medium Grip", "Chest", equipment = "BAR", id = "Barbell_Bench_Press_-_Medium_Grip"),
                programMode = ProgramMode.Echo,
            )
            val routine = base.copy(exercises = listOf(squat, bench))
            routine.exercises.forEach { fixture.fakeExerciseRepository.addExercise(it.exercise) }
            fixture.fakeWorkoutRepository.addRoutine(routine)
            fixture.fakeBleRepository.simulateConnect("Vee_Test")
            vm.enterRoutineOverview(routine)
            rule.waitUntil(5_000) { vm.routineFlowState.value is RoutineFlowState.Overview }
            vm.skipSessionBodyWeightPrompt()
            vm.enterSetReady(0, 1)
            vm.startSetFromReady()
            rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Active }
            val manager = vm.workoutSessionManager
            val engine = manager.activeSessionEngine
            rule.runOnIdle {
                manager.coordinator._repCount.value = RepCount(workingReps = 6, isWarmupComplete = true)
                engine.handleSetCompletion(engine.currentExecutionLeaseForTest(), SetEndReason.TARGET_REPS_REACHED)
            }
            rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.SetSummary }
            rule.runOnIdle { vm.proceedFromSummary() }
            rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Resting }
            rule.setContent {
                PhoenixTheme(ThemeMode.DARK) {
                    val nav = rememberNavController()
                    NavHost(nav, startDestination = NavigationRoutes.ActiveWorkout.route) {
                        composable(NavigationRoutes.ActiveWorkout.route) {
                            ActiveWorkoutScreen(nav, vm, fixture.fakeExerciseRepository, "repeat-last")
                        }
                        composable(NavigationRoutes.SetReady.route) {
                            SetReadyScreen(nav, vm, fixture.fakeExerciseRepository)
                        }
                    }
                }
            }

            saveScreenshot("rest-repeat-before.png")
            assertEquals(bench.exercise.name, (vm.workoutState.value as WorkoutState.Resting).nextExerciseName)
            rule.onAllNodesWithText(bench.exercise.name).onFirst().assertIsDisplayed()
            rule.onNodeWithText("Next: 8 × 2").assertIsDisplayed()
            val commands = fixture.fakeBleRepository.commandsReceived.size
            rule.onNodeWithText("Repeat last set").assertIsDisplayed().performClick()
            rule.waitUntil(5_000) { (vm.workoutState.value as? WorkoutState.Resting)?.repeatQueued == true }
            assertEquals(squat.exercise.name, (vm.workoutState.value as WorkoutState.Resting).nextExerciseName)
            rule.onAllNodesWithText(squat.exercise.name).onFirst().assertIsDisplayed()
            rule.onNodeWithText("Repeat queued", substring = true).assertIsDisplayed()
            rule.onNodeWithText("Next: 6 × 1").assertIsDisplayed()
            saveScreenshot("rest-repeat-queued.png")
            rule.onNodeWithText("Skip Rest").performClick()
            rule.waitUntil(5_000) { vm.workoutState.value == WorkoutState.Idle }
            rule.onNodeWithText("Set 3 of 3").assertIsDisplayed()
            rule.onNodeWithText("Repeat of set 2").assertIsDisplayed()
            rule.onNodeWithText("Barbell Squat").assertIsDisplayed()
            saveScreenshot("rest-repeat-ready.png")
            assertEquals(commands, fixture.fakeBleRepository.commandsReceived.size)
            assertEquals(routine, runBlocking { fixture.fakeWorkoutRepository.getRoutineById(routine.id) })
        } finally {
            fixture.close()
            stopKoin()
        }
    }

    private fun saveScreenshot(name: String) {
        val dir = File("build/reports/ux-fix").apply { mkdirs() }
        File(dir, name).outputStream().use {
            rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
