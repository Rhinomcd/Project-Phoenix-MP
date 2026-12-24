package com.devil.phoenixproject.presentation.screen

import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.rules.ActivityScenarioRule
import com.devil.phoenixproject.data.ble.HrmBleManager
import com.devil.phoenixproject.data.repository.GamificationRepository
import com.devil.phoenixproject.data.repository.MachineSafetyPhase
import com.devil.phoenixproject.data.repository.ReconnectionRequest
import com.devil.phoenixproject.data.repository.ScannedDevice
import com.devil.phoenixproject.data.repository.UserProfileRepository
import com.devil.phoenixproject.domain.model.BodyweightVariantOption
import com.devil.phoenixproject.domain.model.ConnectionState
import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.ProgramMode
import com.devil.phoenixproject.domain.model.RepCount
import com.devil.phoenixproject.domain.model.Routine
import com.devil.phoenixproject.domain.model.RoutineExercise
import com.devil.phoenixproject.domain.model.RoutineFlowState
import com.devil.phoenixproject.domain.model.SetEndReason
import com.devil.phoenixproject.domain.model.WeightUnit
import com.devil.phoenixproject.domain.model.WorkoutParameters
import com.devil.phoenixproject.domain.model.WorkoutSession
import com.devil.phoenixproject.domain.model.WorkoutState
import com.devil.phoenixproject.domain.usecase.BodyweightVolumeCalculator
import com.devil.phoenixproject.domain.usecase.ResolveCurrentOneRepMaxUseCase
import com.devil.phoenixproject.domain.usecase.RoutineTimeEstimator
import com.devil.phoenixproject.domain.voice.SafeWordDetectionManager
import com.devil.phoenixproject.presentation.components.ExerciseQuickHistoryCard
import com.devil.phoenixproject.presentation.manager.MachineSafetyUiState
import com.devil.phoenixproject.presentation.manager.MachineTeardownState
import com.devil.phoenixproject.presentation.navigation.NavigationRoutes
import com.devil.phoenixproject.presentation.util.LocalWindowSizeClass
import com.devil.phoenixproject.presentation.util.WeightDisplayFormatter
import com.devil.phoenixproject.presentation.util.calculateWindowSizeClass
import com.devil.phoenixproject.testutil.FakeAssessmentRepository
import com.devil.phoenixproject.testutil.FakeExerciseRepository
import com.devil.phoenixproject.testutil.FakeVelocityOneRepMaxRepository
import com.devil.phoenixproject.ui.theme.PhoenixTheme
import com.devil.phoenixproject.ui.theme.ThemeMode
import java.io.File
import kotlinx.coroutines.launch
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** UX-22: with the trainer off, a bodyweight set runs on the HUD; a set that needs the trainer still shows the paused card. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w402dp-h874dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UxBodyweightOfflineWorkoutTabTest {

    @get:Rule
    val rule: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity> =
        createAndroidComposeRule()

    private enum class Case(val expectsHud: Boolean, val expectsPausedCard: Boolean) {
        ACTIVE_BODYWEIGHT(expectsHud = true, expectsPausedCard = false),
        COUNTDOWN_BODYWEIGHT(expectsHud = false, expectsPausedCard = false),
        REST_BEFORE_BODYWEIGHT(expectsHud = false, expectsPausedCard = false),
        ACTIVE_CABLE(expectsHud = false, expectsPausedCard = true),
        COUNTDOWN_CABLE(expectsHud = false, expectsPausedCard = true),
        REST_BEFORE_CABLE(expectsHud = false, expectsPausedCard = true),
    }

    private val row = Exercise(name = "Seated Row", muscleGroup = "Back", isBodyweightOverride = false)
    private val pushUp = Exercise(name = "Push Up", muscleGroup = "Chest", isBodyweightOverride = true)
    private val squat = Exercise(name = "Squat", muscleGroup = "Legs", isBodyweightOverride = false)
    private val routine = Routine(
        id = "ux22",
        name = "Mixed",
        exercises = listOf(
            RoutineExercise(id = "re-row", exercise = row, orderIndex = 0, weightPerCableKg = 20f),
            RoutineExercise(id = "re-push-up", exercise = pushUp, orderIndex = 1, weightPerCableKg = 0f),
            RoutineExercise(id = "re-squat", exercise = squat, orderIndex = 2, weightPerCableKg = 30f),
        ),
    )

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
    fun stopSetBeforeTheHangMinimumLetsYouRestartOrSaveOneHold() {
        val fixture = RoutineCompleteRuntimeFixture()
        val vm = fixture.viewModel
        try {
            startWorkoutKoin(fixture)
            val hang = Exercise(id = "Dead_Hang", name = "Dead Hang", muscleGroup = "Forearms", isBodyweightOverride = true)
            val hold = RoutineExercise(
                id = "hold", exercise = hang, orderIndex = 0, setReps = listOf(1, 1), duration = 20, weightPerCableKg = 0f,
            )
            val plan = routine.copy(exercises = listOf(hold))
            fixture.fakeExerciseRepository.addExercise(hang)
            fixture.fakeWorkoutRepository.addRoutine(plan)
            vm.enterRoutineOverview(plan)
            rule.waitUntil(5_000) { vm.routineFlowState.value is RoutineFlowState.Overview }
            vm.confirmSessionBodyWeight(80f, saveToProfile = false)
            vm.enterSetReady(0, 0)
            vm.startWorkout(skipCountdown = true)
            rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Active }
            rule.setContent {
                PhoenixTheme(ThemeMode.LIGHT) {
                    val nav = rememberNavController()
                    NavHost(nav, startDestination = NavigationRoutes.ActiveWorkout.route) {
                        composable(NavigationRoutes.ActiveWorkout.route) {
                            ActiveWorkoutScreen(nav, vm, fixture.fakeExerciseRepository, it.id)
                        }
                        composable(NavigationRoutes.SetReady.route) {
                            SetReadyScreen(nav, vm, fixture.fakeExerciseRepository)
                        }
                    }
                }
            }
            rule.onNodeWithText("STOP").performClick()
            rule.onNodeWithText("Stop Set").performClick()
            rule.onNodeWithText("Save this hold?").assertExists()
            save("early-hang-stop", dialog = true)
            rule.onNodeWithText("Restart timer").performClick()
            rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Countdown }
            rule.runOnIdle { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5)) }
            rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Active }
            rule.onNodeWithText("STOP").performClick()
            rule.onNodeWithText("Stop Set").performClick()
            rule.onNodeWithText("Save this hold?").assertExists()
            assertTrue(fixture.fakeWorkoutRepository.allSessions().isEmpty())
            rule.onNodeWithText("Save Set").performClick()
            rule.waitUntil(5_000) { fixture.fakeWorkoutRepository.allSessions().isNotEmpty() }
            val saved = fixture.fakeWorkoutRepository.allSessions().single()
            assertTrue(saved.workingReps == 1 && saved.bodyweightAtStart == true)
            println("EVIDENCE|early-hang-stop|restarted after Stop Set, then confirmed one hold")
        } finally {
            fixture.close()
            stopKoin()
        }
    }

    @Test
    fun exerciseDetailsKeepAnUnweighedHoldOutOfLoadAndOneRepMax() {
        val fixture = RoutineCompleteRuntimeFixture()
        try {
            startKoin {
                modules(module {
                    single {
                        ResolveCurrentOneRepMaxUseCase(
                            FakeVelocityOneRepMaxRepository(), FakeAssessmentRepository(), fixture.fakeWorkoutRepository,
                        )
                    }
                })
            }
            val hang = Exercise(id = "Dead_Hang", name = "Dead Hang", muscleGroup = "Forearms", isBodyweightOverride = true)
            fixture.fakeExerciseRepository.addExercise(hang)
            fixture.fakeWorkoutRepository.addSession(
                WorkoutSession(
                    exerciseId = hang.id, workingReps = 1, totalReps = 1, duration = 5_000L,
                    weightPerCableKg = 50f, bodyweightAtStart = true, heaviestLiftKg = null,
                ),
            )
            rule.setContent {
                PhoenixTheme(ThemeMode.LIGHT) {
                    ExerciseDetailScreen("Dead_Hang", fixture.viewModel, "default") {}
                }
            }
            rule.onNodeWithText("Bodyweight · 0:05").assertExists()
            save("unweighed-hang")
            rule.onNodeWithText("No data").assertExists()
            rule.onNodeWithText("Table").performClick()
            rule.onNodeWithText("SESSION DATA").assertExists()
            rule.onAllNodesWithText("-").assertCountEquals(3)
            save("unweighed-hang-table")
        } finally {
            fixture.close()
            stopKoin()
        }
    }

    @Test
    fun mixedQuickHistoryLabelsTheLoadOnEachRow() {
        val hang = WorkoutSession(exerciseId = "Dead_Hang", heaviestLiftKg = 80f, workingReps = 1, bodyweightAtStart = true)
        val tagged = hang.copy(id = "tagged", isJustLift = true, bodyweightAtStart = null, weightPerCableKg = 12f)
        rule.setContent {
            PhoenixTheme(themeMode = ThemeMode.LIGHT) {
                ExerciseQuickHistoryCard(
                    sessions = listOf(hang, tagged),
                    bodyweightIds = setOf("Dead_Hang"),
                    weightUnit = WeightUnit.KG,
                    formatWeight = { kg, unit -> "${WeightDisplayFormatter.formatDisplayWeight(kg, unit)} kg" },
                )
            }
        }
        rule.onNodeWithText("Load").assertExists()
        rule.onNodeWithText("Est. 80 kg").assertExists()
        rule.onNodeWithText("12 kg/cable").assertExists()
        save("mixed-loads")
    }

    @Test
    fun restartMissedRopeIntervalAndSaveOneCompletedHold() {
        val variant = BodyweightVolumeCalculator.getDefaultVariantForExercise("Rope Jumping")
        var entry by mutableStateOf(WorkoutState.BodyweightRepEntry(
            exerciseKey = "Rope_Jumping", exerciseName = "Rope Jumping", plannedReps = 1,
            currentSet = 1, totalSets = 4, bodyWeightKg = 80f, variants = listOf(variant),
            selectedVariant = variant, routineEndReason = SetEndReason.TIMER_EXPIRED,
        ))
        var restarted = false
        var saved: Int? = null
        val handlers = object : WorkoutActions by actions {
            override fun onResetExerciseTimer() { restarted = true }
            override fun onConfirmBodyweightSetResult(reps: Int, variant: BodyweightVariantOption) {
                saved = reps
            }
        }
        rule.setContent {
            PhoenixTheme(themeMode = ThemeMode.LIGHT) {
                WorkoutTab(
                    state = uiState(Case.ACTIVE_BODYWEIGHT).copy(workoutState = entry),
                    actions = handlers,
                    exerciseRepository = FakeExerciseRepository(),
                )
            }
        }
        save("restart-timer", dialog = true)
        rule.onNodeWithText("64% of 80 kg bodyweight").assertExists()
        rule.onNodeWithText("Estimated load · 51.2 kg").assertExists()
        rule.onNodeWithText("Weight per cable").assertDoesNotExist()
        rule.onNodeWithText("Save Set").assertExists()
        rule.onNodeWithText("Restart timer").performClick()
        assertTrue(restarted && saved == null)

        val hang = BodyweightVolumeCalculator.getDefaultVariantForExercise("Dead Hang")
        rule.runOnIdle {
            entry = entry.copy(
                exerciseKey = "Dead_Hang", exerciseName = "Dead Hang", plannedReps = 0,
                totalSets = 2, variants = listOf(hang), selectedVariant = hang, isTimedHang = true,
            )
        }
        save("hang-minimum", dialog = true)
        rule.onNodeWithText("Minimum reached. Save when you let go.").assertExists()
        rule.onNodeWithText("Reps completed").assertDoesNotExist()
        rule.onNodeWithText("100% of 80 kg bodyweight").assertExists()
        rule.onNodeWithText("Save Set").performClick()
        assertTrue(saved == 1)

        rule.runOnIdle {
            saved = null
            entry = entry.copy(routineEndReason = SetEndReason.USER_STOPPED)
        }
        rule.onNodeWithText("Save this hold?").assertExists()
        rule.onNodeWithText("Minimum reached. Save when you let go.").assertDoesNotExist()
        rule.onNodeWithText("Reps completed").assertDoesNotExist()
        rule.onNodeWithText("Restart timer").assertExists()
        rule.onNodeWithText("Save Set").performClick()
        assertTrue(saved == 1)
    }

    private val trainer = ScannedDevice("Vee_Test", "AA:BB:CC:DD:EE:FF", -50)

    private fun withInterruptedSet(
        disconnectAtStart: Boolean = false,
        check: (RoutineCompleteRuntimeFixture) -> Unit,
    ) {
        val fixture = RoutineCompleteRuntimeFixture()
        val vm = fixture.viewModel
        val ble = fixture.fakeBleRepository
        try {
            startWorkoutKoin(fixture)
            routine.exercises.forEach { fixture.fakeExerciseRepository.addExercise(it.exercise) }
            fixture.fakeWorkoutRepository.addRoutine(routine)
            ble.simulateConnect(trainer.name, trainer.address)
            vm.enterRoutineOverview(routine)
            rule.waitUntil(5_000) { vm.routineFlowState.value is RoutineFlowState.Overview }
            vm.skipSessionBodyWeightPrompt()
            vm.enterSetReady(0, 0)
            if (disconnectAtStart) ble.afterWorkoutCommand = { ble.simulateDisconnect() }
            vm.startSetFromReady()
            rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Active }
            rule.setContent {
                PhoenixTheme(ThemeMode.LIGHT) {
                    val nav = rememberNavController()
                    NavHost(nav, startDestination = NavigationRoutes.ActiveWorkout.route) {
                        composable(NavigationRoutes.ActiveWorkout.route) {
                            ActiveWorkoutScreen(nav, vm, fixture.fakeExerciseRepository, it.id)
                        }
                        composable(NavigationRoutes.DailyRoutines.route) { Text("Routines list") }
                        composable(NavigationRoutes.SetReady.route) { Text("Ready again") }
                    }
                    WorkoutConnectionAlert(vm)
                }
            }
            val commands = ble.commandsReceived.size
            rule.runOnIdle {
                if (!disconnectAtStart) ble.simulateDisconnect()
                vm.viewModelScope.launch {
                    ble.emitReconnectionRequest(ReconnectionRequest(trainer.name, trainer.address, "restart", 1L))
                }
            }
            rule.waitUntil(5_000) { vm.machineSafetyUiState.value is MachineSafetyUiState.Visible }
            check(fixture)
            assertTrue(ble.reconnectCallCount == 0 && ble.commandsReceived.size == commands)
        } finally {
            fixture.close()
            stopKoin()
        }
    }

    @Test
    fun trainerRestartDuringCalibrationAllowsEndWorkoutOffline() = withInterruptedSet { fixture ->
        val vm = fixture.viewModel
        fixture.fakeBleRepository.scanResult = Result.failure(IllegalStateException("Bluetooth unavailable"))
        rule.onNodeWithText("Reconnect to request release").performClick()
        rule.waitUntil(5_000) {
            (vm.machineSafetyUiState.value as? MachineSafetyUiState.Visible)?.document?.phase ==
                MachineSafetyPhase.RELEASE_REQUEST_FAILED
        }
        rule.onNodeWithText("Remind me later").performClick()
        rule.onNodeWithText("Workout Paused").assertIsDisplayed()
        save("trainer-restart-after-tap")
        rule.onNodeWithText("STOP").performClick()
        rule.onNodeWithText("Stop Set").assertDoesNotExist()
        rule.onNodeWithText("Skip Exercise").assertDoesNotExist()
        rule.onNodeWithText("End Workout").performClick()
        rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Idle }
        rule.onNodeWithText("Routines list").assertIsDisplayed()
        assertTrue(vm.routineFlowState.value == RoutineFlowState.NotInRoutine)
        assertTrue(vm.deferredTrainerWarning.value != null)
    }

    @Test
    fun trainerRestartDismissalDuringScanStillReleasesAndReturnsToSetReady() = withInterruptedSet { fixture ->
        val vm = fixture.viewModel
        val ble = fixture.fakeBleRepository
        rule.onNodeWithText("Reconnect to request release").performClick()
        rule.waitUntil(5_000) { vm.connectionState.value is ConnectionState.Scanning }
        rule.onNodeWithText("Remind me later").performClick()
        rule.onNodeWithText("Connecting…").assertIsDisplayed()
        rule.onNodeWithText("STOP").performClick()
        rule.onNodeWithText("End Workout").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        ble.simulateScanResults(ScannedDevice("Other", "other", -10), trainer)
        rule.waitUntil(5_000) {
            vm.deferredTrainerWarning.value?.document?.phase == MachineSafetyPhase.RELEASE_REQUEST_SENT
        }
        assertTrue(ble.stopWorkoutCallCount == 1)
        assertTrue((vm.connectionState.value as ConnectionState.Connected).deviceAddress == trainer.address)
        rule.onNodeWithText("Workout Paused").assertIsDisplayed()
        rule.onNodeWithText("Review trainer warning").performClick()
        rule.onNodeWithText("I checked: handles at rest, clear warning").performClick()
        rule.waitUntil(5_000) { vm.machineSafetyUiState.value == MachineSafetyUiState.Hidden }
        rule.onNodeWithText("Workout Paused").assertIsDisplayed()
        rule.onNodeWithText("STOP").performClick()
        rule.onNodeWithText("Stop Set").performClick()
        rule.waitUntil(5_000) { vm.workoutState.value is WorkoutState.Idle }
        rule.onNodeWithText("Ready again").assertIsDisplayed()
    }

    @Test
    fun trainerRestartAtActivationReconnectsOriginalTrainerAfterAcknowledgement() = withInterruptedSet(disconnectAtStart = true) { fixture ->
        val vm = fixture.viewModel
        val ble = fixture.fakeBleRepository
        rule.onNodeWithText("I checked: handles at rest, clear warning").performClick()
        rule.waitUntil(5_000) { vm.machineSafetyUiState.value == MachineSafetyUiState.Hidden }
        rule.onNodeWithText("Reconnect to request release").assertDoesNotExist()
        rule.onNodeWithText("Reconnect").performClick()
        rule.waitUntil(5_000) { vm.connectionState.value is ConnectionState.Scanning }
        ble.simulateScanResults(ScannedDevice("Other", "other", -10), trainer)
        rule.waitUntil(5_000) { vm.connectionState.value is ConnectionState.Connected }
        assertTrue((vm.connectionState.value as ConnectionState.Connected).deviceAddress == trainer.address)
        assertTrue(ble.stopWorkoutCallCount == 0)
        rule.onNodeWithText("Workout Paused").assertIsDisplayed()
        rule.onNodeWithText("STOP").assertIsDisplayed()
    }

    @Test
    fun trainerRestartEndCancelsOrdinaryScanAndLimitsTeardownToOriginalTrainer() = withInterruptedSet { fixture ->
        val vm = fixture.viewModel
        val ble = fixture.fakeBleRepository
        rule.onNodeWithText("I checked: handles at rest, clear warning").performClick()
        rule.waitUntil(5_000) { vm.machineSafetyUiState.value == MachineSafetyUiState.Hidden }
        rule.onNodeWithText("Reconnect").performClick()
        rule.waitUntil(5_000) { vm.connectionState.value is ConnectionState.Scanning }
        rule.onNodeWithText("STOP").performClick()
        rule.onNodeWithText("End Workout").performClick()
        rule.waitUntil(5_000) {
            vm.connectionState.value is ConnectionState.Disconnected &&
                vm.machineTeardownState.value is MachineTeardownState.RecoveryRequired
        }
        val other = ScannedDevice("Other", "other", -10)
        ble.simulateConnect(other.name, other.address)
        rule.runOnIdle { vm.retryWorkoutTeardown() }
        rule.waitUntil(5_000) { vm.machineTeardownState.value is MachineTeardownState.RecoveryRequired }
        assertTrue(ble.stopWorkoutCallCount == 0)
        ble.simulateScanResults(other, trainer)
        rule.runOnIdle { vm.reconnectWorkoutTeardown() }
        rule.waitUntil(5_000) { vm.machineTeardownState.value is MachineTeardownState.Ready }
        assertTrue(ble.stopWorkoutCallCount == 1)
        assertTrue((vm.connectionState.value as ConnectionState.Connected).deviceAddress == trainer.address)
    }

    @Test
    fun trainerRestartDuringRestReconnectsWithoutStartingTheNextSet() {
        val fixture = RoutineCompleteRuntimeFixture()
        val vm = fixture.viewModel
        val ble = fixture.fakeBleRepository
        try {
            startWorkoutKoin(fixture)
            ble.simulateConnect(trainer.name, trainer.address)
            vm.workoutSessionManager.loadRoutine(routine)
            val rest = uiState(Case.REST_BEFORE_CABLE).workoutState
            vm.workoutSessionManager.coordinator._workoutState.value = rest
            rule.setContent {
                PhoenixTheme(ThemeMode.LIGHT) {
                    ActiveWorkoutScreen(rememberNavController(), vm, fixture.fakeExerciseRepository, "rest")
                    WorkoutConnectionAlert(vm)
                }
            }
            rule.runOnIdle { ble.simulateDisconnect() }
            rule.waitUntil(5_000) { vm.connectionLostDuringWorkout.value }
            rule.onNodeWithText("Reconnect to request release").assertDoesNotExist()
            rule.onNodeWithText("Reconnect").assertIsDisplayed().performClick()
            rule.waitUntil(5_000) { vm.connectionState.value is ConnectionState.Connected }
            rule.onNodeWithText("Workout Paused").assertDoesNotExist()
            rule.onNodeWithText("Skip Rest").assertIsDisplayed()
            rule.onNodeWithText("End Workout").assertIsDisplayed()
            assertTrue(vm.workoutState.value == rest)
            assertTrue(ble.reconnectCallCount == 1 && ble.commandsReceived.isEmpty())
        } finally {
            fixture.close()
            stopKoin()
        }
    }

    @Test
    fun trainerRestartKeepsAnExitWhileSearchingAndConnecting() {
        var connection by mutableStateOf<ConnectionState>(ConnectionState.Scanning)
        var stops = 0
        val handlers = object : WorkoutActions by actions {
            override fun onStopWorkout() { stops++ }
        }
        rule.setContent {
            PhoenixTheme(ThemeMode.LIGHT) {
                WorkoutTab(
                    state = uiState(Case.ACTIVE_CABLE).copy(connectionState = connection, interruptedTrainer = trainer.address),
                    actions = handlers,
                    exerciseRepository = FakeExerciseRepository(),
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        for (state in listOf(ConnectionState.Scanning, ConnectionState.Connecting)) {
            rule.runOnIdle { connection = state }
            save("trainer-restart-" + state.javaClass.simpleName)
            rule.onNodeWithText("Workout Paused").assertIsDisplayed()
            rule.onNodeWithText("Connecting…").assertIsDisplayed()
            rule.onNodeWithText("Reconnect", substring = true).assertDoesNotExist()
            rule.onNodeWithText("STOP").assertIsDisplayed().performClick()
        }
        assertTrue(stops == 2)
        rule.runOnIdle { connection = ConnectionState.Error("Timed out") }
        rule.onNodeWithText("Reconnect").assertIsDisplayed()
        rule.runOnIdle { connection = ConnectionState.Connected(trainer.name, trainer.address) }
        rule.onNodeWithText("Workout Paused").assertIsDisplayed()
        rule.onNode(hasTestTag(HUD_TOP_BAR_TAG)).assertDoesNotExist()
    }

    @Test
    fun bodyweightSetsRunOfflineWhileCableSetsStayPaused() {
        var case by mutableStateOf(Case.entries.first())
        rule.setContent {
            CompositionLocalProvider(LocalWindowSizeClass provides calculateWindowSizeClass(402.dp, 874.dp)) {
                PhoenixTheme(themeMode = ThemeMode.LIGHT) {
                    WorkoutTab(
                        state = uiState(case),
                        actions = actions,
                        exerciseRepository = FakeExerciseRepository(),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        val failures = mutableListOf<String>()
        for (c in Case.entries) {
            rule.runOnIdle { case = c }
            rule.waitForIdle()
            save("ux22-${c.name.lowercase().replace('_', '-')}")
            val hud = has(hasTestTag(HUD_TOP_BAR_TAG))
            val stop = has(hasText("STOP") and hasClickAction())
            val paused = has(hasText("Workout Paused"))
            if (hud != c.expectsHud) failures += "$c: HUD shown=$hud"
            if (c.expectsHud && !stop) failures += "$c: STOP is missing"
            if (paused != c.expectsPausedCard) failures += "$c: paused card shown=$paused"
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun has(matcher: SemanticsMatcher) =
        rule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() ||
            rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    private fun uiState(case: Case): WorkoutUiState {
        val bodyweightSet = case == Case.ACTIVE_BODYWEIGHT || case == Case.COUNTDOWN_BODYWEIGHT
        val workoutState = when (case) {
            Case.ACTIVE_BODYWEIGHT, Case.ACTIVE_CABLE -> WorkoutState.Active
            Case.COUNTDOWN_BODYWEIGHT, Case.COUNTDOWN_CABLE -> WorkoutState.Countdown(3)
            Case.REST_BEFORE_BODYWEIGHT, Case.REST_BEFORE_CABLE -> WorkoutState.Resting(
                restSecondsRemaining = 60,
                nextExerciseName = if (case == Case.REST_BEFORE_BODYWEIGHT) pushUp.displayName else squat.displayName,
                isLastExercise = false,
                currentSet = 1,
                totalSets = 3,
                nextExerciseIndex = if (case == Case.REST_BEFORE_BODYWEIGHT) 1 else 2,
            )
        }
        return WorkoutUiState(
            connectionState = ConnectionState.Disconnected,
            workoutState = workoutState,
            workoutParameters = WorkoutParameters(
                programMode = ProgramMode.OldSchool,
                reps = 10,
                weightPerCableKg = if (bodyweightSet) 0f else 20f,
                warmupReps = if (bodyweightSet) 0 else 3,
            ),
            repCount = RepCount(workingReps = 4, isWarmupComplete = true),
            weightUnit = WeightUnit.KG,
            enableVideoPlayback = false,
            loadedRoutine = routine,
            currentExerciseIndex = if (bodyweightSet) 1 else 0,
            currentSetIndex = 0,
            isCurrentExerciseBodyweight = bodyweightSet,
        )
    }

    private val actions = workoutActions(
        onReconnectTrainer = {},
        onStopWorkout = {},
        onSkipRest = {},
        onSkipCountdown = {},
        onProceedFromSummary = {},
        onRpeLogged = {},
        onResetForNewWorkout = {},
        onStartNextExercise = {},
        onJumpToExercise = {},
        onUpdateParameters = {},
        kgToDisplay = { kg, _ -> kg },
        displayToKg = { kg, _ -> kg },
        formatWeight = { kg, unit -> "${WeightDisplayFormatter.formatDisplayWeight(kg, unit)} ${WeightDisplayFormatter.unitLabel(unit)}" },
    )

    private fun save(name: String, dialog: Boolean = false) {
        val dir = File("build/reports/ux-fix").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use {
            val root = if (dialog) rule.onNode(isDialog()) else rule.onRoot()
            root.captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
