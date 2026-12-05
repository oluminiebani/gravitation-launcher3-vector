# Gravitation (Launcher3 / Vector)

LSPosed/Vector module that adds shake-triggered "gravity" physics to the **crDroid 12 (AOSP 16, Android 16)** stock `Launcher3`.

## What it does
- **1st shake**: enables gravity mode on the Launcher3 workspace.
- **2nd shake**: disables gravity mode and smoothly returns all moved elements to their original positions, rotations and scales.
- While gravity is active, items "fall" in the direction the phone is tilted (screen X/Y, rotation-aware).
- A lightweight 2D physics loop (`Choreographer`) applies velocity, friction and edge bounces so items don't disappear off-screen.

### Affected elements
The hook discovers and animates these view groups/items (by class name + view-tree scan, so it stays compatible across AOSP/Launcher3/crDroid variants):
- Workspace app icons & folders (`Workspace` / `CellLayout` pages, `BubbleTextView`, folder icons)
- Home-screen widgets (`AppWidgetHostView` / `LauncherAppWidgetHostView`)
- Dock / Hotseat (`Hotseat` children)
- "At a Glance / top block" / QSB container (`QsbContainerView`, `QsbWidgetHostView`, and other top workspace containers)

## Requirements
- crDroid 12 (Android 16 / AOSP 16)
- Root: **KernelSU Next** (KSU Next)
- Hook framework: **Vector** (LSPosed-compatible Zygisk module, Xposed API 82)

## Build (GitHub Actions)
This repo ships a workflow that builds the APK on GitHub Actions (no local Android SDK required).
- Push to `main` or run the workflow manually (`workflow_dispatch`).
- Download the `gravitation-debug-apk` artifact from the successful run.

## Install & activate (Vector + KSU Next)
1. Install the built APK on the device.
2. Open **Vector** manager.
3. Enable the **Gravitation** module.
4. In module scope, enable **`com.android.launcher3`** (and any crDroid Launcher3 variant if present).
5. Reboot the device (or force-stop Launcher3) so Vector loads the module.

## How to test
1. Go to the Launcher3 home screen.
2. Shake the phone once → icons/widgets/dock/top block start falling in the tilt direction.
3. Tilt the phone → items roll toward the lower side.
4. Shake again → items smoothly animate back to their original places.
5. Lock/unlock or leave the launcher → sensors/animators are released (no battery drain).

## Safety / compatibility notes
- Every hook is wrapped in `try/catch`; failures are logged (`XposedBridge.log`) and never crash Launcher3.
- View discovery is defensive: missing/renamed classes are skipped.
- Original view transforms are captured once per activation cycle and restored exactly on deactivation.
- Shake detector uses magnitude threshold + gravity-aware axis filtering + cooldown (800 ms) to avoid accidental toggles.

## Structure
- `app/src/main/java/com/gravitation/launcher/GravitationHook.java` — Xposed entry point, Launcher lifecycle hooks, view discovery.
- `app/src/main/java/com/gravitation/launcher/ShakeDetector.java` — sensor-based shake toggle with debounce/cooldown.
- `app/src/main/java/com/gravitation/launcher/GravityEngine.java` — physics loop, bounds, restore animation, resource cleanup.
- `app/src/main/java/com/gravitation/launcher/ViewState.java` — captured original transform state.
