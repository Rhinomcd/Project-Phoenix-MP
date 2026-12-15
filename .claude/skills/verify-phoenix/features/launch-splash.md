# Launch and splash

Until the EULA is accepted, every launch opens on it. After that, a cold start shows the splash (the app's rhino mark over "PROJECT PHOENIX") for about two seconds, then Home with its four workout entries.

## Sub-features

- `first-run-eula` gates the app until the user scrolls the agreement to its end, ticks the age box and accepts.
- `splash-mark` shows the app icon art, rounded, over the dark background.
- `splash-home` hands off to Home without a blank frame.

## How to get to it (user POV)

- Launch the app from the launcher, or relaunch it after it was killed.

## Driving it with agent-device

Preconditions:

- The debug APK under test is installed.

### First run EULA

A fresh install, or an app whose data was cleared, shows `End User License Agreement (EULA), Safety Disclaimer, and Assumption of Risk` instead of the splash, and `doctor.sh` fails until it is accepted. The shared `ObeliskMiner` app has already accepted it; never clear its data to get here.

1. `$AD scroll bottom --settle` inside the agreement until `— End of Agreement —` is visible. The button reads `SCROLL TO BOTTOM TO CONTINUE`, then `CONFIRM AGE TO CONTINUE`.
2. Press the checkbox row `I certify that I am at least 18 years of age.`. The button reads `I ACCEPT`.
3. Press `I ACCEPT`. The splash runs, then Home. The acceptance persists across relaunches and reinstalls over the existing app.

### Launch

- **Cold start.** Run `$AD open com.devil.phoenixproject.debug --relaunch` and immediately `$AD screenshot /tmp/verify-phoenix/<run>/01-splash.png`. The screenshot shows the splash mark and "PROJECT PHOENIX".
- **Home.** Wait two seconds and run `$AD snapshot -i`. It lists `Open Single Exercise workout`, `Open Routines`, `Open Training Cycles`, `Open Just Lift`.

## Gotchas

- The splash animates in. A screenshot taken in the first ~300 ms can show the mark faded; take a second one if the first is blank.
- Android 12+ shows the system splash (launcher icon) before the Compose splash. Don't mistake one for the other.
