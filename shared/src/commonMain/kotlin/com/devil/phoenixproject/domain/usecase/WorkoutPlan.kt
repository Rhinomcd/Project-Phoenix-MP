package com.devil.phoenixproject.domain.usecase

import com.devil.phoenixproject.domain.model.Routine
import com.devil.phoenixproject.domain.model.RoutineExercise

data class WorkoutPlanSet(
    val setIndex: Int,
    /** 1-based number of the planned set; a repeat keeps the number of the set it repeats. */
    val number: Int,
    val isDone: Boolean,
    val isNext: Boolean,
    val isRepeat: Boolean,
)

data class WorkoutPlanExercise(
    val routineIndex: Int,
    val exercise: RoutineExercise,
    val sets: List<WorkoutPlanSet>,
    val supersetName: String?,
    val isSkipped: Boolean = false,
) {
    val isDone: Boolean get() = sets.all { it.isDone || it.isRepeat }
    val isNext: Boolean get() = sets.any { it.isNext }

    /** The set a tap on the exercise opens: the one already up, else the first unfinished, else the first again. */
    val defaultSetIndex: Int
        get() = (sets.firstOrNull { it.isNext } ?: sets.firstOrNull { !it.isDone && !it.isRepeat } ?: sets.first()).setIndex
}

/** Every exercise and set of a workout in routine order, finished ones included. */
object WorkoutPlan {
    fun of(
        routine: Routine,
        completed: Set<Pair<Int, Int>>,
        next: Pair<Int, Int>?,
        skipped: Set<Int> = emptySet(),
    ): List<WorkoutPlanExercise> {
        val supersetNames = routine.supersets.associate { it.id to it.name }
        return routine.exercises.mapIndexedNotNull { index, exercise ->
            val sets = exercise.setReps.indices.mapNotNull { setIndex ->
                val repeats = exercise.repeatedSetIndex(setIndex)
                val step = index to setIndex
                // A repeat that was left without doing it is not part of the plan.
                if (repeats != null && step !in completed && step != next) return@mapNotNull null
                WorkoutPlanSet(
                    setIndex = setIndex,
                    number = (repeats ?: setIndex) + 1,
                    isDone = step in completed,
                    isNext = step == next,
                    isRepeat = repeats != null,
                )
            }
            if (sets.isEmpty()) return@mapIndexedNotNull null
            WorkoutPlanExercise(index, exercise, sets, exercise.supersetId?.let { supersetNames[it] }, index in skipped)
        }
    }

    /** Sets still to do; an exercise the user skipped on purpose does not count. */
    fun setsNotDone(plan: List<WorkoutPlanExercise>): Int =
        plan.filterNot { it.isSkipped }.sumOf { exercise -> exercise.sets.count { !it.isDone && !it.isRepeat } }
}
