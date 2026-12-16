package com.devil.phoenixproject.presentation.screen

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.test.ext.junit.rules.ActivityScenarioRule
import com.devil.phoenixproject.data.repository.ActiveProfileContext
import com.devil.phoenixproject.data.repository.ExerciseRepository
import com.devil.phoenixproject.data.repository.PersonalRecordRepository
import com.devil.phoenixproject.data.repository.ProfileExerciseBaselineRepository
import com.devil.phoenixproject.data.repository.TrainingCycleRepository
import com.devil.phoenixproject.data.repository.UserProfileRepository
import com.devil.phoenixproject.data.repository.WorkoutRepository
import com.devil.phoenixproject.domain.model.RoutineFlowState
import com.devil.phoenixproject.domain.usecase.RoutineTimeEstimator
import com.devil.phoenixproject.domain.usecase.TemplateConverter
import com.devil.phoenixproject.presentation.navigation.NavGraph
import com.devil.phoenixproject.presentation.navigation.NavigationRoutes
import com.devil.phoenixproject.presentation.viewmodel.RoutineCsvViewModel
import com.devil.phoenixproject.testutil.WorkoutStateFixtures
import com.devil.phoenixproject.ui.theme.ThemeMode
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Back from Set Ready during a routine, sent the way the iOS edge swipe sends it: as a
 * completed back on the navigation-event dispatcher, which the production NavHost would
 * otherwise turn into a plain pop. The overview must come back with its content and the
 * routine's progress, and one more back must ask before leaving the routine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w402dp-h874dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutineSwipeBackNavigationTest {

    @get:Rule
    val rule: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity> =
        createAndroidComposeRule()

    private var fixture: RoutineCompleteRuntimeFixture? = null
    private var navController: NavHostController? = null
    private val swipe = DirectNavigationEventInput()

    @Before
    fun setUpKoin() {
        startKoin {
            modules(
                module {
                    single<UserProfileRepository> { fixture!!.fakeUserProfileRepository }
                    single<TrainingCycleRepository> { fixture!!.fakeTrainingCycleRepository }
                    single<WorkoutRepository> { fixture!!.fakeWorkoutRepository }
                    single<ExerciseRepository> { fixture!!.fakeExerciseRepository }
                    single<PersonalRecordRepository> { fixture!!.fakePersonalRecordRepository }
                    single<ProfileExerciseBaselineRepository> { fixture!!.fakeBaselineRepository }
                    single { com.devil.phoenixproject.data.sync.PortalTokenStorage(com.russhwolf.settings.MapSettings()) }
                    single { RoutineTimeEstimator(get()) }
                    single { com.devil.phoenixproject.data.integration.routinefeed.RoutineFeedSync(null, com.devil.phoenixproject.data.integration.routinefeed.RoutineFeedClient(), get(), get(), get(), com.russhwolf.settings.MapSettings()) }
                    single { TemplateConverter(get(), get()) }
                    viewModel { RoutineCsvViewModel(get(), get(), get()) }
                },
            )
        }
    }

    @After
    fun tearDown() {
        fixture?.close()
        fixture = null
        stopKoin()
    }

    @Test
    fun swipeBackFromSetReadyShowsTheOverviewWithProgressAndOneMoreBackAsksToExit() = verifySwipeBack(autoStart = false)

    @Test
    fun swipeBackFromAutoStartedSetReadyStaysOnTheOverview() = verifySwipeBack(autoStart = true)

    private fun verifySwipeBack(autoStart: Boolean) {
        val fx = RoutineCompleteRuntimeFixture().also { fixture = it }
        val routine = WorkoutStateFixtures.createTestRoutine(exerciseCount = 3, setsPerExercise = 2)
            .copy(name = "Pull and Rope (Dec 1)")
        routine.exercises.forEach { fx.fakeExerciseRepository.addExercise(it.exercise) }
        fx.fakeWorkoutRepository.addRoutine(routine)
        fx.fakeBleRepository.simulateConnect("Vee_Test")
        if (autoStart) {
            val profiles = fx.fakeUserProfileRepository
            val ready = profiles.activeProfileContext.value as ActiveProfileContext.Ready
            runBlocking {
                profiles.updateWorkout(ready.profile.id, ready.preferences.workout.value.copy(autoStartRoutine = true))
            }
        }
        fx.viewModel.enterRoutineOverview(routine)
        rule.waitUntil(5_000) { fx.viewModel.routineFlowState.value is RoutineFlowState.Overview }
        val coordinator = fx.viewModel.workoutSessionManager.coordinator
        val completed = if (autoStart) emptySet() else setOf(0)
        coordinator._completedExercises.value = completed
        val prefix = if (autoStart) "swipe-back-auto" else "swipe-back"

        rule.setContent {
            Box(Modifier.fillMaxSize()) {
                val nav = rememberNavController().also { navController = it }
                LocalNavigationEventDispatcherOwner.current!!.navigationEventDispatcher.addInput(swipe)
                NavGraph(
                    navController = nav,
                    viewModel = fx.viewModel,
                    exerciseRepository = fx.fakeExerciseRepository,
                    themeMode = ThemeMode.SYSTEM,
                    onThemeModeChange = {},
                    dynamicColorAvailable = false,
                    dynamicColorEnabled = false,
                    onDynamicColorEnabledChange = {},
                    onOpenProfileSwitcher = {},
                    onProfileRecoveryRequired = {},
                )
                LaunchedEffect(Unit) {
                    nav.navigate(NavigationRoutes.DailyRoutines.route)
                    nav.navigate(NavigationRoutes.RoutineOverview.route)
                }
            }
        }
        rule.waitForIdle()
        val firstExercise = routine.exercises[0].exercise.displayName
        if (autoStart) {
            rule.waitUntil(5_000) { currentRoute() == NavigationRoutes.SetReady.route }
        } else {
            rule.onNodeWithText(firstExercise).assertIsDisplayed()
            rule.onNodeWithText("START EXERCISE").performClick()
        }
        rule.waitForIdle()
        assertEquals(NavigationRoutes.SetReady.route, currentRoute())
        save("$prefix-1-set-ready")

        rule.runOnIdle { swipe.backCompleted() }
        rule.waitForIdle()

        assertEquals(NavigationRoutes.RoutineOverview.route, currentRoute())
        assertTrue(
            "flow state must match the overview route, was ${fx.viewModel.routineFlowState.value}",
            fx.viewModel.routineFlowState.value is RoutineFlowState.Overview,
        )
        rule.onNodeWithText(firstExercise).assertIsDisplayed()
        rule.onNodeWithText("START EXERCISE").assertIsDisplayed()
        assertEquals("progress kept", completed, fx.viewModel.completedExercises.value)
        assertEquals(routine.id, fx.viewModel.loadedRoutine.value?.id)
        save("$prefix-2-overview")

        rule.runOnIdle { swipe.backCompleted() }
        rule.waitForIdle()

        assertEquals("back on the overview asks first", NavigationRoutes.RoutineOverview.route, currentRoute())
        rule.onNodeWithText("Exit Routine?").assertIsDisplayed()
        assertEquals(routine.id, fx.viewModel.loadedRoutine.value?.id)
        save("$prefix-3-exit-dialog")
        println("EVIDENCE|swipe-back|backStack=${backStack()} flow=${fx.viewModel.routineFlowState.value::class.simpleName}")
    }

    private fun currentRoute(): String = navController!!.currentBackStackEntry?.destination?.route ?: "<null>"

    private fun backStack(): String =
        navController!!.currentBackStack.value.joinToString(" -> ") { it.destination.route ?: "<null>" }

    private fun save(name: String) {
        val dir = File("build/reports/ux-fix").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use {
            rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
