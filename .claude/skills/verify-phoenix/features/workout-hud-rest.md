# Workout HUD and rest

During a set the HUD shows the exercise, `Set X / Y`, the set type, the rep counter (warm-up `n / 3`, then working reps against the target) and the load gauge. Between sets the rest screen counts down and shows what's next: the next exercise, its mode, and its remaining sets as reps × sets (`Next: 8 × 2`).

## Sub-features

- `hud-warmup` shows `WARMUP n / 3` and, under it, the working set's target (`Then 10 working reps`, `Then AMRAP`, or `Then a 45s working set` for a timed cable set). Custom warmups keep the working target you chose on Set Ready.
- `hud-add-set` queues another working set on this exercise for the current workout. In landscape, use the plus icon beside the set count.
- `hud-working` shows the working counter and `n / target`.
- `rest-up-next` shows the next exercise and `Next: <reps × sets>`; differing targets read `10, 8 × 2`. After a restart, the phone and watch show the planned next set. A drop-set offer or retry replaces the normal preview on the phone.
- `rest-repeat` queues the last working set during a live routine rest. Skip Rest or let the timer finish to review the settings on Set Ready. Start the repeat there. Both attempts stay in history.
- `rest-controls` shows `+30s`, `Pause`, `Reset`, `Skip Rest`, `End Workout`.

## How to get to it (user POV)

- Start a cable set from Set Ready with a trainer connected. The rest screen follows each set while sets remain.

## Driving it with the shell harness

Run these host tests against the production workout screens with a simulated trainer.

- `UxSetReadySetPickerTest.repeatLastSetDuringRestQueuesSquatBeforeBench` taps Repeat last set while bench is up next. Compare `rest-repeat-before.png`, `rest-repeat-queued.png` and `rest-repeat-ready.png`. Skip Rest opens squat set 3 of 3, labeled “Repeat of set 2”, with no trainer command. After a restart on Set Ready, the queued repeat resumes at zero seconds. Tap Skip Rest to review it again. Tap the right arrow on Set Ready to skip the repeat.
- `RestoredRuntimeTimerTest` covers timer expiry, paused rest, two restarts on Set Ready, skipping a repeat, a session-only counterweight and both attempts in history. `WorkoutProgressCalculatorTest` checks the repeated target and uneven supersets. `SqlDelightActiveWorkoutRuntimeRepositoryTest` checks compatibility with older saves.
- `UxSetReadySetPickerTest.addSetDuringCalibrationKeepsTheCurrentSetRunning` taps Add set during Echo calibration. Compare `live-set-before.png` and `live-set-after.png`. The counter changes from Set 1 / 1 to Set 1 / 2 and the remaining count increases by one. The warmup stays at 0 / 3 with 10 working reps to follow. The button disables as soon as completion claims the set. `RestoredRuntimeTimerTest` edits 25 kg to 20 kg on Set Ready, queues a set during a custom warmup and checks both working loads across a restart during rest.
- `UxBodyweightOfflineWorkoutTabTest.trainerRestart*` drives the workout screen and connection alert. Disconnect during calibration and tap **Reconnect to request release**, then **Remind me later** during the scan. **STOP** must still offer **End Workout** offline. A release must reach only the original trainer, even if a different trainer appears first. Review the warning, confirm the handles are at rest and use **STOP** → **Stop Set** to return to Set Ready. During rest, **Reconnect** preserves the timer without starting a set.
- `UxWorkoutHudTest` checks that `1 / 3` warmup reps appear with `Then 12 working reps`. It covers a five-rep custom warmup, AMRAP and a 45-second timed set. The layout tests check text at multiple sizes in portrait and landscape.
- `WarmupProgressionTest` changes 8 to 10 on Set Ready and checks both warmups and the working set. `DWSMRoutineFlowTest` edits the reps during rest before the same lift changes mode. Skip Rest must open Set Ready with the edit.
- On iOS, run `./gradlew -Pskip.supabase.check=true :shared:iosSimulatorArm64Test --tests '*RestRetryPreviewTest*'`. After restoring a failed final set, check that the retry offer appears without “Workout Complete”.
- `restUpNextShowsTheNextExerciseAsRepsTimesSetsLeft` checks that two sets of eight show `Next: 8 × 2`.
- `restoredRestPreviewsThePlanAndLiveRestAllowsEdits` and `RestoredRuntimeTimerTest` cover a 12, 8, 8 exercise. After recovery, the first rest shows `Next: 8 × 2`. Skip Rest opens Set Ready at 8 reps. Change the slider to 10 during a live rest and check for `Next: 10, 8`.
- `RestoredRuntimeTimerTest` also restarts after changing 8 reps to 10 before a custom warmup. Check that rest resumes and the second set still calls for 8. After a 20% drop from 25 kg per cable, the watch preview and Set Ready both show 20 kg per cable.
- `UxWorkoutProgressTest` checks the progress line after set two of three. The rest header reads `Exercise 4 of 6` over `7 sets left`, then `Exercise 5 of 6` over `6 sets left` on the next exercise. Inspect `rest-progress-393x852.png` for the header and `workout-list-402x874.png` for the list.
- `UxBetweenSetsLayoutTest` checks the pause controls and the cable and bodyweight controls for the upcoming exercise.

```sh
./gradlew -Pskip.supabase.check=true :shared:testAndroidHostTest \
  --tests '*UxSetReadySetPickerTest*' --tests '*UxWorkoutHudTest*' --tests '*UxWorkoutProgressTest.rest*' \
  --tests '*UxBetweenSetsLayoutTest*' --tests '*RestoredRuntimeTimerTest*' --tests '*UxBodyweightOfflineWorkoutTabTest*' \
  --tests '*WorkoutProgressCalculatorTest*' --tests '*SqlDelightActiveWorkoutRuntimeRepositoryTest*'
```

Inspect the `hud-*.png` and `rest-*.png` captures in `shared/build/reports/ux-fix/`.

## Gotchas

- `WorkoutState.Resting.currentSet` is the 0-based index of the next set, not the one just finished.
- A restored rest shows a preview. Make changes on Set Ready after Skip Rest. Changing the saved command during recovery would invalidate the resume state.
- Echo sets still carry a rep target; only Just Lift has none.
