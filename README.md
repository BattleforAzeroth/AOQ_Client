# Qwen Audio Realtime Android Demo

Android demo for `qwen-audio-3.1-realtime-flash` and
`qwen-audio-3.1-realtime-plus`. The app supports AOQ and WebSocket transport.
Both transports always use `smart_turn_v2`.

## Project layout

- `app/`: Android application.
- `AoqClientSdk-release.aar`: supplied AOQ SDK.
- `app/src/main/jniLibs/`: Opus plugins for `armeabi-v7a` and `arm64-v8a`.

## API Key handling

The APK is built without an API Key. At runtime, the user enters their own
DashScope API Key in the app. It is used directly over TLS for AOQ credential
allocation or the Realtime WebSocket handshake, is not persisted by the app,
and remains in the input field when a conversation stops. Enter it when opening
the app; it is cleared when the app process exits.

The key is never embedded in the APK, but a key entered into a client app is
available to that device while in use. Use a scoped/test key and revoke it if
the device is untrusted. Production applications should allocate short-lived
credentials on a trusted backend instead.

## Build the APK

### Android Studio

1. Install Android Studio with Android SDK Platform 33 and Android SDK Build
   Tools.
2. Open this directory as a project and allow Gradle sync. The included
   Gradle 7.5.1 wrapper downloads the build system automatically. The app uses
   Android Gradle Plugin 7.4.2 and Java 8 bytecode.
3. Select **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
4. The debug APK is written to
   `app/build/outputs/apk/debug/app-debug.apk`.

For a release APK, select **Build > Generate Signed Bundle / APK... > APK**,
create or select a signing key, and follow the wizard. Keep the signing key
private and backed up.

### Command line

Install Android SDK Platform 33 / Build Tools, then set `ANDROID_SDK_ROOT` (or
`ANDROID_HOME`) to the SDK location. The checked-in wrapper downloads Gradle
7.5.1 and verifies its SHA-256 checksum:

```bash
./gradlew assembleDebug
```

The resulting debug APK is at `app/build/outputs/apk/debug/app-debug.apk`.

The GitHub Actions workflow uploads both the debug APK and the unsigned release
APK as the `android-apks` artifact. Download it from the successful workflow
run's **Artifacts** section. Sign the release APK before distributing it.

Install it on a connected device with USB debugging enabled:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The app prompts for microphone permission. Choose the model and transport,
enter a DashScope API Key, and tap **开始对话**. AOQ uses the SDK's audio
capture/playback; WebSocket sends 16 kHz mono PCM16 and plays 24 kHz mono
PCM16.

## Build environment note

The source compiles on the ARM64 workspace used to prepare this demo, but the
full APK build cannot complete there: Android Gradle Plugin 7.4.2's AAPT2
resource linker is x86-64-only. Run the build on an x86-64 machine (or with
Android Studio on a supported desktop) with the SDK components listed above.
