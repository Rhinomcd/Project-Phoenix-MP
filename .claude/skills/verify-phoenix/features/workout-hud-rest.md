# Workout HUD and rest

During a set the HUD shows the exercise, `Set X / Y`, the set type, the rep counter (warm-up `n / 3`, then working reps against the target) and the load gauge. Between sets the rest screen counts down and shows what's next: the next exercise, its mode, and its remaining sets as reps × sets (`Next: 8 × 2`).

## Sub-features

- `hud-warmup` shows `WARMUP n / 3` and, under it, the working set's target (`Then 10 working reps`, `Then AMRAP`, or `Then a 45s working set` for a timed cable set). During a variable warm-up set it reads the routine's working target, not the warm-up set's reps.
- `hud-working` shows the working counter and `n / target`.
- `rest-up-next` shows the next exercise and `Next: <reps × sets>`; differing targets read `10, 8 × 2`. A rest restored after the app was killed shows the plan, not the finished set's reps.
- `rest-controls` shows `+30s`, `Pause`, `Reset`, `Skip Rest`, `End Workout`.

## How to get to it (user POV)

- Start a cable set from Set Ready with a trainer connected. The rest screen follows each set while sets remain.

## Driving it with the shell harness

No trainer on the emulator, so these run as host tests that render the production `WorkoutTab`:

- **Warm-up.** `UxWorkoutHudTest.warmupShowsTheWorkingTargetUnderTheWarmupCount`: text `1 / 3` and `Then 12 working reps`; switching to AMRAP shows `Then AMRAP`.
- **Warm-up set and timed.** `UxWorkoutHudTest.aVariableWarmupSetShowsTheWorkingTargetNotItsOwnReps` (`Then 12 working reps` while the command holds the warm-up's 5) and `aTimedCableWarmupShowsTheDurationNotReps` (`Then a 45s working set`).
- **Restored rest.** `UxWorkoutHudTest.aRestoredRestShowsThePlannedNextSetsUntilTheUserEditsOne` and `RestoredRuntimeTimerTest` (`a restored rest keeps the finished set's command…`): `12, 8, 8` after set 1 reads `Next: 8 × 2`, and `Next: 10, 8` once the user edits reps.
- **Rest.** `UxWorkoutHudTest.restUpNextShowsTheNextExerciseAsRepsTimesSetsLeft`: `WorkoutState.Resting(nextExerciseIndex = 1, currentSet = 0)` over a routine whose second exercise has `setReps = [8, 8]` shows `Next: 8 × 2`.
- **Fit.** `UxWorkoutHudTest.smallPortrait|portrait|landscape|largeLandscape` render every HUD scenario at several text scales and fail on any clipped or overlapping text.
- **Run.** `./gradlew -Pskip.supabase.check=true :shared:testAndroidHostTest --tests '*UxWorkoutHudTest*'`. PNGs: `shared/build/reports/ux-fix/hud-*.png`, `rest-up-next-*.png`.

## Gotchas

- `WorkoutState.Resting.currentSet` is the 0-based index of the next set, not the one just finished.
- The rest screen's reps slider edits the next set only; `Next:` reflects that edit in its first set. `Next:` trusts `workoutParameters.reps` only while `nextSetUsesEditedParameters` is set, because a restored rest leaves the finished set's command there.
- Echo sets still carry a rep target; only Just Lift has none.
