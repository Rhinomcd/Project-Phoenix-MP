package com.devil.phoenixproject.presentation.manager

internal object ExerciseCountdownCuePolicy {
    fun shouldEmitTick(
        remainingSeconds: Int,
        isPaused: Boolean,
        lastTickedSecond: Int,
        beepsEnabled: Boolean,
        countdownBeepsEnabled: Boolean,
    ): Boolean = !isPaused &&
        remainingSeconds in 1..10 &&
        remainingSeconds != lastTickedSecond &&
        beepsEnabled &&
        countdownBeepsEnabled

    fun lastTickedSecondAfterRemainingChange(
        previousRemainingSeconds: Int,
        currentRemainingSeconds: Int,
        lastTickedSecond: Int,
    ): Int = if (currentRemainingSeconds > previousRemainingSeconds) {
        -1
    } else {
        lastTickedSecond
    }
}
