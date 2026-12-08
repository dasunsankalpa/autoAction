# Android Action Recorder

A standalone Android prototype for authorized application testing on Android 12 or newer. The interface uses Expo SDK 58 and React Native. A local Expo native module exposes a Kotlin Accessibility Service and private on-device recording storage. Use your existing Scrcpy window to observe the phone.

## Repository layout

- `App.js` provides app selection, screen approval, recording controls and the saved recordings list.
- `modules/action-recorder/android` contains the native bridge, Android service, screen safety checks and atomic file storage.
- `app.json` gives this project its own Android package, separate from the existing Windows Record and Replay app.

The service uses semantic accessibility actions. It does not collect touchscreen coordinates, physical swipe paths, pressure, or exact hold durations. It supports clicks, long clicks and scrolling when Android exposes a usable action and a unique resource ID. Scroll bursts are grouped and replayed as a directional accessibility scroll, so the scroll distance depends on the target app. Navigation caused by a recorded action is verified against the resulting approved screen. Use **Test Back** in the overlay to record Back explicitly.

## First use on the phone

Install the signed EAS preview APK over USB after downloading it from the build page. Run `adb install -r .\ActionRecorder-preview.apk` in PowerShell, replacing the path with the downloaded filename. If ADB is bundled in your Scrcpy directory, invoke that `adb.exe` directly. Start Scrcpy and open **Action Recorder** on the phone.

1. Tap **Accessibility settings** in Action Recorder. On Android 12, find **Action Recorder test service** under Accessibility’s installed or downloaded services, turn it on and confirm the Android prompt. Return to the app and check that the service is connected.
2. Click **Choose test app** and select an authorized application. Click **Approve screens**, acknowledge the test-data prompt, and switch to that app on the phone.
3. Tap **Approve here** on each non-sensitive screen in the recorder overlay. Approve the starting screen and any screens the test will navigate to. Tap **Done** and return to Action Recorder.
4. Click **Start Recording**. Within 45 seconds, return to an approved screen in the selected test app. Recording begins once the screen is verified. For a first test, click one non-sensitive button with a stable accessibility ID. Leave about one second between actions. Use **Stop recording** in the overlay to save the verified sequence. If an action is still being verified, that final action is excluded.
5. The app lists saved recordings with **Rename**, **Delete** and **Replay** controls. To replay, select **Replay**, then open the recording’s original screen. The service checks the app, screen and action target before each step and verifies the expected screen after it. Use **Pause**, **Resume** and **Stop replay** from the overlay while watching Scrcpy.

## Privacy and limits

The user explicitly approves a package and each screen’s structural fingerprint. The app rejects a locked phone, an input-method window, password or editable controls, resource IDs associated with credentials, and unverified active windows. It reads structural identifiers and action metadata. Saved data consists of the package, screen fingerprints, stable resource IDs, widget classes, action names, timing and the user-supplied recording name, all in app-private storage. Recorded UI text, key events, screenshots and credentials are outside the capture path.

Screen verification depends on what the target app exposes. Screens with indistinguishable accessibility structure can share a fingerprint. Only approve test screens with synthetic data. Credential forms, custom PIN pads, and flows that can open them are outside the supported scope. Missing or ambiguous action targets and unavailable window metadata stop replay. App updates, orientation changes and dynamic layout changes can require renewed approval. An interrupted recording retains the already verified actions when storage is available. Other enabled accessibility services can interact with the target during playback.

## Native build prerequisites

The EAS `preview` profile produces a signed standalone Android APK for internal distribution. The APK contains the JavaScript bundle and Kotlin service. Run `eas build --platform android --profile preview` from this directory to request another cloud build.

Expo Go cannot load this Kotlin service. For local development, a compatible JDK, Expo SDK 58 dependencies, and the Android command-line SDK are sufficient. Android Studio and an emulator are optional. SDK 58’s compile SDK is separate from the Android 12 runtime requirement. Once the local toolchain is available, `npm run prebuild:android` generates the Android project and autolinks the local module. `npx expo run:android --device` performs the local build and installs it.

Verification covered Expo autolinking, the Android Hermes bundle, the Kotlin service compiled against API 31, and successful EAS assembly of the signed APK. The APK manifest declares minSdk 24 and includes the service. The service itself requires Android 12 or newer. Installation and an on-device accessibility session still need to be verified. [EAS preview build](https://expo.dev/accounts/dasun870/projects/android-action-recorder/builds/67910188-5f42-4e02-8297-d04a1a0fbd02)

- [Expo native modules](https://docs.expo.dev/modules/get-started/)
- [Android accessibility service APIs](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService)
