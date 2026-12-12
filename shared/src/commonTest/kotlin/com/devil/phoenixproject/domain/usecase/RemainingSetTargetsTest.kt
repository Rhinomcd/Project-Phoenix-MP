package com.devil.phoenixproject.domain.usecase

import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.RoutineExercise
import kotlin.test.Test
import kotlin.test.assertEquals

class RemainingSetTargetsTest {
    private fun exercise(
        setReps: List<Int?>,
        isAMRAP: Boolean = false,
        duration: Int? = null,
        bodyweight: Boolean = false,
    ) = RoutineExercise(
        id = "re",
        exercise = Exercise(id = "e", name = "Triceps Rope", muscleGroup = "Arms", isBodyweightOverride = bodyweight),
        orderIndex = 0,
        setReps = setReps,
        weightPerCableKg = 20f,
        isAMRAP = isAMRAP,
        duration = duration,
    )

    private fun text(exercise: RoutineExercise, from: Int, nextSetReps: Int? = null) =
        RemainingSetTargets.format(RemainingSetTargets.of(exercise, from, nextSetReps))

    @Test
    fun equalTargetsReadAsRepsTimesSets() {
        assertEquals("8 × 2", text(exercise(listOf(8, 8)), from = 0))
        assertEquals("8 × 2", text(exercise(listOf(8, 8, 8)), from = 1))
    }

    @Test
    fun theLastSetStillShowsItsCount() {
        assertEquals("8 × 1", text(exercise(listOf(8, 8, 8)), from = 2))
    }

    @Test
    fun differingTargetsGroupConsecutiveSets() {
        assertEquals("10, 8 × 2", text(exercise(listOf(10, 8, 8)), from = 0))
        assertEquals("12, 10, 8", text(exercise(listOf(12, 10, 8)), from = 0))
        assertEquals("10 × 2, 8 × 2", text(exercise(listOf(10, 10, 8, 8)), from = 0))
        assertEquals("8, 10, 8", text(exercise(listOf(8, 10, 8)), from = 0))
    }

    @Test
    fun onlyTheSetsStillToDoCount() {
        assertEquals("8 × 2", text(exercise(listOf(12, 10, 8, 8)), from = 2))
    }

    @Test
    fun anEditedNextSetReplacesOnlyItsOwnTarget() {
        assertEquals("6, 8", text(exercise(listOf(8, 8)), from = 0, nextSetReps = 6))
        assertEquals("8 × 2", text(exercise(listOf(10, 8)), from = 0, nextSetReps = 8))
    }

    @Test
    fun amrapSetsReadAsAmrap() {
        assertEquals("8 × 2, AMRAP", text(exercise(listOf(8, 8, 8), isAMRAP = true), from = 0))
        assertEquals("AMRAP × 1", text(exercise(listOf(8, null)), from = 1, nextSetReps = 10))
    }

    @Test
    fun timedSetsReadInSeconds() {
        assertEquals("45s × 3", text(exercise(listOf(10, 10, 10), duration = 45), from = 0))
        assertEquals("30s × 2", text(exercise(listOf(10, 10), bodyweight = true), from = 0))
    }
}
