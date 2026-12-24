package com.devil.phoenixproject.presentation.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.devil.phoenixproject.domain.model.Routine
import com.devil.phoenixproject.domain.usecase.WorkoutPlanExercise
import com.devil.phoenixproject.domain.usecase.WorkoutPlanSet
import com.devil.phoenixproject.domain.usecase.WorkoutProgress
import com.devil.phoenixproject.domain.usecase.WorkoutProgressCalculator
import org.jetbrains.compose.resources.stringResource
import projectphoenix.shared.generated.resources.Res
import projectphoenix.shared.generated.resources.cd_back
import projectphoenix.shared.generated.resources.cd_workout_list_done
import projectphoenix.shared.generated.resources.cd_workout_list_next
import projectphoenix.shared.generated.resources.cd_workout_list_repeat
import projectphoenix.shared.generated.resources.cd_workout_list_set
import projectphoenix.shared.generated.resources.progress_compact
import projectphoenix.shared.generated.resources.progress_full
import projectphoenix.shared.generated.resources.progress_hours
import projectphoenix.shared.generated.resources.progress_minutes
import projectphoenix.shared.generated.resources.progress_sets_left
import projectphoenix.shared.generated.resources.progress_sets_left_one
import projectphoenix.shared.generated.resources.progress_time_compact
import projectphoenix.shared.generated.resources.progress_time_full
import projectphoenix.shared.generated.resources.rest_end_workout
import projectphoenix.shared.generated.resources.rest_exercise_of
import projectphoenix.shared.generated.resources.up_next_superset
import projectphoenix.shared.generated.resources.workout_list_all
import projectphoenix.shared.generated.resources.workout_list_done
import projectphoenix.shared.generated.resources.workout_list_next
import projectphoenix.shared.generated.resources.workout_list_open
import projectphoenix.shared.generated.resources.workout_list_skipped
import projectphoenix.shared.generated.resources.workout_list_title

/** Progress through the loaded routine plus a remaining-time estimate (null until estimated). */
data class WorkoutProgressState(val progress: WorkoutProgress, val minutesLeft: Int?)

/**
 * Null without a loaded routine. The app estimates with RoutineTimeEstimator (history when there
 * is enough, configured rest and set times otherwise) on just the remaining work.
 */
@Composable
fun rememberWorkoutProgress(
    routine: Routine?,
    exerciseIndex: Int,
    setIndex: Int,
    completedExercises: Set<Int>,
    skippedExercises: Set<Int>,
    warmupSetIndex: Int = -1,
    completedSets: Set<Pair<Int, Int>>? = null,
    /** Seconds for the remaining work, or null for no estimate. Supplied by the app wiring. */
    estimateSeconds: suspend (Routine) -> Int? = { null },
): WorkoutProgressState? {
    if (routine == null || routine.exercises.size < 1) return null
    val progress = remember(routine, exerciseIndex, setIndex, completedExercises, skippedExercises, warmupSetIndex, completedSets) {
        WorkoutProgressCalculator.compute(
            routine, exerciseIndex, setIndex, completedExercises, skippedExercises, warmupSetIndex, completedSets,
        )
    }
    val minutesLeft by produceState<Int?>(null, progress) {
        value = runCatching { estimateSeconds(progress.remainingRoutine) }.getOrNull()
            ?.let { seconds -> ((seconds + progress.estimateCorrectionSeconds).coerceAtLeast(0) + 59) / 60 }
    }
    return WorkoutProgressState(progress, minutesLeft)
}

object WorkoutProgressText {
    /** "Ex 4/6 · 9 sets left · ~18 min": fits the HUD top bar. */
    @Composable
    fun compact(state: WorkoutProgressState): String {
        val p = state.progress
        val base = stringResource(Res.string.progress_compact, p.exerciseNumber, p.exerciseCount, setsLeft(p.setsLeft))
        val time = state.minutesLeft?.let { stringResource(Res.string.progress_time_compact, minutes(it)) }
        return listOfNotNull(base, time).joinToString(" · ")
    }

    /** "Exercise 4 of 6 · 9 sets left · about 18 min". */
    @Composable
    fun full(state: WorkoutProgressState): String {
        val p = state.progress
        val base = stringResource(Res.string.progress_full, p.exerciseNumber, p.exerciseCount, setsLeft(p.setsLeft))
        val time = state.minutesLeft?.let { stringResource(Res.string.progress_time_full, minutes(it)) }
        return listOfNotNull(base, time).joinToString(" · ")
    }

    @Composable
    fun setsLeft(n: Int): String =
        if (n == 1) stringResource(Res.string.progress_sets_left_one) else stringResource(Res.string.progress_sets_left, n)

    @Composable
    fun minutes(m: Int): String = when {
        m < 60 -> stringResource(Res.string.progress_minutes, m.coerceAtLeast(1))
        else -> stringResource(Res.string.progress_hours, m / 60, (m % 60).toString().padStart(2, '0'))
    }
}

/** Tappable one-line summary; [onOpen] shows the [WorkoutListSheet]. */
@Composable
fun WorkoutProgressLine(
    state: WorkoutProgressState,
    compact: Boolean,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .clickable(role = Role.Button, onClickLabel = stringResource(Res.string.workout_list_open), onClick = onOpen)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (compact) WorkoutProgressText.compact(state) else WorkoutProgressText.full(state),
            style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Icon(
            Icons.Default.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
    }
}

/** Where you are in the workout, as one large back target; [onOpen] shows the [WorkoutListSheet]. */
@Composable
fun WorkoutHeader(progress: WorkoutProgress, setsLeft: Int, minutesLeft: Int?, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clickable(role = Role.Button, onClickLabel = stringResource(Res.string.workout_list_open), onClick = onOpen),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = stringResource(Res.string.cd_back),
            tint = MaterialTheme.colorScheme.onSurface,
        )
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(Res.string.rest_exercise_of, progress.exerciseNumber, progress.exerciseCount),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            val time = minutesLeft?.let { stringResource(Res.string.progress_time_full, WorkoutProgressText.minutes(it)) }
            Text(
                listOfNotNull(WorkoutProgressText.setsLeft(setsLeft), time).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            stringResource(Res.string.workout_list_all),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

/** Every exercise and set of the workout. Tap a set to do it next; read-only without [onChooseSet]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkoutListSheet(
    plan: List<WorkoutPlanExercise>,
    note: String,
    onChooseSet: ((exerciseIndex: Int, setIndex: Int) -> Unit)?,
    onEndWorkout: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        WorkoutList(plan, note, onChooseSet, onEndWorkout)
    }
}

@Composable
internal fun WorkoutList(
    plan: List<WorkoutPlanExercise>,
    note: String,
    onChooseSet: ((exerciseIndex: Int, setIndex: Int) -> Unit)?,
    onEndWorkout: (() -> Unit)?,
) {
    // Open on the exercise that is up, or the last one worked on, with the one before it in view.
    val focus = plan.indexOfFirst { it.isNext }.takeIf { it >= 0 } ?: plan.indexOfLast { exercise -> exercise.sets.any { it.isDone } }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (focus - 1).coerceAtLeast(0))
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).navigationBarsPadding()) {
        Text(
            stringResource(Res.string.workout_list_title),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.weight(1f, fill = false), state = listState) {
            itemsIndexed(plan, key = { _, item -> item.routineIndex }) { position, item ->
                if (position > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                WorkoutListExercise(item, onChooseSet?.let { choose -> { set: Int -> choose(item.routineIndex, set) } })
            }
        }
        if (onEndWorkout != null) {
            TextButton(onClick = onEndWorkout, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(
                    stringResource(Res.string.rest_end_workout),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun WorkoutListExercise(item: WorkoutPlanExercise, onChooseSet: ((Int) -> Unit)?) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clickable(enabled = onChooseSet != null, role = Role.Button) { onChooseSet?.invoke(item.defaultSetIndex) },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    item.exercise.exercise.displayName.ifBlank { item.exercise.exercise.name },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (item.isNext) FontWeight.Bold else FontWeight.Medium,
                    color = if (item.isDone) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                )
                item.supersetName?.let {
                    Text(
                        stringResource(Res.string.up_next_superset, it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val status = when {
                item.isNext -> Res.string.workout_list_next
                item.isSkipped -> Res.string.workout_list_skipped
                item.isDone -> Res.string.workout_list_done
                else -> null
            }
            if (status != null) {
                Text(
                    stringResource(status),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (item.isNext) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item.sets.forEach { set -> WorkoutListSet(set, onChooseSet) }
        }
    }
}

@Composable
private fun WorkoutListSet(set: WorkoutPlanSet, onChooseSet: ((Int) -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    val label = listOfNotNull(
        stringResource(Res.string.cd_workout_list_set, set.number),
        if (set.isRepeat) stringResource(Res.string.cd_workout_list_repeat) else null,
        if (set.isDone) stringResource(Res.string.cd_workout_list_done) else null,
        if (set.isNext) stringResource(Res.string.cd_workout_list_next) else null,
    ).joinToString(", ")
    Surface(
        onClick = { onChooseSet?.invoke(set.setIndex) },
        enabled = onChooseSet != null,
        modifier = Modifier.defaultMinSize(minWidth = 56.dp, minHeight = 48.dp).clearAndSetSemantics {
            contentDescription = label
            role = Role.Button
            selected = set.isNext
            if (onChooseSet == null) disabled() else onClick { onChooseSet(set.setIndex); true }
        },
        shape = MaterialTheme.shapes.small,
        color = if (set.isNext) colors.primary else colors.surfaceContainerHighest,
        contentColor = when {
            set.isNext -> colors.onPrimary
            set.isDone -> colors.onSurfaceVariant
            else -> colors.onSurface
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        ) {
            if (set.isRepeat) Icon(Icons.Default.Replay, contentDescription = null, modifier = Modifier.size(16.dp))
            Text("${set.number}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (set.isDone) Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
        }
    }
}
