# Routine flow and back

Starting a routine opens its overview (an exercise carousel with `START EXERCISE`), then Set Ready for the chosen exercise. Back from Set Ready keeps your progress and returns to the overview, or opens the workout list when a resumed workout has no overview behind it. Back on the overview asks `Exit Routine?` before leaving. On iOS the same back arrives as the edge swipe.

## Sub-features

- `flow-overview` shows the carousel, Echo level or load controls, `Swap`, `Stop`, `START EXERCISE`.
- `flow-set-ready` opens Set Ready for the exercise shown.
- `flow-back-set-ready` returns to a populated overview, completed exercises still marked.
- `flow-back-overview` shows `Exit Routine?` with `Exit` and `Cancel`; `Exit` returns to Daily Routines.

## How to get to it (user POV)

- Daily Routines → expand a routine → `Start Workout`.

## Driving it with agent-device

Preconditions:

- A routine exists (see [daily-routines](./daily-routines.md)).

- **Overview.** Start the routine. The snapshot lists `Swap`, `Stop`, `START EXERCISE`, `Back`.
- **Exit prompt.** Run `$AD back --settle`. The snapshot lists `Exit` and `Cancel`. Press `Exit`; the routine list returns with every card collapsed.

## Driving it with the shell harness

Set Ready needs a connected trainer, which the emulator lacks, so Set Ready and back from it run in `RoutineSwipeBackNavigationTest`:

- **Precondition.** `RoutineCompleteRuntimeFixture`, `fakeBleRepository.simulateConnect("Vee_Test")`, `viewModel.enterRoutineOverview(routine)`, then render `NavGraph` and navigate to `daily_routines` → `routine_overview`.
- **Set Ready.** Click `START EXERCISE` to reach `set_ready`. Repeat with `Auto-start routine` on. Set Ready opens automatically on launch and stays closed after Back.
- **Back as iOS sends it.** Add a `DirectNavigationEventInput` to `LocalNavigationEventDispatcherOwner.current.navigationEventDispatcher` and call `backCompleted()`. The route is `routine_overview`, the flow state is `Overview`, and the first exercise's name and `START EXERCISE` show.
- **Run.** `./gradlew -Pskip.supabase.check=true :shared:testAndroidHostTest --tests '*RoutineSwipeBackNavigationTest*'`. PNGs: `shared/build/reports/ux-fix/swipe-back-*.png`.

## Move between sets

Run `./gradlew -Pskip.supabase.check=true :shared:testAndroidHostTest --tests '*UxWorkoutNavigationTest*' --tests '*RestoredRuntimeTimerTest*'`.

- During rest, go back. The workout list opens with finished sets ticked. Tap an exercise or a set. Up next changes, the clock keeps running and no trainer command goes out. Skip Rest opens Set Ready on it.
- `Next set` and `Previous set` beside Up next move one set at a time. `Back to plan` and `Undo repeat` restore the routine's own next set.
- `End Workout` is at the bottom of the list and asks once.
- Resume a workout and go back from Set Ready. The list opens and the route stays `set_ready`.
- From set 3, go back to the overview and tap `START EXERCISE`. Set 3 opens again.
- Screenshots land in `shared/build/reports/ux-fix/nav-*.png`. A sheet or dialog is its own window, saved as `*-over1.png`.

## Add a set

Run `./gradlew -Pskip.supabase.check=true :shared:testAndroidHostTest --tests '*UxSetReadySetPickerTest*' --tests '*DWSMRoutineFlowTest.adding*' --tests '*RestoredRuntimeTimerTest*'`.

- On Set Ready, tap `Add set` beside `Set 1 of 1`. The counter reads `Set 1 of 2`. Tap `Next` to reach the extra set. The saved routine still has one set.
- On an Echo set, change the eccentric load from 100% to 50% and tap `Add set`. The extra set keeps 50%. Resume during rest before and after it runs and check that the next set is correct.
- Finish the press and the first curl. From the second curl, tap `Previous` twice, then `Add set`. Finish the extra press. The workout records both presses and returns to the second curl.
- Screenshots land in `shared/build/reports/ux-fix/add-set-*.png`.

## Gotchas

- `START EXERCISE` on a cable exercise starts a trainer scan on the emulator. It never connects; press `Back` to leave.
- `Back` and system back on the overview both open the exit prompt; neither pops directly.
- Android system back (`$AD back`) and the iOS swipe reach the screen through the same handler, but only the shell test sends the navigation-event form iOS uses.
