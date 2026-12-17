
## Mandatory Verification Gates (Do NOT Skip)

A task is **NOT** complete just because `./gradlew testDebugUnitTest` passes. Before reporting success on any bug fix or feature, you MUST pass all applicable gates below:

### 1. Competing Caller Audit (UI, Timers, Focus & State Bugs)
- Never fix a state or visibility bug in a single class in isolation.
- Before finalizing any change to timers, drawers, focus reclaim, or Now Playing visibility, grep the entire codebase for every caller that hides, clears, dismisses, or resets that view or state (e.g., `hideNowPlaying`, `clearStoppedMedia`, `IdleReclaimCoordinator`).
- Verify every competing caller respects the new state, and add a unit test covering the interaction.

### 2. Real-Payload Fixtures (Network Scrapers & Parsers)
- Never guess regex or JSON paths against assumed external payloads (e.g., `GooglePhotosSource`, `batchexecute`, Sonos XML).
- When fixing a parsing or pagination bug, first capture a sanitized snippet of the **actual** failing response into a unit test fixture, confirm the test fails against it, and only then implement the fix.

### 3. Live Device ADB & Logcat Smoke Check
- When a Meta Portal Go is connected over ADB (check `adb devices`, e.g. `2C21BR1C7Q056Y`), any change touching network scrapers, media receivers (`SendspinManager`, `SonosMonitor`), or UI timers MUST be verified on hardware:
  1. Build and install: `./gradlew assembleDebug && ./adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk`
  2. Clear and tail `logcat` while triggering the changed path: `./adb -s <serial> logcat -v time | grep -iE "PortalFrame|Sendspin|batchexecute|HTTP [45][0-9]{2}"`
  3. Confirm zero unexpected `W PortalFrame`, `E PortalFrame`, or `HTTP 4xx/5xx` errors before reporting done.
