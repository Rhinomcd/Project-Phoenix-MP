package com.devil.phoenixproject.domain.usecase

import com.devil.phoenixproject.domain.model.Routine
import com.devil.phoenixproject.domain.model.RoutineExercise

/** One routine exercise still to do, in routine order. */
data class UpcomingExercise(
    val routineIndex: Int,
    val exercise: RoutineExercise,
    /** Working sets still to do; for the current exercise this includes the set in progress. */
    val setsLeft: Int,
    val isCurrent: Boolean,
    val supersetName: String?,
)

data class WorkoutProgress(
    /** 1-based position of the current exercise among the exercises not skipped. */
    val exerciseNumber: Int,
    val exerciseCount: Int,
    /** Working sets still to do across the routine, including the set in progress. Warm-ups are not counted. */
    val setsLeft: Int,
    /** The current exercise first, then the rest of the routine in order. */
    val upcoming: List<UpcomingExercise>,
    /** The same work as a routine, for [RoutineTimeEstimator]. */
    val remainingRoutine: Routine,
)

/**
 * What is left of a loaded routine, for the active-set and rest screens.
 *
 * "Left" is every exercise not completed or skipped, wherever it sits in the routine (the
 * navigator can jump around), plus the unfinished sets of the current one. On the rest screen
 * pass the set that comes next as [currentSetIndex]. Pure: no repository or clock.
 */
object WorkoutProgressCalculator {
    fun compute(
        routine: Routine,
        currentExerciseIndex: Int,
        currentSetIndex: Int,
        completedExercises: Set<Int>,
        skippedExercises: Set<Int>,
        /** -1 once warm-ups are done or when the exercise has none. */
        currentWarmupSetIndex: Int = -1,
    ): WorkoutProgress {
        val exercises = routine.exercises
        val supersetNames = routine.supersets.associate { it.id to it.name }
        val current = exercises.getOrNull(currentExerciseIndex)
        val currentSupersetId = current?.supersetId

        val upcoming = exercises.mapIndexedNotNull { index, exercise ->
            val isCurrent = index == currentExerciseIndex
            if (!isCurrent && (index in skippedExercises || index in completedExercises)) return@mapIndexedNotNull null
            // A superset runs in rounds, so the current round applies to every member.
            val inCurrentRound = isCurrent || (currentSupersetId != null && exercise.supersetId == currentSupersetId)
            val doneSets = if (inCurrentRound) currentSetIndex.coerceIn(0, exercise.sets) else 0
            val setsLeft = exercise.sets - doneSets
            if (setsLeft <= 0 && !isCurrent) return@mapIndexedNotNull null
            UpcomingExercise(
                routineIndex = index,
                exercise = exercise,
                setsLeft = setsLeft.coerceAtLeast(if (isCurrent) 1 else 0),
                isCurrent = isCurrent,
                supersetName = exercise.supersetId?.let { supersetNames[it] },
            )
        }.sortedBy { if (it.isCurrent) -1 else it.routineIndex }

        val counted = exercises.indices.filter { it !in skippedExercises }
        val exerciseNumber = (counted.indexOf(currentExerciseIndex) + 1).takeIf { it > 0 } ?: 1

        val remainingRoutine = routine.copy(
            exercises = upcoming.sortedBy { it.routineIndex }.map { item ->
                trimToRemaining(
                    item.exercise,
                    setsLeft = item.setsLeft,
                    keepWarmupsFrom = when {
                        !item.isCurrent -> 0
                        currentWarmupSetIndex >= 0 -> currentWarmupSetIndex
                        else -> Int.MAX_VALUE
                    },
                )
            },
        )

        return WorkoutProgress(
            exerciseNumber = exerciseNumber,
            exerciseCount = counted.size.coerceAtLeast(1),
            setsLeft = upcoming.sumOf { it.setsLeft },
            upcoming = upcoming,
            remainingRoutine = remainingRoutine,
        )
    }

    /** Drops finished sets (and warm-ups) so the time estimator only counts what is left. */
    private fun trimToRemaining(exercise: RoutineExercise, setsLeft: Int, keepWarmupsFrom: Int): RoutineExercise {
        val done = (exercise.sets - setsLeft).coerceAtLeast(0)
        return exercise.copy(
            setReps = exercise.setReps.drop(done),
            setWeightsPerCableKg = exercise.setWeightsPerCableKg.drop(done),
            setRestSeconds = exercise.setRestSeconds.drop(done),
            setEchoLevels = exercise.setEchoLevels.drop(done),
            setWeightsPercentOfPR = exercise.setWeightsPercentOfPR.drop(done),
            warmupSets = exercise.warmupSets.drop(keepWarmupsFrom.coerceAtMost(exercise.warmupSets.size)),
        )
    }
}
