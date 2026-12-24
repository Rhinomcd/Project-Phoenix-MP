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
    /** [exercise] trimmed to the sets (and warm-ups) still to do: what the Up next row describes. */
    val remaining: RoutineExercise = exercise,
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
    /**
     * Seconds to add to the estimate of [remainingRoutine]. The estimator assumes whole superset
     * rounds, so mid-round it also counts the in-round rest of members already done this round.
     */
    val estimateCorrectionSeconds: Int = 0,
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
        /**
         * Finished sets as (exercise index, set index). With them, what is left is every other set of
         * an exercise not skipped, in whatever order they were done. Null counts on from the current set.
         */
        completedSets: Set<Pair<Int, Int>>? = null,
    ): WorkoutProgress {
        val exercises = routine.exercises
        val current = exercises.getOrNull(currentExerciseIndex)
        // Navigation uses raw set indices. A repeat occupies its source's round for every member.
        val round = current?.repeatedSetIndex(currentSetIndex) ?: currentSetIndex
        val supersetNames = routine.supersets.associate { it.id to it.name }
        val currentSupersetId = current?.supersetId

        val upcoming = exercises.mapIndexedNotNull { index, exercise ->
            val isCurrent = index == currentExerciseIndex
            val finished = completedSets == null && index in completedExercises
            if (!isCurrent && (index in skippedExercises || finished)) return@mapIndexedNotNull null
            val done = completedSets?.filter { it.first == index }?.map { it.second }?.toSet()
            val first = if (done == null) firstRemainingIndex(exercise, isCurrent, current, round) else 0
            val remaining = exercise.remainingWork(
                first = first,
                activeIndex = currentSetIndex.takeIf { isCurrent },
                completed = done,
                keepWarmupsFrom = when {
                    isCurrent -> if (currentWarmupSetIndex >= 0) currentWarmupSetIndex else Int.MAX_VALUE
                    first > 0 || !done.isNullOrEmpty() -> Int.MAX_VALUE
                    else -> 0
                },
            )
            if (remaining.sets == 0 && !isCurrent) return@mapIndexedNotNull null
            UpcomingExercise(
                routineIndex = index,
                exercise = exercise,
                remaining = remaining,
                setsLeft = remaining.sets.coerceAtLeast(1),
                isCurrent = isCurrent,
                supersetName = exercise.supersetId?.let { supersetNames[it] },
            )
        }.sortedBy { if (it.isCurrent) -1 else it.routineIndex }

        val counted = exercises.indices.filter { it !in skippedExercises }
        val exerciseNumber = (counted.indexOf(currentExerciseIndex) + 1).takeIf { it > 0 } ?: 1

        val remainingExercises = upcoming.sortedBy { it.routineIndex }.map { it.remaining }
        val usedSupersets = remainingExercises.mapNotNull { it.supersetId }.toSet()
        val doneThisRound = if (current?.supersetId == null) {
            0
        } else {
            remainingExercises.count { it.supersetId == current.supersetId && it.orderInSuperset < current.orderInSuperset }
        }
        val restBetween = routine.supersets.firstOrNull { it.id == currentSupersetId }?.restBetweenSeconds ?: 0
        val remainingRoutine = routine.copy(
            exercises = remainingExercises,
            // An empty container would still count as an item (and a transition) in the estimate.
            supersets = routine.supersets.filter { it.id in usedSupersets },
        )

        return WorkoutProgress(
            exerciseNumber = exerciseNumber,
            exerciseCount = counted.size.coerceAtLeast(1),
            setsLeft = upcoming.sumOf { it.setsLeft },
            upcoming = upcoming,
            remainingRoutine = remainingRoutine,
            estimateCorrectionSeconds = -doneThisRound * restBetween,
        )
    }

    private fun firstRemainingIndex(exercise: RoutineExercise, isCurrent: Boolean, current: RoutineExercise?, round: Int): Int {
        val first = when {
            isCurrent -> round
            current?.supersetId == null || exercise.supersetId != current.supersetId -> 0
            exercise.orderInSuperset < current.orderInSuperset -> round + 1
            else -> round
        }
        return first.coerceIn(0, exercise.sets)
    }

    private fun RoutineExercise.remainingWork(first: Int, activeIndex: Int?, completed: Set<Int>?, keepWarmupsFrom: Int): RoutineExercise {
        val remainingIndices = if (completed == null) {
            (first until sets).mapNotNull { index ->
                when {
                    repeatedSetIndex(index) != null -> null
                    index == first && activeIndex != null && activeIndex in setReps.indices -> activeIndex
                    else -> index
                }
            }
        } else {
            val open = setReps.indices.filter { repeatedSetIndex(it) == null && it !in completed && it != activeIndex }
            listOfNotNull(activeIndex?.takeIf { it in setReps.indices }) + open
        }
        val next = remainingIndices.firstOrNull() ?: first
        fun <T> List<T>.remaining() = remainingIndices.filter { it in indices }.map { this[it] }
        return copy(
            setReps = setReps.remaining(),
            setWeightsPerCableKg = setWeightsPerCableKg.remaining(),
            setRestSeconds = setRestSeconds.remaining(),
            setEchoLevels = setEchoLevels.remaining(),
            setWeightsPercentOfPR = setWeightsPercentOfPR.remaining(),
            weightPerCableKg = setWeightsPerCableKg.getOrNull(next) ?: weightPerCableKg,
            eccentricLoad = getEccentricLoadForSet(next),
            progressionKg = getProgressionForSet(next),
            warmupSets = warmupSets.drop(keepWarmupsFrom),
            addedSets = emptyList(),
        )
    }
}
