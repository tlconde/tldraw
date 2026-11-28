# tldraw-home

Personal native apps for the hosted tldraw editor on macOS, iPhone, iPad, and Android.

Choose **Draw** to start drawing. Tap the active pen again to open its controls above the bottom toolbar. Choose a pen, ink color, opacity and fill, or drag **Width** from 0.01 to 12 canvas pixels. Undo, Redo and available editing actions are in the same panel. Tap **×**, press Escape, or start your next stroke to close it. Each pen remembers its width and ink color. Switching to Select restores the board’s usual controls.

## Build

Run these commands from `apps/native`.

| Platform | Build |
| --- | --- |
| Mac | `bash macos/build-app.sh` produces `macos/build/tldraw-home.app`. |
| iPhone and iPad | Open `ios/Drawshell.xcodeproj` in Xcode, select the Drawshell scheme and your development team, and run on your device. |
| Android | Set `ANDROID_HOME` to your Android SDK directory. Run `./gradlew assembleDebug` from `android`. The APK is in `android/app/build/outputs/apk/debug/`. |

Install over the existing app using the same signing identity and bundle ID to retain local boards and website data. The pen controls are shared across platforms in [draw-pens.js](shared/PageScripts/draw-pens.js).

These unofficial wrappers open the hosted site. Dependency notices are in [CREDITS.md](CREDITS.md).
