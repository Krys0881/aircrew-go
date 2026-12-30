# Aircrew Go — Android companion for Aircrew (PERSONAL project)

Crew-first Android client: Capacitor 8 + React, Telegram via TDLib (JSON interface over JNI),
messages rendered by the **Mac app's own renderer and stylesheet** (imported from `../ai-gram/src/renderer`
through the `@aircrew` Vite alias — this repo expects `ai-gram` checked out next to it). Two more aliases: `@aircrew-shared`
(message formats, text splitting) and `@aircrew-crew` (the Mac app's tracker: who works on what, what waits for me).

## How it fits together
- **Android side** (`android/app/src/main/java/chat/aircrew/go/`): `TdCore` = the one TDLib client of the process, with or
  without a page; `Notifier` = Android notifications from TDLib's notification list; `KeepAliveService` + `BootReceiver` =
  the connection while the app is closed (only when notifications are switched on); `ActionReceiver` = the buttons on a
  notification; `TdJsonPlugin` = the bridge to the page (files, camera, voice, share, settings).
- **Phone calls** (0.7.0, for agents with a `/call` command; format in ai-gram `docs/AGENT_CONVENTIONS.md` §6): `CallService`
  = the running call and Android's call notification; `CallEngine` = who talks when; `CallLine` = its Telegram messages;
  `CallAudio` = microphone, loudspeaker, headset/car; `SpeechDetector` + `SpeechGate` = when he starts and stops talking
  (Silero VAD 6.2, MIT, `assets/silero_vad.onnx`); `OpusFile` = the voice message. On the page `call.ts` + `CallScreen`.
- **Page** (`src/`): `App` (login, connection, forward/share), `ChatList` (tabs All / My crew / Waiting, search), `Conversation`
  (paging, reading place, search), `Composer` + `sending`, `Waiting` + `crew`, `Settings`, `core` (requests, files, Back button).

## Tests
- **Looks and scrolling, with real chats, read-only**: `npx vite build && node scripts/preview.mjs <folder> [scenario.mjs]`
  (uses the Mac app's session on this Mac: quit Aircrew first; everything that would write is stopped and listed).
- **Android side, no login needed, emulator only**: `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest`, then see the
  header of `NotifierTest.java`. `WholeCallTest` talks with the real agent, header there (Telegram is simulated). Always `adb -s emulator-5554`: a real phone may be plugged in.

## Build (macOS)
Prereqs (free): `brew install openjdk@17 openjdk@21 cmake gperf` + `brew install --cask android-commandlinetools`;
SDK: `platform-tools`, `platforms;android-36`, `build-tools;37.0.0`, `cmake;3.22.1`, `ndk;23.2.8568313`.

1. **TDLib** (once, ~16 min): clone `tdlib/td`, then in `example/android/`
   `./build-openssl.sh <SDK> 23.2.8568313` and
   `./build-tdlib.sh <SDK> 23.2.8568313 third-party/openssl c++_static JSONJava 26 "arm64-v8a"`.
   Copy `tdlib/libs/arm64-v8a/libtdjsonjava.so` → `android/app/src/main/jniLibs/arm64-v8a/` (gitignored).
2. **Credentials**: `node scripts/gen-creds.mjs` (reads `../ai-gram/aircrew.keys.json` → `src/creds.ts`, gitignored).
3. **App**: `npm install && npx vite build && npx cap sync android`, then
   `cd android && JAVA_HOME=$(brew --prefix openjdk@21) ./gradlew assembleDebug`.
   APK: `android/app/build/outputs/apk/debug/app-debug.apk` (sideload; keep the same debug keystore to update in place).

Never commit `src/creds.ts`, `dist/`, `android/app/src/main/assets/public`, `jniLibs`, or keystores.
