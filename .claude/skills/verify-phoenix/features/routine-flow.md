# Routine flow and back

Starting a routine opens its overview (an exercise carousel with `START EXERCISE`), then Set Ready for the chosen exercise. Back from Set Ready returns to the overview with progress kept; back on the overview asks `Exit Routine?` before leaving. On iOS the same back arrives as the edge swipe.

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

Set Ready needs a connected trainer, which the emulator lacks. Render the production `NavGraph` the way `RoutineCompleteFullShellNavigationTest` does (same Koin module and `RoutineCompleteRuntimeFixture`), then:

- **Precondition.** `fakeBleRepository.simulateConnect("Vee_Test")`, `viewModel.enterRoutineOverview(routine)`, wait for `RoutineFlowState.Overview`, navigate to `daily_routines` → `routine_overview`.
- **Set Ready.** Click `START EXERCISE`; the route is `set_ready`.
- **Back.** Run `rule.activity.onBackPressedDispatcher.onBackPressed()` inside `rule.runOnIdle`. The route is `routine_overview` and the overview shows the first exercise and `START EXERCISE`.

## Add a set

Run `./gradlew -Pskip.supabase.check=true :shared:testAndroidHostTest --tests '*UxSetReadySetPickerTest*' --tests '*DWSMRoutineFlowTest.adding*' --tests '*RestoredRuntimeTimerTest*'`.

- On Set Ready, tap `Add set` beside `Set 1 of 1`. The counter reads `Set 1 of 2`. Tap `Next` to reach the extra set. The saved routine still has one set.
- On an Echo set, change the eccentric load from 100% to 50% and tap `Add set`. The extra set keeps 50%. Resume during rest before and after it runs and check that the next set is correct.
- Finish the press and the first curl. From the second curl, tap `Previous` twice, then `Add set`. Finish the extra press. The workout records both presses and returns to the second curl.
- Screenshots land in `shared/build/reports/ux-fix/add-set-*.png`.

## Gotchas

- `START EXERCISE` on a cable exercise starts a trainer scan on the emulator. It never connects; press `Back` to leave.
- `Back` and system back on the overview both open the exit prompt; neither pops directly.
- On iOS, back is the edge swipe that Compose Navigation turns into a pop; Android back does not exercise that path.
