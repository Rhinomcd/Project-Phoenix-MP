package com.devil.phoenixproject.presentation.screen

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.devil.phoenixproject.ui.theme.PhoenixTheme
import com.devil.phoenixproject.ui.theme.ThemeMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UxStopSetDialogTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    @Config(qualifiers = "w852dp-h393dp-land")
    fun landscapeStopSetIsTheLargePrimaryAction() = checkDialog(852, 393, 1f)

    @Test
    @Config(qualifiers = "w375dp-h667dp-port")
    fun smallPortraitLargeTextStopSetIsTheLargePrimaryAction() = checkDialog(375, 667, 1.5f)

    private fun checkDialog(width: Int, height: Int, fontScale: Float) {
        var stopped = 0
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                PhoenixTheme(themeMode = ThemeMode.LIGHT) {
                    RoutineStopSetDialog(
                        onStopSet = { stopped++ },
                        onSkipExercise = {},
                        onEndWorkout = {},
                        onContinueSet = {},
                    )
                }
            }
        }
        rule.waitForIdle()
        val dir = File("build/reports/ux-fix").apply { mkdirs() }
        File(dir, "stop-dialog-${width}x$height-fs$fontScale.png").outputStream().use {
            rule.onNode(isDialog()).captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }

        val problems = mutableListOf<String>()
        val dialog = rule.onNode(isDialog()).getUnclippedBoundsInRoot()
        if (dialog.bottom - dialog.top > height.dp) problems += "the dialog is ${dialog.bottom - dialog.top} tall on a ${height}dp screen"
        val actions = listOf("Stop Set", "Skip Exercise", "End Workout", "Continue Set").associateWith { label ->
            val node = rule.onNode(hasText(label) and hasClickAction())
            val full = node.getUnclippedBoundsInRoot()
            val visible = with(rule.density) { node.fetchSemanticsNode().boundsInRoot.height.toDp() }
            if (visible < full.bottom - full.top - 1.dp) problems += "$label shows $visible of ${full.bottom - full.top}"
            full
        }
        val stop = actions.getValue("Stop Set")
        if (stop.bottom - stop.top < 56.dp) problems += "Stop Set is ${stop.bottom - stop.top} tall"
        actions.filterKeys { it != "Stop Set" }.forEach { (label, b) ->
            if (b.top < stop.top) problems += "$label sits above Stop Set"
            if (b.bottom - b.top >= stop.bottom - stop.top) problems += "$label is as large as Stop Set"
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())

        rule.onNode(hasText("Stop Set") and hasClickAction()).performClick()
        assertEquals(1, stopped)
    }
}
