package com.devil.phoenixproject.domain.usecase

import com.devil.phoenixproject.domain.model.AddedRoutineSet
import com.devil.phoenixproject.domain.model.EccentricLoad
import com.devil.phoenixproject.domain.model.EchoLevel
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

    private val superset = Routine(
        id = "r",
        name = "SS",
        exercises = listOf(
            ex(0, supersetId = "s").copy(orderInSuperset = 0, warmupSets = listOf(WarmupSet(5, 50))),
            ex(1, supersetId = "s").copy(orderInSuperset = 1, warmupSets = listOf(WarmupSet(5, 50))),
            ex(2),
        ),
        supersets = listOf(Superset(id = "s", routineId = "r", name = "A", orderIndex = 0)),
    )

    private fun RoutineExercise.addWorkingSet(repeat: Boolean) = withAddedSet(
        AddedRoutineSet(sets, 0, 6, 30f, 90, EchoLevel.HARD, EccentricLoad.LOAD_50, 1f, isRepeat = repeat),
    )

    @Test
    fun anEarlierRepeatDoesNotMoveTheSupersetPartnerBackARound() {
        val a = superset.exercises.first().addWorkingSet(repeat = true).addWorkingSet(repeat = false)
        val b = ex(1, sets = 5, supersetId = "s").copy(orderInSuperset = 1)
        val routine = superset.copy(exercises = listOf(a, b))
        val onA = compute(routine, exercise = 0, set = 4)
        assertEquals(listOf(1, 1), onA.upcoming.map { it.setsLeft })
        assertEquals(listOf(64), onA.upcoming.last().remaining.setRestSeconds)
        assertEquals(1, compute(routine, exercise = 1, set = 4).setsLeft)
    }

    @Test
    fun theActiveRepeatUsesItsOwnPrescriptionBeforeTheNextPlannedSet() {
        val lift = ex(0, 2).copy(setReps = listOf(8, 5)).addWorkingSet(repeat = true)
        val routine = sixExercises.copy(exercises = listOf(lift))
        val progress = compute(routine, exercise = 0, set = 2)
        val remaining = progress.upcoming.single().remaining
        assertEquals(listOf(6, 5), remaining.setReps)
        assertEquals(30f, remaining.weightPerCableKg)
        assertEquals(listOf(30f, 20f), remaining.setWeightsPerCableKg)
        assertEquals(listOf(90, 61), remaining.setRestSeconds)
        assertEquals(EchoLevel.HARD, remaining.getEchoLevelForSet(0))
        assertEquals(EccentricLoad.LOAD_50, remaining.getEccentricLoadForSet(0))
        assertEquals(1f, remaining.getProgressionForSet(0))
        assertEquals(remaining, progress.remainingRoutine.exercises.single())
        assertEquals(listOf(5), compute(routine, exercise = 0, set = 1).upcoming.single().remaining.setReps)
    }

    @Test
    fun supersetCountsTheRoundPerMember() {
        // A2 in progress: A has A2, A3 left; B has B2, B3 left (B1 done).
        val onA2 = compute(superset, exercise = 0, set = 1)
        assertEquals(listOf(2, 2, 3), onA2.upcoming.map { it.setsLeft })
        assertEquals("A", onA2.upcoming.first().supersetName)
        // B2 in progress after A2: A3, B2, B3 left.
        val onB2 = compute(superset, exercise = 1, set = 1)
        assertEquals(mapOf(0 to 1, 1 to 2, 2 to 3), onB2.upcoming.associate { it.routineIndex to it.setsLeft })
        assertEquals(6, onB2.setsLeft)
    }

    @Test
    fun midRoundSupersetCorrectsTheInRoundRest() {
        // On B (round 1): A already rested into B this round, which the whole-round estimate repeats.
        assertEquals(-10, compute(superset, exercise = 1, set = 1).estimateCorrectionSeconds)
        // At the start of a round nothing is repeated.
        assertEquals(0, compute(superset, exercise = 0, set = 1).estimateCorrectionSeconds)
    }

    @Test
    fun upNextRowsDescribeOnlyTheSetsLeft() {
        val pyramid = sixExercises.copy(
            exercises = sixExercises.exercises.mapIndexed { i, e -> if (i == 3) e.copy(setReps = listOf(10, 8, 6)) else e },
        )
        val p = compute(pyramid, exercise = 3, set = 2, completed = setOf(0, 1, 2))
        assertEquals(listOf(6), p.upcoming.first().remaining.setReps)
        assertEquals(listOf(10, 8, 6), p.upcoming.first().exercise.setReps)
    }

    @Test
    fun startedSupersetMembersKeepNoWarmups() {
        val onB2 = compute(superset, exercise = 1, set = 1)
        assertEquals(listOf(0, 0), onB2.remainingRoutine.exercises.filter { it.supersetId == "s" }.map { it.warmupSets.size })
        // Round 1 on A: B has not started, so its warm-up is still ahead.
        val onA1 = compute(superset, exercise = 0, set = 0)
        assertEquals(1, onA1.remainingRoutine.exercises.first { it.id == "re1" }.warmupSets.size)
    }

    @Test
    fun finishedSupersetLeavesNoEmptyContainer() {
        val p = compute(superset, exercise = 2, set = 0, completed = setOf(0, 1))
        assertEquals(emptyList(), p.remainingRoutine.supersets)
        assertEquals(1, p.remainingRoutine.getItems().size)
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

    @Test
    fun setsDoneOutOfOrderLeaveTheEarlierOnesToDo() {
        val done = setOf(0 to 0, 3 to 2)
        val p = WorkoutProgressCalculator.compute(sixExercises, 2, 2, setOf(0), emptySet(), completedSets = done)
        assertEquals(16, p.setsLeft)
        assertEquals(listOf(2, 3, 3, 2, 3, 3), p.remainingRoutine.exercises.map { it.sets })
        assertEquals(62, p.upcoming.first().remaining.setRestSeconds.first())
    }
}
