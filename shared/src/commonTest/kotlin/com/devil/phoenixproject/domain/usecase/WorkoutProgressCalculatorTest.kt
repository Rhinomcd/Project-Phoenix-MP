package com.devil.phoenixproject.domain.usecase

import com.devil.phoenixproject.domain.model.Exercise
import com.devil.phoenixproject.domain.model.Routine
import com.devil.phoenixproject.domain.model.RoutineExercise
import com.devil.phoenixproject.domain.model.Superset
import com.devil.phoenixproject.domain.model.WarmupSet
import kotlin.test.Test
import kotlin.test.assertEquals

class WorkoutProgressCalculatorTest {
    private fun ex(i: Int, sets: Int = 3, supersetId: String? = null) = RoutineExercise(
        id = "re$i",
        exercise = Exercise(id = "e$i", name = "Exercise $i", muscleGroup = "Chest"),
        orderIndex = i,
        setReps = List(sets) { 10 },
        weightPerCableKg = 20f,
        setRestSeconds = List(sets) { 60 + it },
        supersetId = supersetId,
    )

    private val sixExercises = Routine(id = "r", name = "Push", exercises = (0 until 6).map { ex(it) })

    private fun compute(
        routine: Routine = sixExercises,
        exercise: Int,
        set: Int,
        completed: Set<Int> = emptySet(),
        skipped: Set<Int> = emptySet(),
        warmup: Int = -1,
    ) = WorkoutProgressCalculator.compute(routine, exercise, set, completed, skipped, warmup)

    @Test
    fun midRoutineCountsTheSetInProgressAndEveryLaterSet() {
        // Exercise 4 of 6, on its second set: 2 + 3 + 3 = 8 sets left.
        val p = compute(exercise = 3, set = 1, completed = setOf(0, 1, 2))
        assertEquals(4, p.exerciseNumber)
        assertEquals(6, p.exerciseCount)
        assertEquals(8, p.setsLeft)
        assertEquals(listOf(3, 4, 5), p.upcoming.map { it.routineIndex })
        assertEquals(listOf(2, 3, 3), p.upcoming.map { it.setsLeft })
        assertEquals(true, p.upcoming.first().isCurrent)
    }

    @Test
    fun skippedExercisesLeaveTheCountAndTheList() {
        val p = compute(exercise = 3, set = 0, completed = setOf(0, 2), skipped = setOf(1, 5))
        assertEquals(3, p.exerciseNumber)
        assertEquals(4, p.exerciseCount)
        assertEquals(listOf(3, 4), p.upcoming.map { it.routineIndex })
        assertEquals(6, p.setsLeft)
    }

    @Test
    fun anExerciseJumpedPastStillCountsAsLeft() {
        // Navigator jumped from 1 to 3; exercise 2 was neither done nor skipped.
        val p = compute(exercise = 3, set = 0, completed = setOf(0, 1))
        assertEquals(listOf(3, 2, 4, 5), p.upcoming.map { it.routineIndex })
        assertEquals(12, p.setsLeft)
    }

    @Test
    fun lastSetOfLastExerciseShowsOneSetLeft() {
        val p = compute(exercise = 5, set = 2, completed = (0 until 5).toSet())
        assertEquals(1, p.setsLeft)
        assertEquals(1, p.upcoming.size)
    }

    @Test
    fun supersetMembersShareTheCurrentRound() {
        val routine = Routine(
            id = "r",
            name = "SS",
            exercises = listOf(ex(0, supersetId = "s"), ex(1, supersetId = "s"), ex(2)),
            supersets = listOf(Superset(id = "s", routineId = "r", name = "A")),
        )
        val p = compute(routine, exercise = 0, set = 1)
        assertEquals(listOf(2, 2, 3), p.upcoming.map { it.setsLeft })
        assertEquals("A", p.upcoming.first().supersetName)
    }

    @Test
    fun remainingRoutineDropsFinishedSetsAndWarmups() {
        val withWarmups = sixExercises.copy(
            exercises = sixExercises.exercises.mapIndexed { i, e ->
                if (i == 3) e.copy(warmupSets = listOf(WarmupSet(5, 50), WarmupSet(3, 70))) else e
            },
        )
        val working = compute(withWarmups, exercise = 3, set = 1, completed = setOf(0, 1, 2))
        val current = working.remainingRoutine.exercises.first { it.id == "re3" }
        assertEquals(2, current.sets)
        assertEquals(listOf(61, 62), current.setRestSeconds)
        assertEquals(0, current.warmupSets.size)

        val inWarmup = compute(withWarmups, exercise = 3, set = 0, completed = setOf(0, 1, 2), warmup = 1)
        assertEquals(1, inWarmup.remainingRoutine.exercises.first { it.id == "re3" }.warmupSets.size)
        assertEquals(9, inWarmup.setsLeft)
    }
}
