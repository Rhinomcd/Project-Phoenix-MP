package com.devil.phoenixproject.presentation.screen

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.devil.phoenixproject.domain.model.LogicalSetKey
import com.devil.phoenixproject.domain.model.SetType
import com.devil.phoenixproject.presentation.manager.RestActionIdentity
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class RestRetryPreviewTest {
    @Test
    fun restoredFinalSetOffersRetryWithoutDeclaringWorkoutComplete() = runComposeUiTest {
        val key = LogicalSetKey("routine", "squat", 1, SetType.STANDARD)
        val identity = RestActionIdentity("transition", "source", "offer", key, null, null)
        val offer = DropSetOfferUiState.Unresolved(
            context = DropSetOfferContext(identity, "Squat", 2, 20f, 5f),
            candidates = emptyList(),
            remainingDrops = 1,
        )
        setContent {
            RestTimerCard(
                restSecondsRemaining = 10,
                nextExerciseName = "",
                isLastExercise = true,
                currentSet = 0,
                totalSets = 0,
                isRestored = true,
                dropSetOffer = offer,
                formatWeightWithUnit = { weight, _ -> weight.toString() },
                onSkipRest = {},
                onEndWorkout = {},
            )
        }
        onNodeWithText("Retry set").assertExists()
        onNodeWithText("Workout Complete").assertDoesNotExist()
        onNodeWithText("UP NEXT").assertDoesNotExist()
    }
}
