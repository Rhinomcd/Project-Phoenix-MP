package com.devil.phoenixproject.presentation.components

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.devil.phoenixproject.data.ble.HrmBleManager
import com.devil.phoenixproject.data.ble.HrmCapabilities
import com.devil.phoenixproject.data.ble.HrmCapabilityState
import com.devil.phoenixproject.domain.model.ConnectionState
import com.devil.phoenixproject.domain.model.HrMeasurement
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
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
class UxHrmWorkoutStripTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    @Config(qualifiers = "w852dp-h393dp-land")
    fun polarStripIsReadableAndTareIsAGloveTarget() {
        val manager = mockk<HrmBleManager>(relaxed = true)
        every { manager.connectionState } returns MutableStateFlow(ConnectionState.Connected("Polar H10", "AA:BB:CC:DD:EE:FF"))
        every { manager.hrMeasurement } returns MutableStateFlow(HrMeasurement(hr = 142, contactDetected = true))
        every { manager.isContactDetected } returns MutableStateFlow(true)
        every { manager.capabilities } returns MutableStateFlow(
            HrmCapabilities(rrIntervals = HrmCapabilityState.CONFIRMED, polarPmd = HrmCapabilityState.CONFIRMED),
        )
        every { manager.latestAcc } returns MutableStateFlow(null)
        every { manager.torsoPitchDeg } returns MutableStateFlow(12.3)
        every { manager.torsoRollDeg } returns MutableStateFlow(-4.1)
        every { manager.dynamicAccMg } returns MutableStateFlow(85)
        every { manager.rrBeats } returns MutableSharedFlow()
        every { manager.ecgStream } returns MutableSharedFlow()

        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxWidth().testTag("strip")) { HrmWorkoutStrip(hrmBleManager = manager) }
            }
        }
        rule.waitForIdle()
        val dir = File("build/reports/ux-fix").apply { mkdirs() }
        File(dir, "hrm-strip-852x393.png").outputStream().use {
            rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }

        val problems = mutableListOf<String>()
        val tare = rule.onNode(hasText("0° Tare") and hasClickAction()).getUnclippedBoundsInRoot()
        if (tare.bottom - tare.top < 48.dp) problems += "0° Tare is ${tare.bottom - tare.top} tall"
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .forEach { node ->
                val out = mutableListOf<TextLayoutResult>()
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(out)
                val layout = out.first()
                if (layout.layoutInput.style.fontSize < 11.sp) {
                    problems += "'${layout.layoutInput.text.text}' is ${layout.layoutInput.style.fontSize}"
                }
            }
        val strip = rule.onNodeWithTag("strip").getUnclippedBoundsInRoot()
        if (strip.bottom - strip.top > 72.dp) problems += "the strip takes ${strip.bottom - strip.top} of HUD height"
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}
