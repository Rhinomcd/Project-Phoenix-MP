package com.devil.phoenixproject.domain.usecase

import com.devil.phoenixproject.domain.model.RoutineExercise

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
            exercise.duration ?: 30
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
