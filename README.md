# PolyRec feasibility prototype (Phase 1)

Open this folder in Android Studio (Ladybug or newer; Gradle 8.9+ is needed by AGP 8.7.3),
sync, run on a real tablet (Android 11+).

## Test protocol
1. Install and open PolyRec Proto. Do NOT start yet.
2. Join a Google Meet and start screen sharing.
3. Return to PolyRec Proto, tap Start, accept the mic and screen-capture prompts.
4. Switch to a PDF for 2-3 minutes, then stop from the notification or the app.
5. Watch `adb logcat -s PolyRecProto` for "MediaProjection.onStop()".
6. Record per device: did Meet sharing survive? did our recording survive? is the mic audible? did Meet voices get captured?

Output: Movies/PolyRec/PolyRecProto_*.mp4
Dependency versions are my best choice at time of writing: verify they are current.

## Build the APK without Android Studio
Push this folder to a new GitHub repo. Actions tab -> "Build APK" -> run (or it runs on push).
When it finishes, download the artifact "polyrec-debug-apk" (zip containing app-debug.apk).
