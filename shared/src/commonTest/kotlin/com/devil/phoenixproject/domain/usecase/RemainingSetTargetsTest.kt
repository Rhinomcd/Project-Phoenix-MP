package com.devil.phoenixproject.domain.usecase

import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.ProgramMode
import com.devil.phoenixproject.domain.model.RoutineExercise
import com.devil.phoenixproject.domain.model.WarmupSet
import com.devil.phoenixproject.domain.model.WorkoutParameters
import kotlin.test.Test
import kotlin.test.assertEquals

class RemainingSetTargetsTest {
    private fun exercise(
        setReps: List<Int?>,
        isAMRAP: Boolean = false,
        duration: Int? = null,
        bodyweight: Boolean = false,
        warmupSets: List<WarmupSet> = emptyList(),
    ) = RoutineExercise(
        id = "re",
        exercise = Exercise(id = "e", name = "Triceps Rope", muscleGroup = "Arms", isBodyweightOverride = bodyweight),
        orderIndex = 0,
        setReps = setReps,
        weightPerCableKg = 20f,
        isAMRAP = isAMRAP,
        duration = duration,
        warmupSets = warmupSets,
    )

    private fun params(reps: Int, isAMRAP: Boolean = false) =
        WorkoutParameters(programMode = ProgramMode.OldSchool, reps = reps, isAMRAP = isAMRAP, warmupReps = 3)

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

    @Test
    fun aBodyweightSetWithAnUnsupportedDurationShowsTheThirtySecondsItRuns() {
        assertEquals("30s × 2", text(exercise(listOf(10, 10), duration = 5, bodyweight = true), from = 0))
    }

    @Test
    fun aRestoredRestShowsThePlanNotTheFinishedSetsCommand() {
        val exercise = exercise(listOf(12, 8, 8))
        assertEquals("8 × 2", RemainingSetTargets.format(RemainingSetTargets.forRest(exercise, fromSetIndex = 1, params = params(12), paramsEdited = false)))
    }

    @Test
    fun aRestEditShowsInTheNextSet() {
        val exercise = exercise(listOf(12, 8, 8))
        assertEquals("10, 8", RemainingSetTargets.format(RemainingSetTargets.forRest(exercise, fromSetIndex = 1, params = params(10), paramsEdited = true)))
        assertEquals("8 × 2", RemainingSetTargets.format(RemainingSetTargets.forRest(exercise, fromSetIndex = 1, params = params(8), paramsEdited = true)))
    }

    @Test
    fun aVariableWarmupSetShowsTheWorkingTargetNotTheWarmupReps() {
        val warmups = listOf(WarmupSet(reps = 5, percentOfWorking = 50))
        assertEquals(
            SetTarget.Reps(12),
            RemainingSetTargets.workingTarget(params(5), exercise(listOf(12, 12), warmupSets = warmups), setIndex = 0, warmupSetIndex = 0),
        )
        assertEquals(
            SetTarget.Amrap,
            RemainingSetTargets.workingTarget(params(5), exercise(listOf(null), warmupSets = warmups), setIndex = 0, warmupSetIndex = 0),
        )
    }

    @Test
    fun aTimedCableSetShowsItsDurationNotReps() {
        assertEquals(
            SetTarget.Seconds(45),
            RemainingSetTargets.workingTarget(params(10), exercise(listOf(10, 10), duration = 45), setIndex = 0, warmupSetIndex = -1),
        )
    }

    @Test
    fun outsideWarmupSetsTheCommandKeepsAnEditMadeBeforeTheSet() {
        val exercise = exercise(listOf(10, 10))
        assertEquals(SetTarget.Reps(12), RemainingSetTargets.workingTarget(params(12), exercise, setIndex = 0, warmupSetIndex = -1))
        assertEquals(SetTarget.Amrap, RemainingSetTargets.workingTarget(params(12, isAMRAP = true), exercise, setIndex = 0, warmupSetIndex = -1))
        assertEquals(null, RemainingSetTargets.workingTarget(params(0).copy(isJustLift = true), null, setIndex = 0, warmupSetIndex = -1))
    }
}
