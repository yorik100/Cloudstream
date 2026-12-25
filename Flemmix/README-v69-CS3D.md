# Flemmix v69 - CS3D remote browser and shared diagnostics

Based on v68. The video resolvers, host names, VF/VOSTFR and source callbacks have not been changed.

## Why the old options panel showed no request

On Windows CS3D, `ExtensionWorker` executes `loadLinks()` in an isolated worker process. `Isolation.openSettings()` calls `PluginManager.settingsOnlyInstance()`, creating a different copy of the plugin. The `FlemmixProvider.playbackReport` property in the options copy was therefore never the active playback report. The initial text did not prove that `loadLinks()` had not run.

v69 persists a bounded, aggregate report into the process's `files` directory. When the CS3D options panel opens, it looks for the local report and the worker report under `<appdata>/isolation/worker/files/` and displays the newest. The "Copier le diagnostic" action reads that report afresh. Only progress/status text is persisted; URLs in the report are masked. The new report is updated as the playback phase changes. If reading the worker file is unavailable, the panel explicitly states that a report cannot be read.

## Remote WebView issue

On CS3D a WebView hosted by the application can exist even if the worker's surrogate Android View has no parent or measured dimensions. The old fiche collector and scrolling keeper required both. v69 accepts the remote browser in that case, uses the JS browser viewport and pixel ratio for the neutral native mouse tap, and preserves the original parent/size checks on Android.

The native extraction logic and source naming are unchanged. This does not claim that every possible Flemmix anti-bot/browser issue is solved. On CS3D if the site fails, the new diagnostics should show the exact last stage.

## Local verification

- Isolated Kotlin compilation of the new bridge and diagnostic classes using Android API substitutes.
- Executable simulated separate worker/app filesystem test for diagnostics.
- Static check of attachment and viewport fallbacks in the fiche and scroll keeper.
- ZIP integrity.

Not a full Gradle build or a real CS3D playback test.
