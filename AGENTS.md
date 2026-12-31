# AGENTS.md

Guidance for AI assistants (and humans) working in this repo.

## What this is

**Frame** (repo: PortalFrame, app id `com.portalhacks.frame`) — an Android slideshow /
screensaver for the **Meta Portal Go** (Android 10 / API 29) that shows Google Photos and iCloud
shared albums. App is 100% Kotlin — Jetpack Compose for the settings screen, Android Views for the
slideshow/scanner. There is no backend.

## Build & run

```bash
./gradlew assembleDebug      # -> app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

- Requires **JDK 17–21** (a newer/GraalVM JDK can fail AGP's `JdkImageTransform`; set `JAVA_HOME`)
  and an Android SDK (`ANDROID_SDK_ROOT`, or `local.properties` with
  `sdk.dir=` — git-ignored, never commit it).
- Versions are pinned in `app/build.gradle.kts` (compileSdk 36, minSdk 28, targetSdk 29).
- Set/clear the album for testing without rebuilding:
  ```bash
  adb shell am broadcast -n com.portalhacks.frame/.ConfigReceiver --es url "https://photos.app.goo.gl/XXXX"
  adb shell am broadcast -n com.portalhacks.frame/.ConfigReceiver --es url ""   # clear
  ```
- See README for the screensaver-install commands.

> `build.sh` is a **legacy** dependency-free pipeline (Java only). It predates the Compose
> migration and will NOT build the current app. Use Gradle.

## Architecture

- **`FrameDreamService`** — the registered screensaver; a thin trampoline that launches
  `SlideshowComposeActivity` and finishes. (Portal's ambient manager kills interactive in-dream
  windows, so the slideshow runs as a normal foreground Activity instead — see the README
  "trampoline" note.)
- **`SlideshowComposeActivity` + `SlideshowController`** (Kotlin) — the actual full-screen
  slideshow and the dream target. The Activity is Compose (`setContent`) and hosts the
  view-based `SlideshowController` via `AndroidView` (the controller's crossfade / Ken Burns
  `ValueAnimator` / `Canvas` shimmer are imperative custom animation, best kept as Views); the
  Activity owns the album fetch/cache/refresh + night-dimming logic. Features: crossfade,
  clock/weather overlay, captions, Ken Burns, face-aware framing, ambient color, auto-enhance,
  night dimming, smart shuffle, On This Day, portrait pairing.
- **`SettingsActivity`** (Kotlin/Compose) — the home-icon ("Frame") setup/settings screen. Hands
  off to `PhotosActivity` for the camera scanner / manual link entry.
- **`PhotosActivity`** (Kotlin, Android Views) — camera QR scanner + manual entry (ZXing, vendored jar).
- **`PhotoProvider` / `PhotoSources`** — provider abstraction + registry. `PhotoSources.matches(url)`
  / `fetch(url)` route a link to the right provider and return a shared `Album` (title + slides).
  Add a new provider by implementing `PhotoProvider` and listing it in `PhotoSources`.
- **`GooglePhotosSource`** — provider that scrapes the public shared-album page (the Library API is gone).
- **`ApplePhotosSource`** — provider for public iCloud Shared Albums via Apple's `sharedstreams`
  web API (`webstream` → `webasseturls`, handling the 330 partition redirect).
- **`ImageLoader`** — background decode + disk/memory image cache.
- **`AlbumCache`** — shared persistence of the fetched photo list + title in `SharedPreferences`,
  used by both the slideshow and the settings preview.
- **`ConfigReceiver`** — `SharedPreferences` keys + the exported ADB config receiver.
- **`Ui` (Views) / `Theme.kt` (Compose)** — the shared Portal dark palette + Inter typography.

## Conventions & gotchas

- All Kotlin — no Java. Match surrounding style: idiomatic Kotlin + Android Views for the
  view-based pieces, idiomatic Compose for new UI. Keep the Portal palette (`Ui` / `PortalColors`).
- **Networking is HTTPS-only** and size-capped; album fetch and image download reject non-HTTPS
  URLs (`network_security_config.xml`). Don't loosen this. See `SECURITY.md`.
- The scraper regexes in `GooglePhotosSource` are intentionally tight and anchored to
  `lh3.googleusercontent.com`; it's unofficial and must fail closed (fall back to bundled samples).
- `ConfigReceiver` is exported (for ADB) but validates the album URL — keep that validation.
- Do **not** commit secrets, `local.properties`, keystores, or build output (see `.gitignore`).
- The codebase is fully Kotlin and every Activity is Compose (`setContent`). `SettingsActivity`
  is native Compose; `SlideshowComposeActivity` (the live dream target) is Compose hosting the
  imperative `SlideshowController` View stack via `AndroidView`, and `PhotosActivity` (scanner)
  is still a view-based screen. `SlideshowController`/`Ui` remain Android Views by design (custom
  animation / canvas drawing); that's the intended end state, not a pending migration.

## Testing & Definition of Done

Running `./gradlew testDebugUnitTest` and seeing existing tests pass is **not** sufficient. No feature, refactor, or bug fix is complete until new tests cover the changed behavior and its edge cases.

### 1. Required Test Layers (`app/test/`)
- **Pure-JVM unit tests:** Required for all state machines, parsers, filters, crypto, and formatting logic (e.g., `DisplayMode` schedules, `fresh_mix`, `SnoozedPhotosStore`, `PhotoPairMatcher`, `ShowcaseCommandParser`, MQTT payloads).
- **Robolectric tests (mandatory for Android glue):** Any change touching an `Activity`, `BroadcastReceiver`, `SharedPreferences` wiring, `View` visibility/z-order, `WebView` overlay, or `MotionEvent` / `GestureDetector` / `ScaleGestureDetector` MUST include a Robolectric test in `app/test/`.

### 2. Required Edge-Case Matrix
Before writing code, identify and test all applicable paths—not just the happy path:
- **Initiation paths:** Local on-device action **and** external/remote triggers (phone-initiated playback, MQTT command, `AlbumServer` HTTP API, or `CloudRelayPoller`).
- **State cleanup & stale state:** Switching playback sources, closing overlays early, cancelling pending runnables/animations, and resetting temporary overrides (e.g., `lastLaunchedMusicId`, keep-open timer, manual `DisplayMode` overrides).
- **Gesture coexistence:** Verify new touch handlers do not break existing gestures:
  - Global 2-finger kill/memory-clean gesture
  - Slideshow left/right 1-click photo navigation
  - Clock 1-finger long-press drag, 2-finger pinch-resize, `KEY_LOCK_CLOCK_POSITION`, and single-tap `DisplayMode` toggle
- **Parent/elderly safety & offline resilience:** Confirm zero permanent UI clutter on Photo mode, 7:00 AM auto-recovery back to `PHOTOS`, and safe fallbacks when Wi-Fi, GitHub, or Home Assistant is unreachable.

### 3. Single Entry-Point & Regression-First Rules
- **No duplicated multi-step wiring:** Shared flows (such as adding + enabling an album and broadcasting `ACTION_RELOAD_SETTINGS`) must go through one helper used by `PhotosActivity`, `AlbumServer`, `CloudRelayPoller`, and `SettingsActivity`.
- **Regression-first bug fixes:** Whenever a bug is reported from device testing, write a failing unit or Robolectric test that reproduces the bug *first*, then implement the fix so the test turns green.
- **Shared-Component Blast-Radius Audit:** Before modifying any shared view, container, or helper (e.g., `DraggableWidgetContainer`, `SlideshowController` helpers, `KeepOpenTimerState`), search `app/src/` for all callers/instances and state in the response how each sibling caller is protected from unintended side effects.
- **Positive + Negative Regression Rule:** Any behavioral change to a shared component MUST include both a positive Robolectric test (the target widget gains the behavior) and a negative Robolectric test (sibling widgets using the same component do NOT gain the behavior).

### 4. Definition of Done (Pre-Finish Checklist)
Before declaring any task complete:
1. Run `./gradlew testDebugUnitTest` (and `lintDebug` when touching Android resources/manifests) and verify a clean pass. (`.githooks/pre-push` runs `./gradlew testDebugUnitTest` automatically on `git push`; activate on a fresh clone with `git config core.hooksPath .githooks`.)
2. Confirm no ignored binaries (`*.apk`, `provisioning/platform-tools/`) or stray files are staged.
3. In the final summary, explicitly list:
   - New or updated test files and test method names.
   - The specific edge cases and cleanup paths verified by those tests.
   - Anything that still requires a visual/hardware sanity check on the Meta Portal Go (e.g., animation smoothness, contrast, or live Sonos/MA network behavior).

### 4a. Pre-Gradle Requirement Checklist
Before running any Gradle build, test, or lint command, explicitly list each numbered requirement from the user's prompt alongside the exact file(s) edited to satisfy it. Do not invoke Gradle until every requirement is accounted for.

### 4b. UI Visual Verification (1280×800 Portal Go)
Whenever modifying any Compose UI (`ClockFaces.kt`, `SlideshowComposeActivity.kt`, `ClockSettingsCard.kt`, `SettingsActivity.kt`):
1. Run `./gradlew :app:recordRoborazziDebug` (or `:app:verifyRoborazziDebug` when no visual change is expected).
2. Open and visually inspect the generated PNGs in `app/build/outputs/roborazzi/` (or capture a live screenshot from the Portal Go via `adb exec-out screencap -p > /tmp/portal_check.png`).
3. Confirm no clipped digits, no overlapping text, proper `1280×800` scaling, `mScreenBrightnessOverrideFromWindowManager=-1`, and no unintended battery/HUD overlays **before** reporting completion.

### 5. Media & UI Test Requirements
Whenever modifying media playback, progress bars, seekbars, animations, or modal overlays, tests must exercise real-world state sequences and view properties:
- **Cold-start / unknown duration:** Test `durationMs == 0` transitioning to `durationMs > 0` (asserting seekbar/controls become `View.VISIBLE`).
- **End-of-track boundary:** Test `positionMs >= durationMs` while `isPlaying == true` and on `STOPPED`/`PAUSED` (asserting animations/tickers actually stop on the View).
- **Overlay handoff:** Test triggering playback from a modal (e.g., Music Library / Queue) and verifying the underlying stage updates cleanly once dismissed.
- **Immediate poll triggers:** Any Sonos playback/seek/library command must have a test confirming it triggers an immediate coordinator poll.

## Reliability Invariants & Edge-Case Checklist

Check these invariants whenever touching audio/AirPlay/Sendspin, brightness/display modes, networking/QR URLs, timers/overlays, or diagnostics:

- **Call precedence:** Incoming/active calls (`MODE_RINGTONE`, `MODE_IN_CALL`, `MODE_IN_COMMUNICATION`, or foreground call apps such as WhatsApp/Messenger/Portal Calling) always win. Never seize audio focus, auto-open cover art, or restart overlays on top of an active call.
- **Scoped brightness restoration:** Any temporary window or system brightness override (e.g., Night Clock dimming) must restore cleanly on exit, resume, or mode change, leaving `mScreenBrightnessOverrideFromWindowManager=-1` when inactive.
- **Half-open socket & restart coalescing:** Long-lived receivers (AirPlay/UxPlay `nohold=1`, Sendspin, sockets) must allow stale/half-open connections to be evicted without locking out reconnects (`409 Conflict`), suppress delayed teardown callbacks for evicted sockets, and serialize restarts through a single helper with an in-flight guard, cooldown, and generation cancellation on explicit `stop()`.
- **`null`/loopback URL fallbacks:** URL builders for LAN remotes, QR codes, and redirects must reject `null`, blank, or loopback (`127.0.0.1` / `localhost`) addresses and fall back safely (e.g., cloud remote URL with the current app version—never a hardcoded stale version).
- **Timer idempotency across repeated `show()` calls:** Repeated `show()`, resume, or refresh calls must cancel/replace any pending runnable or animator instead of stacking duplicate timers, leaks, or premature auto-hide/re-init triggers.
- **`DiagLogger` & status telemetry:** Record key state transitions, coalesced/skipped actions, errors, and teardown reasons via `DiagLogger` and expose live status in `/api/status` (with `Cache-Control: no-store` where data is mutable) so device issues can be diagnosed without guessing.
- **Regression tests for failure paths:** Every fix must include unit/Robolectric tests asserting the failure mode itself (concurrent double-tap, cooldown, cancelled pending re-init, invalid/loopback input, call-mode block, stale eviction)—not just the happy path.
- **Final "break-this-diff" review gate:** Before finishing, run the **Mandatory Adversarial Diff Review** below on `git diff` and actively try to break your own change (duplicate toasts, stranded overlays, stale state, race conditions, or source leakage).

## Mandatory Adversarial Diff Review (Before Finishing Any Task)

Before reporting a task as complete, you MUST switch hats from **author** to **skeptical reviewer**, run `git diff`, and actively try to break your own changes against this checklist:

1. **Single Source of Truth (State Sync):**
   - Do two UI surfaces (e.g., Now Playing pill vs. Speakers popover, mini-bar vs. full-screen player) display the same underlying state? If yes, verify they observe the exact same live state model (`StateFlow` / shared observable), never a stale one-time snapshot or separate IP-based lookup.
2. **Lifecycle & Overlay Cleanup:**
   - If you added or modified a Compose overlay, dialog, or popover, verify what happens when the slideshow resumes, the idle screensaver activates, the screen turns off, or `onStop()` runs. No modal may remain stranded on top of photos or the screensaver.
3. **Async & Network Race Conditions:**
   - For any UPnP, HTTP, or WebSocket action (e.g., Sonos grouping, volume, playback), verify: What happens on a rapid double-tap? What happens if a background poll returns stale pre-change data 500ms later? What happens if the target speaker times out? Ensure optimistic UI, in-flight guards, and fallback/revert paths exist.
4. **Context & Source Isolation:**
   - Verify that source-specific lists do not leak unrelated entities (e.g., Sendspin players must not appear in Sonos-only speaker/group lists; `Invisible="1"` Sonos satellites/subs must not appear as groupable rooms).
5. **Test Integrity:**
   - Confirm your new unit/Robolectric tests actually assert the failure modes above—not just the happy path.

**Rule:** If this audit uncovers *any* gap, fix it, add a regression test for it, and re-run `./gradlew testDebugUnitTest` + live device verification before reporting completion. Include a brief **Adversarial Review Findings** line in your final summary stating what you checked and caught (or confirmed clean).

## Release & "Push to Git" Workflow

Whenever the user asks to **"push to git"**, **"push builds"**, or **"release"** changes that should reach Portal devices, do NOT stop at `git push origin main`. Releases in this repo are only built, signed, and published to GitHub Releases when a `v*` tag is pushed (via `.github/workflows/release.yml`).

Follow these steps in order:

1. **Pre-flight & hygiene:**
   - Run `git status` and review modified/untracked files.
   - Leave intentionally untracked scratch files (e.g., `docs/aura-mock.html`) unstaged unless explicitly told to commit them.
   - Confirm tests and lint pass (`./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease`).

2. **Bump version (for app/feature/bugfix releases):**
   - Check the latest tag (`git tag --sort=-v:refname | head -n 5`) and `app/build.gradle.kts`.
   - Bump `versionName` and `versionCode` in `app/build.gradle.kts` following the existing convention (e.g., `1.8.2 (104)` -> `1.8.3 (105)`).

3. **Commit, tag, and push:**
   - Stage only the intended source/test/resource files and `app/build.gradle.kts`.
   - Commit the release/version bump, create the matching `v<versionName>` tag, and push both `main` and the tag:
     ```bash
     git push origin main
     git tag v<versionName>
     git push origin v<versionName>
     ```

4. **Verify GitHub Actions & published artifacts:**
   - Watch the `Release APK` workflow (`.github/workflows/release.yml`) until it completes successfully.
   - Verify the latest `version.json` matches the new `versionName` and `versionCode`:
     ```bash
     curl -sL https://github.com/Tech33/Portal-Frame/releases/latest/download/version.json
     ```
   - Report back the commit SHA, tag, workflow status, and download URLs (`Frame.apk`, `Frame-v<versionName>.apk`, `version.json`).

5. **Exception:**
   - If the user explicitly asks for a docs-only or WIP code push (e.g., "push code only, no release"), skip steps 2 and 4.
