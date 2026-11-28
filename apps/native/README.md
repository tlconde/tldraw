# tldraw-home

Personal native apps for the hosted tldraw editor on macOS, iPhone, iPad, and Android.

Choose **Draw** to show Pen, Monoline, Highlighter, Pencil, and Fountain. Drag **Width** to set the nominal stroke width from 0.01 to 12 canvas pixels. Each preset remembers its width and ink color on the device. The highlighter uses tldraw's native renderer, which adds a 1 px floor. Use **Hand** to pan across the canvas.

## Build

Run these commands from `apps/native`.

| Platform | Build |
| --- | --- |
| Mac | `bash macos/build-app.sh` produces `macos/build/tldraw-home.app`. |
| iPhone and iPad | Open `ios/Drawshell.xcodeproj` in Xcode, select the Drawshell scheme and your development team, and run on your device. |
| Android | Set `ANDROID_HOME` to your Android SDK directory. Run `./gradlew assembleDebug` from `android`. The APK is in `android/app/build/outputs/apk/debug/`. |

Install over the existing app using the same signing identity and bundle ID to retain local boards and website data. The pen controls are shared across platforms in [draw-pens.js](shared/PageScripts/draw-pens.js).

These unofficial wrappers open the hosted site. Dependency notices are in [CREDITS.md](CREDITS.md).
