package com.devil.phoenixproject.domain.usecase

import com.devil.phoenixproject.domain.model.RoutineExercise
import com.devil.phoenixproject.domain.model.WorkoutParameters

/** What one working set asks for. */
sealed interface SetTarget {
    data class Reps(val reps: Int) : SetTarget
    data object Amrap : SetTarget
    data class Seconds(val seconds: Int) : SetTarget
}

/** The working sets an exercise still has, written as reps × sets ("8 × 2", or "10, 8 × 2" when targets differ). */
object RemainingSetTargets {
    /**
     * Targets for sets [fromSetIndex] through the last set of [exercise]. [nextSetReps] replaces the
     * first set's rep target when it is a rep set, so an edit made on the rest screen shows here too.
     */
    fun of(exercise: RoutineExercise, fromSetIndex: Int, nextSetReps: Int? = null): List<SetTarget> {
        val timedSeconds = if (exercise.exercise.isBodyweight) {
            exercise.executionTimedDurationSeconds ?: 30
        } else {
            exercise.executionTimedDurationSeconds
        }
        return (fromSetIndex.coerceAtLeast(0) until exercise.sets).map { setIndex ->
            when {
                timedSeconds != null -> SetTarget.Seconds(timedSeconds)
                exercise.isAmrapSet(setIndex) -> SetTarget.Amrap
                setIndex == fromSetIndex && nextSetReps != null -> SetTarget.Reps(nextSetReps)
                else -> SetTarget.Reps(exercise.setReps[setIndex] ?: exercise.reps)
            }
        }
    }

    /**
     * The rest screen's "Next:" text for [exercise] from set [fromSetIndex]. [params] count as an edit
     * only when [paramsEdited]: a rest restored after the app was killed still holds the finished
     * set's command there, and the next set runs the plan unless the user changes it.
     */
    fun upNext(exercise: RoutineExercise, fromSetIndex: Int, params: WorkoutParameters, paramsEdited: Boolean): String =
        format(of(exercise, fromSetIndex, nextSetReps = params.reps.takeIf { paramsEdited && !params.isAMRAP && it > 0 }))

    /**
     * What working set [setIndex] runs once its warm-up ends. [params] carries the set's command,
     * including edits made before it started, except during a variable warm-up set (it holds the
     * warm-up's reps until the working set restores the plan) and on a timed cable set (it keeps
     * a rep count the timer replaces); those read the routine.
     */
    fun workingTarget(params: WorkoutParameters, exercise: RoutineExercise?, setIndex: Int, warmupSetIndex: Int): SetTarget? = when {
        params.isJustLift -> null
        exercise != null && (warmupSetIndex >= 0 || exercise.executionTimedDurationSeconds != null) ->
            of(exercise, setIndex).firstOrNull()
        params.isAMRAP -> SetTarget.Amrap
        params.reps > 0 -> SetTarget.Reps(params.reps)
        else -> null
    }

    fun format(targets: List<SetTarget>): String {
        val groups = mutableListOf<Pair<SetTarget, Int>>()
        for (target in targets) {
            val last = groups.lastOrNull()
            if (last?.first == target) groups[groups.lastIndex] = target to last.second + 1 else groups += target to 1
        }
        return groups.joinToString(", ") { (target, count) ->
            if (count == 1 && groups.size > 1) label(target) else "${label(target)} × $count"
        }
    }

    private fun label(target: SetTarget): String = when (target) {
        is SetTarget.Reps -> target.reps.toString()
        SetTarget.Amrap -> "AMRAP"
        is SetTarget.Seconds -> "${target.seconds}s"
    }
}
