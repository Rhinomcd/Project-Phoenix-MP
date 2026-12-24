package com.devil.phoenixproject.presentation.screen

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.rules.ActivityScenarioRule
import com.devil.phoenixproject.data.ble.HrmBleManager
import com.devil.phoenixproject.data.repository.GamificationRepository
import com.devil.phoenixproject.data.repository.UserProfileRepository
import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.ProgramMode
import com.devil.phoenixproject.domain.model.RepCount
import com.devil.phoenixproject.domain.model.RoutineFlowState
import com.devil.phoenixproject.domain.model.SetEndReason
import com.devil.phoenixproject.domain.model.WorkoutState
import com.devil.phoenixproject.domain.usecase.RoutineTimeEstimator
import com.devil.phoenixproject.domain.voice.SafeWordDetectionManager
import com.devil.phoenixproject.presentation.navigation.NavigationRoutes
import com.devil.phoenixproject.testutil.WorkoutStateFixtures
import com.devil.phoenixproject.ui.theme.PhoenixTheme
import com.devil.phoenixproject.ui.theme.ThemeMode
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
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
@Config(sdk = [34], qualifiers = "w402dp-h874dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UxWorkoutNavigationTest {

    @get:Rule
    val rule: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity> =
        createAndroidComposeRule()

    private lateinit var fixture: RoutineCompleteRuntimeFixture
    private lateinit var nav: NavHostController
    private val vm get() = fixture.viewModel

    @Before
    fun setUp() {
        fixture = RoutineCompleteRuntimeFixture()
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

    @After
    fun tearDown() {
        fixture.close()
        stopKoin()
    }

    @Test
    fun backFromRestListsTheWorkoutAndChoosingKeepsTheClockAndMarks() {
        restAfter(exercise = 1, set = 0)
        shot("nav-rest")
        val sent = fixture.fakeBleRepository.commandsReceived.size

        back()
        rule.onNodeWithText("Stop Current Set?").assertDoesNotExist()
        rule.onNodeWithText("Tap a set to do it next. The rest clock keeps running.").assertIsDisplayed()
        rule.onNodeWithText("Barbell Squat").assertIsDisplayed()
        shot("nav-list")

        rule.onNodeWithText("Romanian Deadlift").performClick()
        rule.waitUntil(5_000) { resting()?.nextExerciseIndex == 2 }
        rule.onNodeWithText("Tap a set", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Your pick. It opens on Set Ready when rest ends.").assertIsDisplayed()
        shot("nav-chosen")
        val state = vm.workoutSessionManager.coordinator
        assertEquals(setOf(0), state._completedExercises.value)
        assertEquals(emptySet<Int>(), state._skippedExercises.value)

        rule.onNodeWithText("Skip Rest").performClick()
        rule.waitUntil(5_000) { route() == NavigationRoutes.SetReady.route }
        rule.onNodeWithText("Romanian Deadlift").assertIsDisplayed()
        rule.onNodeWithText("Set 1 of 3").assertIsDisplayed()
        shot("nav-chosen-ready")
        assertEquals("no trainer command", sent, fixture.fakeBleRepository.commandsReceived.size)
    }

    @Test
    fun arrowsStepThroughSetsDuringRestAndBackToPlanUndoesThem() {
        restAfter(exercise = 1, set = 0)
        rule.onNodeWithText("Set 2 of 3").assertIsDisplayed()
        rule.onNodeWithContentDescription("Next set").assertIsDisplayed().performClick()
        rule.waitUntil(5_000) { resting()?.currentSet == 2 }
        rule.onNodeWithText("Back to plan").performClick()
        rule.waitUntil(5_000) { resting()?.nextSetChosen == false }
        assertEquals(1, resting()?.currentSet)

        // The set before the next one is the one just finished.
        rule.onNodeWithContentDescription("Previous set").performClick()
        rule.waitUntil(5_000) { resting()?.repeatQueued == true }
        rule.onNodeWithText("Undo repeat").assertIsDisplayed()
        shot("nav-previous")
        rule.onNodeWithContentDescription("Previous set").performClick()
        rule.waitUntil(5_000) { resting()?.nextExerciseIndex == 0 }
        assertEquals(2, resting()?.currentSet)
    }

    @Test
    fun endWorkoutFromTheListAsksOnce() {
        restAfter(exercise = 1, set = 0)
        back()
        rule.onNodeWithText("End Workout").performClick()
        rule.onNodeWithText("End workout?").assertIsDisplayed()
        shot("nav-end")
        rule.onNodeWithText("Cancel").performClick()
        assertNotNull(resting())
    }

    @Test
    fun backFromAResumedSetReadyStaysInTheWorkout() {
        restAfter(exercise = 1, set = 0, start = NavigationRoutes.DailyRoutines.route)
        rule.runOnIdle { vm.chooseNextSet(2, 0) }
        rule.waitUntil(5_000) { resting()?.nextSetChosen == true }
        rule.onNodeWithText("Skip Rest").performClick()
        rule.waitUntil(5_000) { route() == NavigationRoutes.SetReady.route }

        back()
        assertEquals(NavigationRoutes.SetReady.route, route())
        rule.onNodeWithText("Tap a set to go to it.").assertIsDisplayed()
        shot("nav-ready-list")
        rule.onNodeWithText("Standing Military Press").performClick()
        rule.onNodeWithText("Set 1 of 3").assertIsDisplayed()
        assertEquals(3, (vm.routineFlowState.value as RoutineFlowState.SetReady).exerciseIndex)
    }

    @Test
    fun startingFromTheOverviewReturnsToTheSetInProgress() {
        restAfter(exercise = 1, set = 0)
        rule.onNodeWithText("Skip Rest").assertIsDisplayed()
        rule.runOnIdle { vm.chooseNextSet(1, 2) }
        rule.waitUntil(5_000) { resting()?.nextSetChosen == true }
        rule.onNodeWithText("Skip Rest").performClick()
        rule.waitUntil(5_000) { route() == NavigationRoutes.SetReady.route }
        rule.onNodeWithText("Set 3 of 3").assertIsDisplayed()

        back()
        rule.waitUntil(5_000) { route() == NavigationRoutes.RoutineOverview.route }
        rule.onNodeWithText("Barbell Bench Press - Medium Grip").assertIsDisplayed()
        rule.onNodeWithText("START EXERCISE").performClick()
        rule.waitUntil(5_000) { route() == NavigationRoutes.SetReady.route }
        rule.onNodeWithText("Set 3 of 3").assertIsDisplayed()
    }

    private fun resting() = vm.workoutState.value as? WorkoutState.Resting

    private fun route() = nav.currentBackStackEntry?.destination?.route

    private fun back() {
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun restAfter(exercise: Int, set: Int, start: String = NavigationRoutes.RoutineOverview.route) {
        val base = WorkoutStateFixtures.createTestRoutine(exerciseCount = 4, setsPerExercise = 3, repsPerSet = 8)
        val names = listOf("Barbell Squat", "Barbell Bench Press - Medium Grip", "Romanian Deadlift", "Standing Military Press")
        val routine = base.copy(
            name = "Full Body",
            exercises = base.exercises.mapIndexed { i, e ->
                e.copy(
                    exercise = Exercise(names[i], "Full Body", equipment = "BAR", id = names[i].replace(' ', '_')),
                    programMode = ProgramMode.Echo,
                    setRestSeconds = listOf(120, 120, 120),
                )
            },
        )
        routine.exercises.forEach { fixture.fakeExerciseRepository.addExercise(it.exercise) }
        fixture.fakeWorkoutRepository.addRoutine(routine)
        fixture.fakeBleRepository.simulateConnect("Vee_Test")
        vm.enterRoutineOverview(routine)
        rule.waitUntil(5_000) { vm.routineFlowState.value is RoutineFlowState.Overview }
        vm.skipSessionBodyWeightPrompt()
        val c = vm.workoutSessionManager.coordinator
        c._completedExercises.value = (0 until exercise).toSet()
        c._completedRoutineSetKeys.value = (0 until exercise).flatMap { e -> (0..2).map { e to it } }.toSet()
        vm.enterSetReady(exercise, set)
        vm.startSetFromReady()
        rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Active }
        val engine = vm.workoutSessionManager.activeSessionEngine
        rule.runOnIdle {
            c._repCount.value = RepCount(workingReps = 8, isWarmupComplete = true)
            engine.handleSetCompletion(engine.currentExecutionLeaseForTest(), SetEndReason.TARGET_REPS_REACHED)
        }
        rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.SetSummary }
        rule.runOnIdle { vm.proceedFromSummary() }
        rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Resting }
        rule.setContent {
            PhoenixTheme(ThemeMode.DARK) {
                nav = rememberNavController()
                NavHost(nav, startDestination = start) {
                    composable(NavigationRoutes.DailyRoutines.route) {}
                    composable(NavigationRoutes.RoutineOverview.route) {
                        RoutineOverviewScreen(nav, vm, fixture.fakeExerciseRepository)
                    }
                    composable(NavigationRoutes.ActiveWorkout.route) {
                        ActiveWorkoutScreen(nav, vm, fixture.fakeExerciseRepository, "nav")
                    }
                    composable(NavigationRoutes.SetReady.route) {
                        SetReadyScreen(nav, vm, fixture.fakeExerciseRepository)
                    }
                }
                LaunchedEffect(Unit) { nav.navigate(NavigationRoutes.ActiveWorkout.route) }
            }
        }
        rule.waitForIdle()
    }

    /** The newest window is the one on top: a sheet or dialog when one is open. */
    private fun shot(name: String) {
        val dir = File("build/reports/ux-fix").apply { mkdirs() }
        val roots = rule.onAllNodes(isRoot())
        repeat(roots.fetchSemanticsNodes().size) { index ->
            File(dir, if (index == 0) "$name.png" else "$name-over$index.png").outputStream().use {
                roots[index].captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }
}
