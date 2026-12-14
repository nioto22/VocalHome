# VocalHome

A standalone Wear OS app that records your voice and streams it live to a speech-to-text backend over a WebSocket, then shows the transcript on the watch.

This repository contains the **watch client**, the **WebSocket protocol** it speaks and a **mock backend** to test it with. It does not contain a speech-to-text engine: the mock checks the protocol and saves the audio it receives, but does not transcribe.

## Features

- **Three ways to start:** the in-app button, a Tile, or a watch-face Complication. All three can also stop a recording, and so can the notification.
- **Live streaming:** 16-bit mono PCM in frames of about 100 ms. Capture runs at 16 kHz, with 48 kHz and 44.1 kHz as fallbacks.
- **No lost first words:** the microphone opens before the connection does. Audio is buffered, then flushed in order once the server is ready.
- **Live transcript:** partial results replace each other on screen until the final text arrives.
- **Foreground recording:** a `microphone` foreground service with a Wear Ongoing Activity.
- **Explicit failures:** separate messages for a rejected token, an unreachable server, a timeout, a network too slow for the audio, a lost connection, an unavailable microphone and more.
- **On-watch settings:** server URL, access token and language, validated before saving. Release builds only accept `wss://`.

## Architecture

```mermaid
flowchart LR
    UI["App / Tile / Complication"] -->|"start, stop, cancel"| SVC["RecordingService<br/>(foreground service)"]
    SVC --> SES["RecordingSession<br/>(state machine)"]
    MIC["AudioRecordCapture<br/>(PCM frames)"] --> SES
    SES <--> NET["OkHttpTranscriptionClient"]
    NET <-->|WebSocket| BACK["Backend<br/>(not in this repo)"]
    SVC --> HOLD["RecordingStateHolder<br/>(StateFlow)"]
    HOLD --> UI
```

- **One recording is one `RecordingSession` and one WebSocket.** Microphone frames, server messages, timers and user actions all become events in a single channel, handled by one coroutine. That keeps the session state in one place, without locks around each field.
- **The session logic has no Android imports.** Audio capture and transport sit behind interfaces, so the state machine runs in plain JVM tests with fakes.
- **State flows one way.** The UI sends commands to the service, and reads a process-wide `StateFlow` back.
- **Tile and Complication open the activity instead of starting the service.** Android only allows a microphone foreground service to start while the app is visible.
- **Backpressure is bounded.** When more than about 2 seconds of audio is waiting to be sent, the session stops with a clear error. The initial buffered burst gets a temporary allowance.

| Path | Content |
|---|---|
| `wear/` | The Wear OS app: `audio`, `net`, `recording`, `service`, `presentation`, `settings`, `tile`, `complication` |
| `mobile/` | Phone module, still the empty Android Studio template |
| `tools/mock-backend/` | Python mock server for protocol v1, with failure scenarios |
| `docs/` | [WebSocket protocol](docs/websocket-protocol.md), [implementation plan](docs/wear-implementation-plan.md), [backend handoff](docs/backend-handoff.md) (in French) |

## Tech stack

- **Language:** Kotlin 2.2, coroutines and Flow
- **UI:** Compose for Wear OS with Material 3, ProtoLayout Tiles, watch-face Complications
- **Platform:** `AudioRecord`, foreground service, Ongoing Activity; min SDK 30, target SDK 36
- **Network:** OkHttp WebSocket
- **Tests:** JUnit 4, `kotlinx-coroutines-test`, MockWebServer
- **Build:** Gradle 9.3 (Kotlin DSL, version catalog), Android Gradle Plugin 9.1
- **Mock backend:** Python, `websockets`

## Build and run

You need a JDK (17 or later) to launch Gradle, and the Android SDK with platform 36.1. Point Gradle to the SDK with `ANDROID_HOME`, or with `sdk.dir` in `local.properties`. Gradle itself runs on JDK 21, which it downloads if it is missing.

```sh
./gradlew :wear:testDebugUnitTest   # unit tests
./gradlew :wear:assembleDebug       # build the watch app
```

To try the app on a Wear OS emulator or watch, start the mock backend:

```sh
python3 -m venv tools/mock-backend/.venv
tools/mock-backend/.venv/bin/pip install websockets
tools/mock-backend/.venv/bin/python tools/mock-backend/mock_backend.py
```

Then, in another terminal, forward the port and install the app:

```sh
adb reverse tcp:8080 tcp:8080
./gradlew :wear:installDebug
```

Debug builds connect to `ws://127.0.0.1:8080/ws/audio` by default. The mock replies with the length of the audio it received, and saves each completed recording as a WAV file in `tools/mock-backend/recordings/`. Run it with `--help` to see the failure scenarios, such as a rejected token or a missing transcript.

To use another backend, change the settings on the watch, or set the defaults in `local.properties`, which Git ignores:

```properties
vocalhome.wsUrl=wss://example.com/ws/audio
vocalhome.wsToken=your-token
```

Values set this way are compiled into the APK, so do not distribute a build that contains a real token.

## Project status

Work in progress. The watch client is implemented and has 147 JVM unit tests covering the state machine, protocol codec, WebSocket client, audio framing and settings validation.

Known limits:

- **No real backend yet.** Protocol v1 is a draft written from the app side, and no production server has confirmed it.
- **Transcription only.** The app displays the text. It does not act on it or control any device.
- **No reconnection.** If the connection drops, the recording ends.
- **Uncompressed audio.** 16 kHz PCM needs 256 kbit/s, which is borderline over the phone's Bluetooth proxy.
- **Release builds need a `wss://` URL**, set at build time or on the watch, because the default is a local `ws://` address.
- **The access token is stored unencrypted** in the app's private preferences. It is excluded from backups.
- **No UI or on-device test results.** Only the JVM tests are recorded here. Tile and Complication launches, recording with the screen off and recording after swiping the app away still need checking on a real watch.
- **English interface only.**

## License

[MIT](LICENSE) © 2026 Antoine Proux
