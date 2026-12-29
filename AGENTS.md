# AGENTS.md — HyperPill (Xposed / LSPosed Module for HyperOS)

This file defines the workspace map, hard technical invariants, and verification rules for coding agents (Codex, Claude Code, etc.) working on **HyperPill**. Read this before making any changes.

## 1. Project & Environment
- **Repository Root:** `F:\Coloros-notification-mod\HyperPill`
- **Target Process:** `com.android.systemui` (HyperOS / Android 14–16, Xposed/LSPosed hook)
- **Primary Test Device:** Xiaomi 14 (`houji`, `1200x2670`, `density = 3.0`, `120Hz`, optical low-position UDFPS)
- **ADB Binary:** `C:\Android\platform-tools\adb.exe`
- **Read-Only Reference Directories (NEVER MODIFY):**
  - `..\refs\` — Decompiled HyperOS `SystemUI` sources
  - `..\refs_coloros17\COLOROS17_ANIMATION_SPEC.md` — Extracted ColorOS 17 spring physics & animation spec

## 2. Critical Device & LSPosed Safety Rules
- **NEVER kill `com.android.systemui` repeatedly** (e.g., multiple `pkill -f com.android.systemui` calls in a short window). LSPosed treats rapid SystemUI restarts as a crash loop and enters **safe mode**, disabling all modules.
- **Prefer `adb reboot`** after `adb install -r` for clean cold-start verification. Always ask the user before rebooting or touching a connected device unless explicitly authorized.
- **Offline Mode:** If the user states the phone is busy or requests an offline build, do **not** run any `adb` commands.
- **Verify Module Load:** "0 errors in logcat" is meaningless unless the log explicitly contains `All HyperPill v<version> event-driven hooks installed successfully` from the new `com.android.systemui` PID.

## 3. Core Architecture & Non-Negotiable Invariants

### A. State Machine & Notification Extraction (v2.0.10 Foundation)
- Preserve the unidirectional L0→L5 state graph in `PillState.kt`.
- Do not break `FocusNotificationExtractor.kt` (including AOD chronometer cache), `AppNotificationExtractor.kt`, `CollapseCardMemory.kt` (Auto-Promote for newly arriving priority messages), `UnlockReleaseGate.kt` (deferred `NUMBER -> STACK` release on unlock), `ccClosedKeepStack`, `restoreMediaViewTree`, or the `syntheticSwipeCollapseActive` fallback.
- The bottom silent-notification shelf (wrench icon with count badge, no text) is native HyperOS UI—do not treat it as a HyperPill bug.

### B. Multi-Device Placement & UDFPS Safety
- **Never hardcode Xiaomi 14 coordinates** (`2224f`, `2230f`, `1200px`, `Rect(491, 2282, 709, 2500)`) in UI or animation logic. Always resolve dynamic screen metrics, pill bounds, and `safeFodExclusionRect` through `PillPlacementResolver` + `FodSensorLocator` (which reads `MiuiGxzwUtils.getFodPosition(Context)` with 5-tier fallback and filters MIUI's dummy `(453, 1640)` rect).
- **100% Auto-Detect Placement:** Choose `ABOVE_FOD`, `BELOW_FOD`, or no-FOD automatically based on available clearance above the bottom charging indication text (`KeyguardIndicationTextView`) and between lockscreen shortcuts.
- **UDFPS Touch Yield:** Any overlay (including `ImmersiveMediaOverlayView`) and gesture handler must return `false` on `ACTION_DOWN` inside `safeFodExclusionRect` so fingerprint unlock always works.

### C. 120Hz Physics, Rendering & Battery Discipline
- **Spring Engine (`ColorOsSpring.kt`):** Pure Kotlin, zero `androidx.dynamicanimation` or Android `Looper` dependency so JVM unit tests run cleanly. Formula: `stiffness = (2π / response)²`, `dampingRatio = 1 - bounce`.
- **Single Animation Loop:** Drive active springs in a single `postOnAnimation` loop. **Stop the loop completely** when all springs `isSettled`, when resting in Full AOD, or on detach.
- **Forbidden GPU/UI Operations:**
  - **NEVER** attach `RenderEffect.createBlurEffect` to `NSSL` rows or `MiuiMediaHeaderView` (conflicts with HyperOS `BackgroundBlurDrawable`).
  - **NEVER** call `View.draw(Canvas)` to snapshot notification cards during transitions.
  - **NEVER** mutate `setBackgroundBlurRadius(...)` per-frame at 120Hz (toggle cleanly once per phase transition).
  - **NEVER** allocate shaders, gradients, `Paint`, `Rect`, or run `Palette` inside `onDraw()` or 120Hz tick loops.
  - **Freeze AGSL `RuntimeShader` time** immediately when Immersive Media is hidden, screen is off, or in AOD.
- **No `startDelay` Stagger:** Use ColorOS 17 linear interpolation of `(bounce, response)` per card (`sinkingCardSpec`) so mid-flight reversals stay continuous without phase lag.

### D. Touch & Gesture Separation
- Hit-test `HyperPillView` strictly against the visible capsule bounds (no invisible side hit-zones).
- Preserve `StackCollapseGesture.kt` rules (horizontal/diagonal drags on the media seekbar belong to seeking; clear vertical downward swipes collapse the stack).
- Preserve Media Pill touch zones: left artwork taps open Immersive Media, center body taps expand Stack, right button toggles Play/Pause.

## 4. Build, Testing & Git Workflow
- **Mandatory Build & Test Command:**
  ```powershell
  .\gradlew.bat testDebugUnitTest assembleDebug
  ```
- **Regression Testing Rule:** Never weaken or edit existing unit tests just to make a build pass. For every confirmed bug, write a regression test that fails before the fix and passes after.
- **Version Bumps:** Whenever changing version, keep `versionCode` and `versionName` synchronized across:
  1. `app/build.gradle.kts`
  2. `app/src/main/java/io/github/hyperpill/hook/HyperPillCoordinator.kt`
  3. `app/src/main/java/io/github/hyperpill/ui/MainActivity.kt`
- **Clean Working Tree:** Never commit `.log` files, `hs_err_pid*.log`, or temporary APKs. Keep backups outside `HyperPill/` (e.g., `..\backups\`).
- **Reporting Standard:** After completing a task, report:
  1. Verified root cause (distinguish `CONFIRMED` vs. `SUSPECTED`).
  2. `git diff --stat` and unit test pass count (with 0 new warnings).
  3. Explicit verification limits (anything not yet tested on physical hardware).