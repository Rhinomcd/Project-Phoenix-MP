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
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.rules.ActivityScenarioRule
import com.devil.phoenixproject.domain.model.EchoLevel
import com.devil.phoenixproject.domain.model.ProgramMode
import com.devil.phoenixproject.domain.model.RoutineFlowState
import com.devil.phoenixproject.testutil.WorkoutStateFixtures
import com.devil.phoenixproject.ui.theme.PhoenixTheme
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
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

    private fun saveScreenshot(name: String) {
        val dir = File("build/reports/ux-fix").apply { mkdirs() }
        File(dir, name).outputStream().use {
            rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
