package com.devil.phoenixproject.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.devil.phoenixproject.data.repository.UserProfileRepository
import com.devil.phoenixproject.domain.model.Routine
import com.devil.phoenixproject.domain.model.WeightUnit
import com.devil.phoenixproject.domain.usecase.RoutineTimeEstimator
import com.devil.phoenixproject.domain.usecase.WorkoutProgress
import com.devil.phoenixproject.domain.usecase.WorkoutProgressCalculator
import org.koin.mp.KoinPlatformTools

/** Progress through the loaded routine plus a remaining-time estimate (null until estimated). */
data class WorkoutProgressState(val progress: WorkoutProgress, val minutesLeft: Int?)

/**
 * Null for a single exercise or Just Lift. The estimate reuses [RoutineTimeEstimator] (history
 * when there is enough, configured rest and set times otherwise) on just the remaining work.
 */
@Composable
fun rememberWorkoutProgress(
    routine: Routine?,
    exerciseIndex: Int,
    setIndex: Int,
    completedExercises: Set<Int>,
    skippedExercises: Set<Int>,
    warmupSetIndex: Int = -1,
): WorkoutProgressState? {
    if (routine == null || routine.exercises.size < 1) return null
    val progress = remember(routine, exerciseIndex, setIndex, completedExercises, skippedExercises, warmupSetIndex) {
        WorkoutProgressCalculator.compute(routine, exerciseIndex, setIndex, completedExercises, skippedExercises, warmupSetIndex)
    }
    // Looked up without koinInject so the screen still renders where Koin isn't started
    // (UI tests); the line then simply has no time estimate.
    val koin = remember { KoinPlatformTools.defaultContext().getOrNull() }
    val estimator = remember(koin) { koin?.getOrNull<RoutineTimeEstimator>() }
    val profiles = remember(koin) { koin?.getOrNull<UserProfileRepository>() }
    val minutesLeft by produceState<Int?>(null, progress, estimator) {
        if (estimator == null) return@produceState
        val profileId = profiles?.activeProfile?.value?.id ?: routine.profileId
        value = runCatching { estimator.estimateRoutineDuration(progress.remainingRoutine, profileId) }
            .getOrNull()
            ?.let { (it.totalSeconds + 59) / 60 }
    }
    return WorkoutProgressState(progress, minutesLeft)
}

object WorkoutProgressText {
    /** "Ex 4/6 · 9 sets left · ~18 min": fits the HUD top bar. */
    fun compact(state: WorkoutProgressState): String = buildString {
        val p = state.progress
        append("Ex ${p.exerciseNumber}/${p.exerciseCount} · ${setsLeft(p.setsLeft)}")
        state.minutesLeft?.let { append(" · ~${minutes(it)}") }
    }

    /** "Exercise 4 of 6 · 9 sets left · about 18 min". */
    fun full(state: WorkoutProgressState): String = buildString {
        val p = state.progress
        append("Exercise ${p.exerciseNumber} of ${p.exerciseCount} · ${setsLeft(p.setsLeft)}")
        state.minutesLeft?.let { append(" · about ${minutes(it)}") }
    }

    fun setsLeft(n: Int) = if (n == 1) "1 set left" else "$n sets left"

    fun minutes(m: Int) = when {
        m < 1 -> "1 min"
        m < 60 -> "$m min"
        else -> "${m / 60} h ${(m % 60).toString().padStart(2, '0')}"
    }
}

/** Tappable one-line summary; opens [UpNextSheet]. */
@Composable
fun WorkoutProgressLine(
    state: WorkoutProgressState,
    compact: Boolean,
    weightUnit: WeightUnit,
    kgToDisplay: (Float, WeightUnit) -> Float,
    modifier: Modifier = Modifier,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val text = if (compact) WorkoutProgressText.compact(state) else WorkoutProgressText.full(state)
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = if (compact) 40.dp else 48.dp)
            .clickable(role = Role.Button, onClickLabel = "Show what's left") { open = true }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Icon(
            Icons.Default.ExpandLess,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
    }
    if (open) {
        UpNextSheet(state = state, weightUnit = weightUnit, kgToDisplay = kgToDisplay, onDismiss = { open = false })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpNextSheet(
    state: WorkoutProgressState,
    weightUnit: WeightUnit,
    kgToDisplay: (Float, WeightUnit) -> Float,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).navigationBarsPadding()) {
            Text(
                "What's left",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                WorkoutProgressText.full(state),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            LazyColumn {
                itemsIndexed(state.progress.upcoming, key = { _, item -> item.routineIndex }) { position, item ->
                    if (position > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Row(
                        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .background(
                                    if (item.isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                    CircleShape,
                                ),
                        )
                        Column(Modifier.weight(1f)) {
                            val name = item.exercise.exercise.displayName.takeIf { it.isNotBlank() } ?: item.exercise.exercise.name
                            Text(
                                name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (item.isCurrent) FontWeight.Bold else FontWeight.Medium,
                            )
                            val detail = listOfNotNull(
                                if (item.isCurrent) "Now" else null,
                                item.supersetName?.let { "Superset $it" },
                                routineExerciseDetailText(item.exercise, weightUnit, kgToDisplay),
                            ).joinToString(" · ")
                            Text(
                                detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            WorkoutProgressText.setsLeft(item.setsLeft),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (item.isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
