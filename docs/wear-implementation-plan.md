# VocalHome Wear: implementation plan — watch-side PCM streaming over WebSocket (v1)

**Scope:** `:wear` only. `:mobile` untouched. Contract: `docs/websocket-protocol.md` v1.

**Verification status.** Every library call below was checked against the jars/AARs/sources in `~/.gradle/caches/modules-2/files-2.1` (`unzip -p`, `javap`, sources reading). The **complete scaffold set of §3 — including the new `net/OkHttpTranscriptionClient.kt` stub — was recompiled** with `kotlin-compiler-embeddable-2.2.10`, `-jvm-target 11`, against the real classpath (android-36.1, kotlin-stdlib 2.2.10, coroutines 1.10.2, okhttp 4.12.0 + okio 3.6.0, core 1.16.0, tiles 1.5.0, watchface-complications-data(-source) 1.2.1, lifecycle 2.10.0, guava) plus a stub `BuildConfig` and stubs for the three template classes: **59 classes, zero errors, zero warnings**, and `javap` confirms the stub exposes the no-arg `OkHttpTranscriptionClient()` that CORE depends on.

---

## 1. Summary and architecture

### 1.1 Design at a glance

The only cross-component plumbing is **intents in one direction** and **one process-wide `StateFlow` in the other**. No binding, no DI, no `Application` subclass, no ViewModel.

```
 MainActivity (UI)  ──Intent START/STOP/CANCEL──▶  RecordingService (CORE, FGS type=microphone)
   ▲  ▲                                              │ owns ONE RecordingSession per recording
   │  │ Tile LaunchAction / Complication tapAction    │   ├─ AudioRecordCapture (CORE) ──▶ 100 ms PCM frames
   │  │  (always routed through MainActivity)         │   └─ OkHttpTranscriptionClient (NET) ◀──▶ backend
   │                                                  ▼
   └──── collects ──── RecordingStateHolder (scaffold: process-wide StateFlow<RecordingState>)
                            ▲ read synchronously by MainTileService / MainComplicationService (UI)
                            └─ service calls Shortcuts.requestRefresh() when isActive flips
```

### 1.2 Components

| Component | Unit | Role |
|---|---|---|
| `net/Protocol.kt` | scaffold | Protocol model (`PcmFormat`, `ClientMessage`, `ServerMessage`), constants, transport interfaces `TranscriptionClient` / `TranscriptionConnection` / `TranscriptionListener`. |
| `net/OkHttpTranscriptionClient.kt` | scaffold **stub** → NET | Pins the cross-unit class shape (no-arg constructible) at scaffold-compile time; NET replaces the body. |
| `audio/AudioCapture.kt` | scaffold | Microphone interface + `AudioCaptureException`. |
| `recording/RecordingState.kt` | scaffold | `RecordingState`, `RecordingError`, `RecordingStateHolder` (with the `tryBeginPreparing` CAS). |
| `recording/RecordingCommands.kt` | scaffold | Intent actions + `start/stop/cancel(context)`. |
| `settings/SettingsRepository.kt` | scaffold (complete) | Prefs: URL, token, language, persisted deviceId; pure `validate()`. |
| `shortcut/Shortcuts.kt` | scaffold | Launch extras + replay guard + tile/complication refresh. |
| `ProtocolCodec`, `OkHttpTranscriptionClient` (body) | **NET** | JSON codec and WebSocket transport. |
| `AudioRecordCapture`, `RecordingSession`, `RecordingService`, `RecordingNotifications` | **CORE** | Capture, protocol state machine, foreground service, notification + OngoingActivity. |
| `MainActivity`, `RecordingScreen`, `SettingsScreen`, `MainTileService`, `MainComplicationService` | **UI** | Screens, permission flow, tile, complication. |

### 1.3 Data flow (nominal)

1. **Trigger.** Record tapped in the app, on the Tile, or on the Complication. Tile and Complication launch `MainActivity` with an explicit `start`/`stop` extra; they never touch the service (§5.1).
2. **Gate.** Once **RESUMED**, `MainActivity` checks `RECORD_AUDIO` and calls `RecordingCommands.start(ctx)`, which **atomically CAS-es the holder Idle/terminal → `Preparing`** then issues a plain `startService`. The UI shows "Starting…" within one frame.
3. **Service pre-checks and promotion.** `onStartCommand` re-checks the permission, validates the settings, then `ServiceCompat.startForeground(…, FOREGROUND_SERVICE_TYPE_MICROPHONE)` and takes a partial wake lock. Because the start was `startService`, any bail-out is safe — there is no "did not then call startForeground" obligation.
4. **Session.** A single-use `RecordingSession` whose state flow **starts at `Preparing`**, so the collector can never clobber the CAS. The session loop (own serial dispatcher, never Main) opens the mic first — audio is buffered from the earliest possible moment — then calls `client.connect(...)` and arms the 12 s ready timer. State → `Connecting`.
5. **Handshake.** `onOpen` → send `start`. Frames meanwhile go into the pre-ready buffer. On `ready` the buffer is flushed in order and live frames stream. State → `Recording`.
6. **Stop.** Capture stops (returns only after the tail frames are queued), tail frames go out, then `stop` is sent. State → `Finalizing`, 10 s timer armed.
7. **Result.** `final` then `done` → `close(1000)` → `Completed(text)`. The service drops foreground and stops. The holder keeps `Completed`, so the transcript is still on screen when the user returns.

### 1.4 Threading model

| Thread / dispatcher | Owns | Rules |
|---|---|---|
| **Main** | Activity + Compose; service lifecycle callbacks; `RecordingCommands.*`; notification rebuilds; the `session.state` → holder collector (`lifecycleScope`); Tile and Complication callbacks. | Never blocks, with one bounded exception: `session.shutdown()` in `onDestroy` (≤ ~1 s, §2.6.5). Never mutates session internals except through `shutdown()`. |
| **`vh-session`** = `Dispatchers.IO.limitedParallelism(1)`, one scope per service instance | **All** session state: flags, pre-ready buffer, counters, timers, connection and capture references, every `state` emission. One coroutine drains `Channel<Event>(UNLIMITED)`. | The *only* writer of session state. IO-backed on purpose: `audio.start()` (up to 6 AudioRecord attempts) and `audio.stop()` (bounded join) block here and **never on Main**. Everything else only `trySend`s, which cannot fail on an UNLIMITED channel. |
| **`vh-audio`** thread (`AudioRecordCapture`, `THREAD_PRIORITY_URGENT_AUDIO`) | The blocking `AudioRecord.read` loop; **`AudioRecord.release()` in its own `finally`**. | Frames go through a callback that only calls `events.trySend`. Releasing only here means a timed-out join can never race a pending native read. |
| **OkHttp threads** | Connect/reader thread invokes `TranscriptionListener`; the writer thread drains the queue `queueSize()` measures. | Listener callbacks only `trySend`. `send`/`close` merely enqueue, so CORE may call them from the session dispatcher without blocking. |
| **JVM tests** | `RecordingSession` has zero `android.*` imports. Time is an injected `elapsedRealtime: () -> Long` plus coroutine `delay` (virtual time under `runTest`); the scope is `backgroundScope`. |

**Why the loop is not on Main.** `AudioRecord` construction and `stop()`/`join()` block. Running the loop on `lifecycleScope` would jank the Stop button and the whole watch UI. `Dispatchers.IO.limitedParallelism(1)` gives one serial, blocking-tolerant thread: the state machine stays single-threaded (no locks, no generation guard) while nothing blocks Main.

**The one place Main and the session dispatcher touch the same object** is `AudioCapture`: `shutdown()` runs `audio.stop()` on Main while the loop may still be inside `audio.start()`. §3.3's contract and §4.2's implementation notes make that well-defined in both directions.
---

## 2. Recording state machine

### 2.1 Published states (scaffold `RecordingState.kt`)

| State | `isActive` | `isTerminal` | Meaning |
|---|---|---|---|
| `Idle` | no | no | Nothing running; also the state after a user cancel. |
| `Preparing` | **yes** | no | Start accepted (CAS); service has not opened the mic yet. |
| `Connecting(sessionId, startedAtElapsedMs)` | yes | no | Mic capturing into the pre-ready buffer; socket connecting or awaiting `ready`. |
| `Recording(sessionId, startedAtElapsedMs, maxDurationMs, partialText)` | yes | no | Streaming live audio. |
| `Finalizing(sessionId, partialText)` | yes | no | Stop requested; awaiting `final` + `done`. |
| `Completed(sessionId, transcript)` | no | **yes** | Success. |
| `Failed(error, partialText)` | no | **yes** | Any failure. |

`Preparing` is what makes a double-tap impossible and gives instant feedback; it also means the session's own flow starts at an *active* state, so **the service's terminal test is simply `!state.isActive`** — there is no "ignore the initial Idle" special case.

### 2.2 Session-internal flags (CORE, never published)

| Flag | Meaning |
|---|---|
| `format: PcmFormat` | What the mic actually captures. |
| `socketOpen` | `onOpen` was delivered. **Together with `startSent` it, not the published state, decides every handshake rule (§2.6.0).** |
| `startSent` | `start` has been sent. |
| `readyReceived` | `ready` has been received. **Gates every audio send.** |
| `sendAllowed` | Cleared by a fatal server error: nothing may be sent afterwards. |
| `stopRequested` | Stop was asked for before `ready`. |
| `stopping` / `stopSent` | `beginStop` has run / `stop` has been sent. |
| `finalText: String?` | Text of `final`, once received. |
| `sentBytes`, `maxBytes` | Duration accounting, measured **in audio bytes**. `sentBytes` counts everything actually put on the wire, pre-ready audio included once flushed, which is the server's own view. The max-duration decision reads **only** `sentBytes`. |
| `capturedBytes` | **Diagnostics only — no transition in §2.6 reads it.** It counts every byte the microphone produced, including pre-ready audio that a `ReadyTimeout` throws away. It exists to answer §7.2 open question 1 (does the server count pre-ready audio?) from a log line; CORE must not look for a missing rule that uses it. |
| `preReady: ArrayDeque<ByteArray>` + `preReadyBytes` | Audio buffered before `ready`, capped at `bytesForMillis(READY_TIMEOUT_MS + 2000)`. |
| `dead: AtomicBoolean` | Set by `shutdown()`; makes `publish` a no-op and aborts the `Begin` handler. |

### 2.3 Internal events (private to `RecordingSession.kt`)

`Begin`, `Opened`, `Message(ServerMessage)`, `Closed(code, reason)`, `Failure(ConnectionFailure)`, `Audio(ByteArray)`, `AudioError(Throwable)`, `UserStop`, `FinishStop`, `UserCancel`, `ReadyTimeout`, `DoneTimeout`.

`shutdown()` is **not** an event: it is a synchronous best-effort call made from `Service.onDestroy` on Main (§4.2).

### 2.4 The one rule that governs every audio frame

> **On `Audio(frame)`, in every active state:** `capturedBytes += frame.size`; then
> - **`!readyReceived`** → append to `preReady` (drop + `ReadyTimeout` on overflow). *Never send.*
> - **`readyReceived && !stopSent`** → truncate the frame so `sentBytes` never exceeds `maxBytes`, **rounding down to an even byte count**; **if the truncated length is 0, skip the send entirely** (a zero-length binary frame is technically "even" and would pass NET's guard, but it is exactly the kind of thing a strict backend answers with a fatal `bad_format`); otherwise send it and add its length to `sentBytes`. Then run the backpressure check; then, if `!stopping && sentBytes >= maxBytes`, run `beginStop`.
> - **otherwise** (after `stop`) → drop.

This single rule enforces both protocol MUSTs — *no audio before `ready`*, *no audio after `stop`* — uniformly, including on the awkward stop-before-`ready` path, with no per-state duplication.

### 2.5 Vocabulary used in the table

- **`beginStop`** — `stopping = true`; `audio.stop()` (returns only after the capture thread has exited, so every tail frame is already **queued ahead of** the next event); publish `Finalizing`; post `FinishStop`.
- **`teardownCancel`** — if `startSent && sendAllowed` send `Cancel(sessionId)` then `close(1000, …)`; otherwise `connection.cancel()`.
- Every transition into a non-active state cancels both timers and calls `audio.stop()` (idempotent), and **the loop coroutine then returns** — a finished session never keeps a coroutine alive.
- A message whose `sessionId` is non-null and different from ours is logged and dropped. A null `sessionId` is accepted (the contract allows it on `error`).
- `TranscriptionConnection.close()` guarantees a hard cancel after 2 s (§3.1, §4.1), so no socket ever outlives its session.

### 2.6 Transition rules

#### 2.6.0 Rules evaluated BEFORE the per-state tables

These run in **every active state** (Preparing, Connecting, Recording, Finalizing) and are keyed on the internal flags, never on the published state. That is deliberate: the handshake depends on what the *transport* has done, not on what the UI is currently showing. Keying `Opened` on the published state is precisely what previously let a "Stop tapped while still connecting" drop the `start` message and hang until the server's 5 s start timeout.

| Event | Guard | Actions | To |
|---|---|---|---|
| `Opened` | always | `socketOpen = true`; **if `!startSent && sendAllowed`**: `send(Start(sessionId, deviceId, format, language))`, `startSent = true` | unchanged |
| `Failure(f)` | **`!socketOpen`** (the upgrade never completed) | `Unauthorized` → **Failed(Unauthorized)**; `HttpStatus(c)` → **Failed(ConnectionFailed("HTTP c"))**; `Network(m)` → **Failed(ConnectionFailed(m))** | terminal |
| `Audio(frame)` | always | §2.4 | unchanged (may transition through `beginStop`) |

There is exactly **one** `Opened` rule and **one** pre-open `Failure` rule in the whole machine. A `Failure` delivered *after* `onOpen` falls through to the per-state table and is reported as `ConnectionLost`, never as `ConnectionFailed`.

**Default for every active state:** any event that neither a §2.6.0 rule nor the current state's own table lists is **logged and ignored, with no transition**. Stated explicitly so the three units do not each invent one. This covers, for example, a duplicate `Ready`, a second `UserStop` in `Finalizing`, a `DoneTimeout` whose timer was cancelled, and `Opened` arriving in `Recording` (impossible per the `TranscriptionListener` contract, but no longer undefined).

#### 2.6.1 Before the socket exists — `Preparing`

| Event | Actions | To |
|---|---|---|
| `Begin`, `dead` already set | return immediately (shutdown won the race) | unchanged |
| `Begin`, `audio.start()` throws with `permissionDenied` | — | **Failed(PermissionDenied)** |
| `Begin`, `audio.start()` throws otherwise | — (a throw caused by a *concurrent* `shutdown()` lands here too — §3.3 lets a racing `stop()` abort an in-flight `start()`; nothing bad follows, because `publish` is already a no-op once `dead` is set, so this row and the next one are both correct and neither is the "real" one) | **Failed(MicrophoneUnavailable)** |
| `Begin`, mic OK but `dead` was set while `start()` was probing | `audio.stop()` (this second call runs *after* `start()` published its record and thread, so it actually stops the microphone) then return — never call `connect()`, which would leave an orphan socket alive until the server's 5 s start timeout | unchanged |
| `Begin`, mic OK | `client.connect(url, token, listener)`; arm the ready timer (`READY_TIMEOUT_MS` = 12 s, **> the 10 s connect timeout**, so a slow connect still leaves budget for start→ready) | **Connecting** |
| `UserStop` / `UserCancel` before `Begin` is drained | `audio.stop()` (latches the "stopped" flag; the `Begin` event that may still be in the channel is never drained because the loop returns on a non-active state) | **Idle** |

#### 2.6.2 `Connecting`

`Opened`, pre-open `Failure` and `Audio` are handled by §2.6.0.

| Event | Actions | To |
|---|---|---|
| `Ready(maxDurationMs)` (guarded by `!readyReceived`) | Cancel the ready timer. `readyReceived = true`. `maxBytes = bytesForMillis(maxDurationMs ?: 60000)` — **used as received, not clamped**: the server owns this value. Flush `preReady` in order, truncated to `maxBytes` and skipping any zero-length remainder; `backpressure.onFlush(flushed, now)`. Publish `Recording` **unless `stopRequested`**. Then if `stopRequested` **or** `sentBytes >= maxBytes` → `beginStop` | **Recording** |
| `UserStop` | `stopRequested = true`; `audio.stop()` (late frames are still buffered by §2.4); **publish `Finalizing` immediately** so the Stop button visibly does something; the ready timer stays armed. **`start` is not affected**: §2.6.0 sends it on `Opened` whatever the published state is | **Finalizing** |
| `ReadyTimeout`, or `preReady` overflow | `teardownCancel` | **Failed(ReadyTimeout)** |
| `Closed(code)` — a close frame implies the socket had opened | — | **Failed(ConnectionLost(code))** |
| `Failure` while `socketOpen` | — | **Failed(ConnectionLost(null))** |
| `Error(fatal = true)` (`bad_format`, `unsupported_version`, `unsupported_language`, …) | `sendAllowed = false`; `connection.cancel()` — **send nothing at all** | **Failed(Server(code, message))** |
| `Error(fatal = false)` | log and ignore | Connecting |
| `UserCancel` | `teardownCancel` | **Idle** |
| `AudioError` | `teardownCancel` | **Failed(MicrophoneUnavailable)** |

#### 2.6.3 `Recording`

| Event | Actions | To |
|---|---|---|
| backpressure trips (checked inside §2.4 after each live send) | `audio.stop()`; send `Cancel` (**best effort** — see the note below); `close(1000, "network too slow")` | **Failed(NetworkTooSlow, partial)** |
| `Partial(text)` | `partialText = text` (**replaces**, never appends); republish `Recording` | Recording |
| `Final(text)` (early — off-contract but tolerated) | `finalText = text`; then `beginStop` if `!stopping` | **Finalizing** |
| `UserStop` (ignored when `stopping`) | `beginStop` | **Finalizing** |
| `Error(too_long, fatal = false)` | `beginStop` if `!stopping` | **Finalizing** |
| `Error(fatal = false, any other code)` | **log and ignore** — the session continues | Recording |
| `Error(fatal = true)` | `sendAllowed = false`; `connection.cancel()` | **Failed(Server, partial)** |
| `Closed(code)` / `Failure` (`socketOpen` is necessarily true here) | — | **Failed(ConnectionLost(code or null), partial)** |
| `Done` | `close(1000)` | `finalText != null` → **Completed(finalText)**; else **Failed(ProtocolViolation("done without final"))** |
| `UserCancel` | send `Cancel`; `close(1000)` | **Idle** |
| `AudioError` | send `Cancel`; `close(1000)` | **Failed(MicrophoneUnavailable, partial)** |

> **The `cancel` on the NetworkTooSlow path is best effort and will usually not reach the backend.** The check fires precisely because more than 2 s of audio is already queued, and OkHttp's outgoing queue is FIFO: the `cancel` text frame is enqueued behind that backlog, and `close()`'s mandated 2 s hard cancel then kills the socket. What the backend actually observes is an abrupt TCP disconnect. §7.2 Q3 asks the backend team to define that case; §6 repeats the caveat so the checklist is not read as a guarantee.

#### 2.6.4 `Finalizing`

`Opened` (the stop-before-open path), pre-open `Failure` and `Audio` are handled by §2.6.0. **This is what makes stop-before-connect work:** the socket opens into `Finalizing`, §2.6.0 still sends `start`, the server answers `ready`, the `Ready` row below flushes the buffer and runs `beginStop`, and `FinishStop` sends `stop`.

| Event | Actions | To |
|---|---|---|
| `FinishStop` | send `Stop(sessionId)` once (only reachable with `readyReceived`); `stopSent = true`; arm the done timer (`STOP_TIMEOUT_MS` = 10 s) | Finalizing |
| `Ready` (stop-before-ready path; guarded by `!readyReceived`, a duplicate is ignored) | exactly the actions of the `Connecting`/`Ready` row, except that **`Recording` is not published** because `stopRequested` is set — the state stays `Finalizing`, avoiding a Finalizing→Recording→Finalizing flicker in the same loop step. The `beginStop` it runs posts the `FinishStop` that sends `stop` | Finalizing |
| `Partial(text)` | replace `partialText` | Finalizing |
| `Final(text)` | first one wins: `finalText = text`, `partialText = text`; later ones logged and ignored | Finalizing |
| `Done` | cancel the timer; `close(1000)` | `finalText != null` → **Completed**; else **Failed(ProtocolViolation)** |
| `DoneTimeout` | `close(1000)` | with a `final`: **Completed(finalText)**; else **Failed(StopTimeout, partial)** |
| `Closed` / `Failure` while `socketOpen` | — | with a `final`: **Completed**; else **Failed(ConnectionLost, partial)** |
| `Error(fatal = true)` | `sendAllowed = false`; `connection.cancel()` | **Failed(Server, partial)** |
| `Error(fatal = false)` | log and ignore | Finalizing |
| `AudioError` | **log and ignore** — `beginStop`'s `audio.stop()` has already returned, so the tail is out; a read failure that landed in the channel just ahead of `FinishStop` must not abort a session that is one message from a transcript | Finalizing |
| `ReadyTimeout` (never got `ready`) | `teardownCancel` | **Failed(ReadyTimeout)** |
| `UserCancel` | send `Cancel`; `close(1000)` | **Idle** |

#### 2.6.5 Everything else

| From | Event | Actions | To |
|---|---|---|---|
| any active | `shutdown()` from `Service.onDestroy` (Main, synchronous) | `audio.stop()`; if `startSent && sendAllowed` send `Cancel`; `close(1001, "service destroyed")`; publish directly | **Failed(Interrupted)** |
| any active | **an exception escaping the handler** | the drain loop wraps each handler in `try { … } catch (ce: CancellationException) { throw ce } catch (t: Throwable) { log; teardownCancel() }` and publishes | **Failed(ProtocolViolation("internal"))** |
| non-active | any event | ignored (`dead` / terminal guard) | unchanged |

**Why the loop needs a catch-all.** `sessionScope` is `SupervisorJob() + sessionDispatcher` with no `CoroutineExceptionHandler`, so anything thrown inside the single drain coroutine would reach Android's default `Thread.uncaughtExceptionHandler` and crash the app mid-recording. The nearest live hazard is already in the plan: NET's `sendAudio` does `require(frame.isNotEmpty() && frame.size % 2 == 0)`, which throws `IllegalArgumentException` straight back into the loop. `CancellationException` is rethrown first: `sessionScope.cancel()` in `onDestroy` makes the channel receive throw it, and running `teardownCancel` on a scope that is being torn down would be wrong.

**`shutdown()` blocks Main for up to ~1 s.** `audio.stop()` unblocks the pending read and joins the capture thread with a 1 s cap, and it may additionally queue behind a `stop()` already running on `vh-session`. That is inside the `Service.onDestroy` ANR budget and is accepted deliberately rather than shortened: a shorter join would reintroduce the "release races a pending native read" hazard that §3.3 exists to remove, and the process is usually going away anyway.

### 2.7 Error paths outside the session

| Path | Handled by | Result |
|---|---|---|
| **Permission denied** at the dialog | `MainActivity` | `Failed(PermissionDenied)` + an "Open app settings" action. The service re-checks and publishes the same error, then `stopSelf` without ever going foreground. |
| **FGS refused** (`startService` throws `IllegalStateException`/`ForegroundServiceStartNotAllowedException`/`SecurityException`, or `startForeground` throws) | `RecordingCommands` / service | `Failed(ForegroundNotAllowed)` |
| **Invalid settings** (`SettingsRepository.validate` ≠ null) | service | `Failed(InvalidSettings(problem))` — the UI shows the same `settings_error_*` string the settings screen uses. |
| **Stale `Preparing`** — the service got a STOP/CANCEL but has no live session (start lost, or the user cancelled during Preparing) | service `repairStale()` | Holder reset to `Idle`, then `stopSelf(lastStartId)`. Preparing can never wedge the UI. |
| **Process death** (LMK, force-stop, Task Manager) | nothing runs | The next process starts at `Idle`; the UI refreshes the shortcut surfaces on launch. The server relies on its own timeouts. |
---

## 3. Scaffold step (sequential, compiles before the units start)

The scaffold runs with the **template** `MainActivity`, `MainTileService` and `MainComplicationService` still in place. Scaffold files reference only libraries, each other, and those three FQNs — **Unit UI must keep all three unchanged.**

Files written (`service/RecordingService.kt` and `net/OkHttpTranscriptionClient.kt` are stubs, later replaced by CORE and NET respectively):

```
wear/src/main/java/com/aprouxdev/vocalhome/net/Protocol.kt
wear/src/main/java/com/aprouxdev/vocalhome/net/OkHttpTranscriptionClient.kt        (STUB → owned by NET afterwards)
wear/src/main/java/com/aprouxdev/vocalhome/audio/AudioCapture.kt
wear/src/main/java/com/aprouxdev/vocalhome/recording/RecordingState.kt
wear/src/main/java/com/aprouxdev/vocalhome/recording/RecordingCommands.kt
wear/src/main/java/com/aprouxdev/vocalhome/settings/SettingsRepository.kt
wear/src/main/java/com/aprouxdev/vocalhome/shortcut/Shortcuts.kt
wear/src/main/java/com/aprouxdev/vocalhome/service/RecordingService.kt            (STUB → owned by CORE afterwards)
wear/src/main/res/drawable/ic_mic.xml
wear/src/main/res/drawable/ic_stop.xml
wear/src/main/res/values/strings.xml                                              (full replacement)
wear/src/main/AndroidManifest.xml                                                 (full replacement)
```

Then `./gradlew :wear:assembleDebug`. **In the same step the orchestrator also resolves the unit-test classpath once** (e.g. `./gradlew :wear:dependencies --configuration testDebugUnitTestRuntimeClasspath`, or any no-op task that resolves it). MockWebServer 4.12.0 and `org.json` are currently cached as `.pom`/`.module` only, with no jar; resolving them now surfaces a network problem before three agents spend a cycle on tests that cannot run (§7.1).

**The scaffold is frozen afterwards**: no parallel unit edits any of these files, `build.gradle.kts`, `libs.versions.toml` or the manifest — except that NET replaces the *body* of `OkHttpTranscriptionClient.kt` and CORE replaces the *body* of `RecordingService.kt`, both keeping the pinned class shape. A unit that genuinely needs a different change writes `// SCAFFOLD-CHANGE-REQUEST: …` in one of its own files and the integration agent applies it.

### 3.1 `net/Protocol.kt`

```kotlin
package com.aprouxdev.vocalhome.net

/**
 * WebSocket protocol v1 model (docs/websocket-protocol.md).
 * PURE KOTLIN: no android.* imports, so NET and CORE stay JVM-unit-testable.
 * JSON encoding/decoding is owned by Unit NET (ProtocolCodec).
 */
object ProtocolV1 {
    const val PROTOCOL_VERSION: Int = 1
    const val ENCODING_PCM_S16LE: String = "pcm_s16le"
    const val PREFERRED_SAMPLE_RATE: Int = 16_000

    /** Capture attempts, in order. Server MUST accept 16000 and SHOULD accept 44100/48000. */
    val CAPTURE_SAMPLE_RATES: List<Int> = listOf(16_000, 48_000, 44_100)

    const val FRAME_DURATION_MS: Int = 100
    const val DEFAULT_MAX_DURATION_MS: Long = 60_000L

    /** Client ping period (protocol section 1). */
    const val PING_INTERVAL_MS: Long = 15_000L

    /** Client waits this long for `final` + `done` after `stop` (protocol section 2.1). */
    const val STOP_TIMEOUT_MS: Long = 10_000L

    /** More than this much audio pending in the outgoing queue => cancel + "network too slow". */
    const val MAX_PENDING_AUDIO_MS: Long = 2_000L

    // ---- Local safeguards, not mandated by the protocol document ----

    /** OkHttp connect timeout for the HTTP upgrade. */
    const val CONNECT_TIMEOUT_MS: Long = 10_000L

    /**
     * Budget from connect() to `ready`. MUST stay strictly greater than [CONNECT_TIMEOUT_MS]:
     * otherwise a slow connect always surfaces as ReadyTimeout with no budget left for
     * start -> ready. It also bounds the pre-ready audio buffer.
     */
    const val READY_TIMEOUT_MS: Long = 12_000L

    /** After a graceful close(), the transport hard-cancels the socket if the peer stays silent. */
    const val CLOSE_GRACE_MS: Long = 2_000L

    const val CLOSE_NORMAL: Int = 1000
    const val CLOSE_GOING_AWAY: Int = 1001

    const val ERROR_TOO_LONG: String = "too_long"
    const val ERROR_INTERNAL: String = "internal"
}

/** Format announced in `start.format`. v1 is pcm_s16le, mono. */
data class PcmFormat(
    val sampleRate: Int,
    val channels: Int = 1,
    val encoding: String = ProtocolV1.ENCODING_PCM_S16LE,
) {
    /** 16-bit samples => 2 bytes per sample per channel. */
    val bytesPerSecond: Int get() = sampleRate * channels * 2

    /** ~100 ms frame, always even: 3200 @16k, 9600 @48k, 8820 @44.1k. */
    val frameSizeBytes: Int get() = sampleRate * ProtocolV1.FRAME_DURATION_MS / 1000 * channels * 2

    /** Bytes for [millis] of audio, rounded down to a whole sample so the count is always even. */
    fun bytesForMillis(millis: Long): Long {
        val raw = millis * bytesPerSecond / 1000L
        return raw - raw % (channels * 2L)
    }

    fun millisForBytes(bytes: Long): Long = bytes * 1000L / bytesPerSecond
}

/** Client -> server text messages. */
sealed interface ClientMessage {
    val sessionId: String

    data class Start(
        override val sessionId: String,
        val deviceId: String,
        val format: PcmFormat,
        /** BCP-47 tag; omitted from the JSON when null (server default applies). */
        val language: String?,
    ) : ClientMessage

    data class Stop(override val sessionId: String) : ClientMessage

    data class Cancel(override val sessionId: String) : ClientMessage
}

/** Server -> client text messages. Malformed JSON and unknown types are dropped by the codec. */
sealed interface ServerMessage {
    val sessionId: String?

    data class Ready(override val sessionId: String?, val maxDurationMs: Long?) : ServerMessage

    /** Replaces (never appends to) the previous partial. */
    data class Partial(override val sessionId: String?, val text: String) : ServerMessage

    data class Final(override val sessionId: String?, val text: String) : ServerMessage

    data class Error(
        override val sessionId: String?,
        val code: String,
        val message: String,
        val fatal: Boolean,
    ) : ServerMessage

    data class Done(override val sessionId: String?) : ServerMessage
}

/** Why the connection could not be established, or was lost, at transport level. */
sealed interface ConnectionFailure {
    /** The upgrade was answered with HTTP 401. */
    data object Unauthorized : ConnectionFailure

    /** The upgrade was answered with another non-101 HTTP status. */
    data class HttpStatus(val code: Int) : ConnectionFailure

    /** DNS/TCP/TLS/IO failure, missed pong, cleartext blocked, invalid URL, ... */
    data class Network(val message: String) : ConnectionFailure
}

/**
 * Callbacks run on OkHttp threads, in wire order, never concurrently for one connection.
 * [onOpen] is delivered at most once, before any [onMessage].
 * Exactly one terminal callback ([onClosed] or [onFailure]) is delivered, and nothing after it.
 * Nothing at all is delivered once [TranscriptionConnection.cancel] has been called.
 */
interface TranscriptionListener {
    fun onOpen()

    fun onMessage(message: ServerMessage)

    /** A close frame was received from the peer, or a client-initiated close handshake completed. */
    fun onClosed(code: Int, reason: String)

    fun onFailure(failure: ConnectionFailure)
}

/** Thread-safe, non-blocking handle on ONE WebSocket (one recording = one connection). */
interface TranscriptionConnection {
    /** Encodes and enqueues a text frame. False when the socket is closing, closed or failed. */
    fun send(message: ClientMessage): Boolean

    /** Enqueues a binary frame; [frame] must have an even, NON-ZERO size and is copied. */
    fun sendAudio(frame: ByteArray): Boolean

    /** Bytes enqueued but not yet written to the network (OkHttp WebSocket.queueSize()). */
    fun queuedBytes(): Long

    /**
     * Starts a graceful close handshake.
     *
     * The implementation MUST hard-cancel the socket after [ProtocolV1.CLOSE_GRACE_MS] if no
     * terminal callback has arrived by then, so no socket ever outlives its session. This matters
     * on the "network too slow" path: OkHttp's outgoing queue is FIFO, so the close frame can sit
     * behind megabytes of queued audio and would otherwise keep uploading for a long time.
     */
    fun close(code: Int, reason: String?): Boolean

    /** Releases the socket immediately and suppresses all further listener callbacks. Idempotent. */
    fun cancel()
}

fun interface TranscriptionClient {
    /**
     * Starts connecting asynchronously and returns immediately; never blocks and never throws.
     * Sends `Authorization: Bearer <token>` when [token] is not blank.
     * An unusable URL is reported as [ConnectionFailure.Network] through [listener], possibly
     * synchronously, and the returned connection is an inert, already-closed one.
     */
    fun connect(url: String, token: String, listener: TranscriptionListener): TranscriptionConnection
}
```

### 3.2 `net/OkHttpTranscriptionClient.kt` (stub, replaced by NET)

`OkHttpTranscriptionClient` is a cross-unit type — Unit CORE's `RecordingService` constructs it with no arguments, while Unit NET writes it — so it belongs in the frozen scaffold like `RecordingService` does. Scaffolding it means the scaffold compile *proves* the no-arg constructibility that §4.4's checklist would otherwise have to verify by eye at integration time.

```kotlin
package com.aprouxdev.vocalhome.net

import okhttp3.OkHttpClient

/**
 * SCAFFOLD STUB: fully implemented by Unit NET. Keep the package, class name, supertype and the
 * no-argument constructibility (`OkHttpTranscriptionClient()`), which Unit CORE depends on.
 */
class OkHttpTranscriptionClient(
    private val okHttpClient: OkHttpClient = sharedClient(),
) : TranscriptionClient {

    override fun connect(
        url: String,
        token: String,
        listener: TranscriptionListener,
    ): TranscriptionConnection = TODO("Unit NET")

    companion object {
        fun sharedClient(): OkHttpClient = TODO("Unit NET")
    }
}
```

Verified by compiling the scaffold: `javap` on the output shows `public OkHttpTranscriptionClient()` (the synthesized no-arg overload from the defaulted parameter) and `public TranscriptionConnection connect(String, String, TranscriptionListener)`. The explicit `: TranscriptionConnection` return type matters — an expression body of `= TODO()` alone would infer `Nothing` and silently change the signature NET must match.

### 3.3 `audio/AudioCapture.kt`

```kotlin
package com.aprouxdev.vocalhome.audio

import com.aprouxdev.vocalhome.net.PcmFormat

class AudioCaptureException(
    val permissionDenied: Boolean,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

interface AudioCapture {
    /**
     * Opens the microphone and starts capturing on a capture-owned thread. Blocking: it may try
     * several source/sample-rate combinations, so it must not be called on the main thread.
     *
     * [onFrame] receives little-endian PCM16 mono frames of ~100 ms; a final shorter frame with an
     * even size may be delivered while stopping. [onError] is called at most once, on a read
     * failure, and is followed by no further frames. Both callbacks run on the capture thread and
     * must not block.
     *
     * @return the format actually captured (16000 preferred, then 48000, then 44100).
     * @throws AudioCaptureException when no configuration could be initialised and started
     *   (a missing RECORD_AUDIO permission is reported with `permissionDenied = true`).
     */
    fun start(onFrame: (ByteArray) -> Unit, onError: (Throwable) -> Unit): PcmFormat

    /**
     * Stops and releases the microphone. Thread-safe and idempotent.
     *
     * Returns only once the capture thread has exited, so every tail frame has already been
     * delivered to [onFrame] when this returns and no callback fires afterwards. Bounded: it
     * unblocks the pending read first and then joins with a 1 s cap. The underlying AudioRecord is
     * released on the capture thread only, so a timed-out join can never race a pending read.
     *
     * A [stop] that happens BEFORE or DURING a [start] is also honoured: it latches a "stopped"
     * flag, and that [start] must then release whatever it opened and return (or throw) without
     * leaving the microphone capturing. Callers may therefore call [stop] from another thread while
     * [start] is still probing configurations, which is exactly what `RecordingSession.shutdown()`
     * does from `Service.onDestroy`. [stop] must never block behind an in-flight [start].
     */
    fun stop()
}
```
### 3.4 `recording/RecordingState.kt`

```kotlin
package com.aprouxdev.vocalhome.recording

import com.aprouxdev.vocalhome.settings.SettingsProblem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Every way a recording can fail. Unit UI maps each case in one exhaustive `when`. */
sealed interface RecordingError {
    /** RECORD_AUDIO not granted, or revoked mid-session. */
    data object PermissionDenied : RecordingError

    /** No AudioRecord source/sample-rate combination could be initialised or started. */
    data object MicrophoneUnavailable : RecordingError

    /** startService / startForeground refused (app not visible; API 31+/34+ rules). */
    data object ForegroundNotAllowed : RecordingError

    /** Stored backend settings are unusable. */
    data class InvalidSettings(val problem: SettingsProblem) : RecordingError

    /** HTTP 401 on the upgrade. */
    data object Unauthorized : RecordingError

    /** Any other transport failure before the socket opened (incl. non-101 HTTP status). */
    data class ConnectionFailed(val detail: String) : RecordingError

    /** Socket connect + start -> ready did not complete within ProtocolV1.READY_TIMEOUT_MS. */
    data object ReadyTimeout : RecordingError

    /** Fatal `error` message from the backend. */
    data class Server(val code: String, val message: String) : RecordingError

    /**
     * More than ~2 s of audio pending in the outgoing queue. `cancel` is sent BEST EFFORT only:
     * OkHttp's outgoing queue is FIFO, so the `cancel` frame sits behind the very backlog that
     * tripped the check and the 2 s hard cancel of `TranscriptionConnection.close` usually kills
     * the socket first. The real contract towards the backend is an abrupt disconnect.
     */
    data object NetworkTooSlow : RecordingError

    /** No `final` + `done` within 10 s of `stop`, counted after the audio still queued behind it (A16). */
    data object StopTimeout : RecordingError

    /** Socket closed or failed after it had opened. */
    data class ConnectionLost(val code: Int?) : RecordingError

    /** The backend broke the contract (e.g. `done` without `final`). */
    data class ProtocolViolation(val detail: String) : RecordingError

    /** The service was destroyed while a session was active. */
    data object Interrupted : RecordingError
}

/**
 * Process-wide recording state. PURE KOTLIN so the session state machine is JVM-unit-testable.
 *
 * Active: Preparing, Connecting, Recording, Finalizing.
 * Non-active: Idle (also the state after a user cancel), Completed, Failed.
 */
sealed interface RecordingState {
    /** True while the app holds (or is about to hold) the mic and/or the socket. */
    val isActive: Boolean get() = false

    /** True for a result the UI may show and dismiss. */
    val isTerminal: Boolean get() = false

    data object Idle : RecordingState

    /** Start accepted; the service has not opened the microphone yet. Gives instant UI feedback. */
    data object Preparing : RecordingState {
        override val isActive: Boolean get() = true
    }

    /** Mic capturing into the pre-ready buffer; socket connecting or awaiting `ready`. */
    data class Connecting(
        val sessionId: String,
        /** SystemClock.elapsedRealtime() when capture started; the UI ticks locally from it. */
        val startedAtElapsedMs: Long,
    ) : RecordingState {
        override val isActive: Boolean get() = true
    }

    /** `ready` received; audio streaming live. */
    data class Recording(
        val sessionId: String,
        val startedAtElapsedMs: Long,
        val maxDurationMs: Long,
        val partialText: String = "",
    ) : RecordingState {
        override val isActive: Boolean get() = true
    }

    /** Stop requested (user, max duration, `too_long`): mic closed, awaiting `final` + `done`. */
    data class Finalizing(
        val sessionId: String,
        val partialText: String = "",
    ) : RecordingState {
        override val isActive: Boolean get() = true
    }

    /** `final` + `done` received. The transcript may be empty when nothing was recognised. */
    data class Completed(
        val sessionId: String,
        val transcript: String,
    ) : RecordingState {
        override val isTerminal: Boolean get() = true
    }

    data class Failed(
        val error: RecordingError,
        /** Last partial, shown for context when there is one. */
        val partialText: String = "",
    ) : RecordingState {
        override val isTerminal: Boolean get() = true
    }
}

/**
 * Single process-wide source of truth, read by the UI, the Tile, the Complication and the service
 * notification. Writers:
 * - RecordingCommands: Idle/terminal -> Preparing (atomic), and Preparing -> Failed when the
 *   service cannot be started;
 * - RecordingService: every other transition (mirroring its RecordingSession's state flow), plus
 *   the stale-Preparing repair;
 * - UI: [acknowledge] (terminal -> Idle).
 *
 * Nothing is persisted: a fresh process starts at Idle, which is correct because the session,
 * the microphone and the socket are all gone with it.
 */
object RecordingStateHolder {
    private val mutableState = MutableStateFlow<RecordingState>(RecordingState.Idle)

    val state: StateFlow<RecordingState> = mutableState.asStateFlow()

    fun update(newState: RecordingState) {
        mutableState.value = newState
    }

    /**
     * Atomically moves a non-active state to [RecordingState.Preparing]. Returns false when a
     * session is already active, which closes the double-tap window between two start triggers.
     */
    fun tryBeginPreparing(): Boolean {
        while (true) {
            val current = mutableState.value
            if (current.isActive) return false
            if (mutableState.compareAndSet(current, RecordingState.Preparing)) return true
        }
    }

    /** Clears a terminal result back to Idle. No-op for Idle and for active states. */
    fun acknowledge() {
        mutableState.update { current -> if (current.isTerminal) RecordingState.Idle else current }
    }
}
```

### 3.5 `recording/RecordingCommands.kt`

```kotlin
package com.aprouxdev.vocalhome.recording

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.aprouxdev.vocalhome.service.RecordingService

/** The only way UI and notification code drives RecordingService. */
object RecordingCommands {
    const val ACTION_START = "com.aprouxdev.vocalhome.action.START_RECORDING"
    const val ACTION_STOP = "com.aprouxdev.vocalhome.action.STOP_RECORDING"
    const val ACTION_CANCEL = "com.aprouxdev.vocalhome.action.CANCEL_RECORDING"

    fun hasMicPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun intent(context: Context, action: String): Intent =
        Intent(context, RecordingService::class.java).setAction(action)

    /**
     * MUST be called while an Activity of this app is RESUMED and after RECORD_AUDIO has been
     * granted: a microphone foreground service may only start while the app is visible
     * (while-in-use rule, API 30+; hard failure on API 34+).
     *
     * Uses startService, NOT startForegroundService: the service promotes itself with
     * startForeground once its own pre-checks pass, so a bail-out can never trigger the
     * "did not then call startForeground" crash.
     *
     * Returns false when the start was refused or a session is already active.
     */
    fun start(context: Context): Boolean {
        // The CAS comes FIRST and guards everything below it: a second trigger arriving in the
        // same frame loses and becomes a no-op, and no failure published here can ever clobber
        // the state of a session that is already running.
        if (!RecordingStateHolder.tryBeginPreparing()) return false
        if (!hasMicPermission(context)) {
            RecordingStateHolder.update(RecordingState.Failed(RecordingError.PermissionDenied))
            return false
        }
        return try {
            context.startService(intent(context, ACTION_START))
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) extends IllegalStateException.
            RecordingStateHolder.update(RecordingState.Failed(RecordingError.ForegroundNotAllowed))
            false
        } catch (e: SecurityException) {
            RecordingStateHolder.update(RecordingState.Failed(RecordingError.ForegroundNotAllowed))
            false
        }
    }

    /** Idempotent. No-op when nothing is active, so it never spawns an idle service. */
    fun stop(context: Context): Boolean = deliverIfActive(context, ACTION_STOP)

    /** Idempotent. No-op when nothing is active. */
    fun cancel(context: Context): Boolean = deliverIfActive(context, ACTION_CANCEL)

    private fun deliverIfActive(context: Context, action: String): Boolean {
        if (!RecordingStateHolder.state.value.isActive) return false
        return try {
            context.startService(intent(context, action)) != null
        } catch (e: IllegalStateException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }
}
```

### 3.6 `settings/SettingsRepository.kt`

```kotlin
package com.aprouxdev.vocalhome.settings

import android.content.Context
import android.content.SharedPreferences
import com.aprouxdev.vocalhome.BuildConfig
import java.net.URI
import java.net.URISyntaxException
import java.util.UUID

/** Backend settings editable on the watch. Defaults come from BuildConfig. */
data class BackendSettings(
    val url: String,
    val token: String,
    /** BCP-47 tag; blank means "omit `language`" so the server default applies. */
    val language: String,
) {
    fun normalized(): BackendSettings =
        BackendSettings(url.trim(), token.trim(), language.trim())

    /** Value for ClientMessage.Start.language. */
    val languageOrNull: String? get() = language.trim().ifBlank { null }

    companion object {
        fun defaults(): BackendSettings = BackendSettings(
            url = BuildConfig.DEFAULT_WS_URL,
            token = BuildConfig.DEFAULT_WS_TOKEN,
            language = "",
        )
    }
}

/** Why stored settings are unusable. The UI maps each case to a settings_error_* string. */
enum class SettingsProblem {
    EMPTY_URL,
    INVALID_URL,

    /** ws:// in a release build: the manifest blocks cleartext, so it could never connect. */
    CLEARTEXT_NOT_ALLOWED,

    /** Characters OkHttp would reject in an Authorization header value. */
    INVALID_TOKEN,
    INVALID_LANGUAGE,
}

/**
 * SharedPreferences-backed settings plus a persisted random deviceId. Process-wide singleton,
 * thread-safe. A running session keeps the snapshot it took at start; edits apply to the next one.
 *
 * [load], [save], [resetToDefaults] and [deviceId] all touch SharedPreferences, and the first
 * access in a process blocks until the prefs file has been read from disk, so callers must invoke
 * them off the main thread: `RecordingService` warms the singleton on its session dispatcher in
 * `onCreate`, and `SettingsScreen` reads through `produceState`.
 */
class SettingsRepository private constructor(appContext: Context) {
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    /** Release builds require wss://; debug builds may use ws:// against a local backend. */
    val allowCleartext: Boolean get() = BuildConfig.DEBUG

    fun load(): BackendSettings {
        val defaults = BackendSettings.defaults()
        return BackendSettings(
            url = prefs.getString(KEY_URL, null) ?: defaults.url,
            token = prefs.getString(KEY_TOKEN, null) ?: defaults.token,
            language = prefs.getString(KEY_LANGUAGE, null) ?: defaults.language,
        )
    }

    /** Callers validate first with [validate]. */
    fun save(settings: BackendSettings) {
        val normalized = settings.normalized()
        synchronized(lock) {
            prefs.edit()
                .putString(KEY_URL, normalized.url)
                .putString(KEY_TOKEN, normalized.token)
                .putString(KEY_LANGUAGE, normalized.language)
                .apply()
        }
    }

    fun resetToDefaults() {
        synchronized(lock) {
            prefs.edit().remove(KEY_URL).remove(KEY_TOKEN).remove(KEY_LANGUAGE).apply()
        }
    }

    /** Stable random UUID generated on first access (never a hardware identifier). */
    fun deviceId(): String = synchronized(lock) {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) {
            existing
        } else {
            UUID.randomUUID().toString().also { prefs.edit().putString(KEY_DEVICE_ID, it).apply() }
        }
    }

    companion object {
        private const val PREFS_NAME = "vocalhome_settings"
        private const val KEY_URL = "backend_url"
        private const val KEY_TOKEN = "backend_token"
        private const val KEY_LANGUAGE = "backend_language"
        private const val KEY_DEVICE_ID = "device_id"

        private val LANGUAGE_TAG = Regex("^[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*$")

        @Volatile
        private var instance: SettingsRepository? = null

        fun get(context: Context): SettingsRepository =
            instance ?: synchronized(this) {
                instance ?: SettingsRepository(context.applicationContext).also { instance = it }
            }

        /**
         * PURE function (JVM-unit-testable): returns null when [settings] are usable.
         * Pass `repository.allowCleartext` (i.e. BuildConfig.DEBUG) for [allowCleartext].
         */
        fun validate(settings: BackendSettings, allowCleartext: Boolean): SettingsProblem? {
            val normalized = settings.normalized()
            if (normalized.url.isEmpty()) return SettingsProblem.EMPTY_URL
            val uri = try {
                URI(normalized.url)
            } catch (e: URISyntaxException) {
                return SettingsProblem.INVALID_URL
            }
            val scheme = uri.scheme?.lowercase()
            if (scheme != "ws" && scheme != "wss") return SettingsProblem.INVALID_URL
            if (uri.host.isNullOrBlank()) return SettingsProblem.INVALID_URL
            if (scheme == "ws" && !allowCleartext) return SettingsProblem.CLEARTEXT_NOT_ALLOWED
            if (normalized.token.any { it.code < 0x20 || it.code > 0x7e }) {
                return SettingsProblem.INVALID_TOKEN
            }
            if (normalized.language.isNotEmpty() && !LANGUAGE_TAG.matches(normalized.language)) {
                return SettingsProblem.INVALID_LANGUAGE
            }
            return null
        }
    }
}
```
### 3.7 `shortcut/Shortcuts.kt`

```kotlin
package com.aprouxdev.vocalhome.shortcut

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import com.aprouxdev.vocalhome.complication.MainComplicationService
import com.aprouxdev.vocalhome.presentation.MainActivity
import com.aprouxdev.vocalhome.tile.MainTileService

/**
 * Contract between the shortcut surfaces (Tile, Complication, notification) and MainActivity.
 *
 * A Tile or Complication NEVER starts the service itself: a microphone foreground service may only
 * be started while the app is visible, so every surface launches MainActivity, which checks the
 * permission and starts the service from onResume.
 *
 * The actions are explicit START/STOP rather than a toggle: Tile and Complication refreshes are
 * rate-limited by the system, so a label can be stale. With explicit actions a stale tap is a
 * harmless no-op that just opens the app; a toggle could stop a recording the user meant to start.
 */
object Shortcuts {
    const val EXTRA_LAUNCH_ACTION = "com.aprouxdev.vocalhome.extra.LAUNCH_ACTION"
    const val LAUNCH_START = "start"
    const val LAUNCH_STOP = "stop"

    /** Request codes: PendingIntent identity ignores extras, so each variant needs its own. */
    const val REQUEST_OPEN_APP = 100
    const val REQUEST_COMPLICATION_START = 101
    const val REQUEST_COMPLICATION_STOP = 102
    const val REQUEST_NOTIFICATION_OPEN = 201
    const val REQUEST_NOTIFICATION_STOP = 202

    fun openAppIntent(context: Context, launchAction: String? = null): Intent =
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply { if (launchAction != null) putExtra(EXTRA_LAUNCH_ACTION, launchAction) }

    /**
     * Returns the launch action carried by [intent], or null.
     *
     * Intents relaunched from the recents list carry FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY and are
     * ignored: without that guard, reopening from recents a task that a Tile tap had created would
     * replay `start` and begin a recording on its own.
     */
    fun launchAction(intent: Intent?): String? {
        if (intent == null) return null
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
        return when (intent.getStringExtra(EXTRA_LAUNCH_ACTION)) {
            LAUNCH_START -> LAUNCH_START
            LAUNCH_STOP -> LAUNCH_STOP
            else -> null
        }
    }

    /** Strips the extra so a configuration change or a later onResume never replays the request. */
    fun consume(intent: Intent?) {
        intent?.removeExtra(EXTRA_LAUNCH_ACTION)
    }

    /** Call ONLY when RecordingState.isActive flips, never per partial: both surfaces are throttled. */
    fun requestRefresh(context: Context) {
        val app = context.applicationContext
        try {
            TileService.getUpdater(app).requestUpdate(MainTileService::class.java)
        } catch (e: RuntimeException) {
            // The tile may not be installed on any carousel; never let this break a session.
        }
        try {
            ComplicationDataSourceUpdateRequester
                .create(app, ComponentName(app, MainComplicationService::class.java))
                .requestUpdateAll()
        } catch (e: RuntimeException) {
            // Same for the complication.
        }
    }
}
```

### 3.8 `service/RecordingService.kt` (stub, replaced by CORE)

```kotlin
package com.aprouxdev.vocalhome.service

import androidx.lifecycle.LifecycleService

/** SCAFFOLD STUB: fully replaced by Unit CORE. Keep the package, class name and superclass. */
class RecordingService : LifecycleService()
```

### 3.9 Drawables

`wear/src/main/res/drawable/ic_mic.xml`
```xml
<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp" android:height="24dp"
    android:viewportWidth="24" android:viewportHeight="24">
    <path android:fillColor="#FFFFFFFF"
        android:pathData="M12,14c1.66,0 2.99,-1.34 2.99,-3L15,5c0,-1.66 -1.34,-3 -3,-3S9,3.34 9,5v6c0,1.66 1.34,3 3,3zM17.3,11c0,3 -2.54,5.1 -5.3,5.1S6.7,14 6.7,11L5,11c0,3.41 2.72,6.23 6,6.72L11,21h2v-3.28c3.28,-0.48 6,-3.3 6,-6.72h-1.7z" />
</vector>
```

`wear/src/main/res/drawable/ic_stop.xml`
```xml
<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp" android:height="24dp"
    android:viewportWidth="24" android:viewportHeight="24">
    <path android:fillColor="#FFFFFFFF" android:pathData="M6,6h12v12H6z" />
</vector>
```

No Material icon library is on the classpath (checked: `material-icons-core` is a runtime-only dependency of wear compose-material3, not a compile one), so these two are the app's only icons. They serve Compose, the complication, and the notification.

### 3.10 `res/values/strings.xml` (complete, final key set — no unit adds a resource)

```xml
<resources>
    <string name="app_name">VocalHome</string>
    <!-- LEGACY: still used by the template MainActivity/MainTileService until Unit UI rewrites
         them. The integration agent deletes it once `grep -r hello_world wear/src` is empty. -->
    <string name="hello_world">Hello, %1$s!</string>

    <!-- Manifest labels -->
    <string name="tile_label">VocalHome</string>
    <string name="complication_label">VocalHome voice</string>

    <!-- Actions -->
    <string name="action_record">Record</string>
    <string name="action_stop">Stop</string>
    <string name="action_cancel">Cancel</string>
    <string name="action_retry">Retry</string>
    <string name="action_dismiss">OK</string>
    <string name="action_settings">Settings</string>
    <string name="action_save">Save</string>
    <string name="action_reset_defaults">Reset to defaults</string>
    <string name="action_open_app_settings">Open app settings</string>

    <!-- Status -->
    <string name="status_preparing">Starting…</string>
    <string name="status_idle">Tap Record and speak</string>
    <string name="status_connecting">Connecting…</string>
    <string name="status_speak_now">You can speak now</string>
    <string name="status_recording">Listening…</string>
    <string name="status_finalizing">Transcribing…</string>
    <string name="status_completed">You said</string>
    <string name="status_failed">Recording failed</string>
    <string name="transcript_empty">Nothing was recognised</string>
    <string name="elapsed_format">%1$d:%2$02d</string>

    <!-- Content descriptions -->
    <string name="cd_start_recording">Start voice recording</string>
    <string name="cd_stop_recording">Stop voice recording</string>
    <string name="cd_cancel_recording">Cancel voice recording</string>

    <!-- Errors: one per RecordingError case -->
    <string name="error_permission_denied">Microphone permission is required to record</string>
    <string name="error_microphone_unavailable">Microphone unavailable</string>
    <string name="error_foreground_not_allowed">Recording can only start while the app is open</string>
    <string name="error_unauthorized">Access token rejected (401). Check Settings.</string>
    <string name="error_connection_failed">Can\'t reach the server</string>
    <string name="error_ready_timeout">The server did not answer in time</string>
    <string name="error_server">Server error: %1$s</string>
    <string name="error_network_too_slow">Network too slow to stream audio</string>
    <string name="error_stop_timeout">No transcript received in time</string>
    <string name="error_connection_lost">Connection lost</string>
    <string name="error_protocol">Unexpected server response</string>
    <string name="error_interrupted">Recording was interrupted</string>

    <!-- Settings screen; also reused for RecordingError.InvalidSettings(problem) -->
    <string name="settings_title">Backend</string>
    <string name="settings_url_label">Server URL</string>
    <string name="settings_token_label">Access token</string>
    <string name="settings_language_label">Language (blank = server default)</string>
    <string name="settings_device_id_label">Device ID</string>
    <string name="settings_saved">Saved</string>
    <string name="settings_error_url_empty">The server URL is required</string>
    <string name="settings_error_url_invalid">Use ws://host:port/ws/audio or wss://…</string>
    <string name="settings_error_url_cleartext">This build requires a wss:// URL</string>
    <string name="settings_error_token_invalid">The token contains invalid characters</string>
    <string name="settings_error_language_invalid">Invalid language tag (e.g. fr-FR)</string>

    <!-- Foreground notification / Ongoing Activity -->
    <string name="notification_channel_name">Voice recording</string>
    <string name="notification_channel_description">Shown while VocalHome is listening</string>
    <!-- #time# is substituted by a Status.StopwatchPart named "time". The #name# delimiter syntax
         is confirmed: `javap -c androidx.wear.ongoing.Status` shows processTemplate scanning for
         the literal "#" character. -->
    <string name="ongoing_status_recording">Recording #time#</string>

    <!-- Tile -->
    <string name="tile_state_idle">Tap Record and speak</string>
    <string name="tile_state_active">Recording in progress</string>

    <!-- Complication (short text must stay under ~7 characters) -->
    <string name="complication_text_record">Rec</string>
    <string name="complication_text_stop">Stop</string>
</resources>
```

Every one of these keys is referenced by §4.2 or §4.3; `settings_saved` is rendered by the `SuccessConfirmationDialog` in §4.3, and `hello_world` is the single deliberate leftover the integration agent removes.

### 3.11 `AndroidManifest.xml` (full replacement)

Deltas from the file in the repo today:
1. `android:allowBackup="false"` — the token is a secret and the deviceId must never be cloned onto a second watch by a backup restore.
2. `MainActivity` gains `android:launchMode="singleTop"`.
3. Complication `SUPPORTED_TYPES` becomes `SHORT_TEXT,ICON`; `UPDATE_PERIOD_SECONDS` becomes `0` (refresh is push-only).
4. Complication service gains `android:icon="@drawable/ic_mic"` for the picker.

> **`ICON`, not `MONOCHROMATIC_IMAGE`.** The `SUPPORTED_TYPES` metadata uses *manifest tag names*, which are not the Kotlin enum constant names. Verified in `watchface-complications-data-source-1.2.1-sources.jar`, `ComplicationDataSourceService.kt` §"Manifest requirements": the table maps `MonochromaticImageComplicationData` → tag name **`ICON`**, and the documented example is `android:value="RANGED_VALUE,SHORT_TEXT,ICON"`. There is no `MONOCHROMATIC_IMAGE` manifest token; using it would at best silently drop the type (making §4.3's `MONOCHROMATIC_IMAGE` branch dead code and restricting the complication to SHORT_TEXT slots), at worst break parsing so the data source never appears in the picker at all. The Kotlin side is unaffected: the system maps the `ICON` tag to `ComplicationType.MONOCHROMATIC_IMAGE` in `ComplicationRequest.complicationType` (the enum constant exists — confirmed with `javap` on `watchface-complications-data-1.2.1`), so §4.3's `when` branch keeps that name. The manifest carries a comment saying so, to stop the integration agent "fixing" it back.

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <uses-feature android:name="android.hardware.type.watch" />
    <uses-feature android:name="android.hardware.microphone" android:required="true" />

    <uses-permission android:name="android.permission.WAKE_LOCK" />
    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

    <!-- allowBackup=false: the token is a secret and the deviceId must stay unique per watch. -->
    <application
        android:allowBackup="false"
        android:icon="@mipmap/ic_launcher"
        android:label="@string/app_name"
        android:supportsRtl="true"
        android:theme="@android:style/Theme.DeviceDefault"
        android:usesCleartextTraffic="${usesCleartextTraffic}">

        <service
            android:name=".service.RecordingService"
            android:exported="false"
            android:foregroundServiceType="microphone" />

        <service
            android:name=".complication.MainComplicationService"
            android:exported="true"
            android:icon="@drawable/ic_mic"
            android:label="@string/complication_label"
            android:permission="com.google.android.wearable.permission.BIND_COMPLICATION_PROVIDER">
            <intent-filter>
                <action android:name="android.support.wearable.complications.ACTION_COMPLICATION_UPDATE_REQUEST" />
            </intent-filter>

            <!-- SUPPORTED_TYPES uses manifest TAG names, which differ from the Kotlin enum names:
                 MonochromaticImageComplicationData is spelled ICON here (see the table in
                 ComplicationDataSourceService's KDoc). Do NOT "fix" this to MONOCHROMATIC_IMAGE -
                 that token does not exist. The Kotlin `when` in MainComplicationService still
                 matches on ComplicationType.MONOCHROMATIC_IMAGE, which is correct. -->
            <meta-data
                android:name="android.support.wearable.complications.SUPPORTED_TYPES"
                android:value="SHORT_TEXT,ICON" />
            <!-- 0 = push-only, refreshed through ComplicationDataSourceUpdateRequester. -->
            <meta-data
                android:name="android.support.wearable.complications.UPDATE_PERIOD_SECONDS"
                android:value="0" />
        </service>

        <service
            android:name=".tile.MainTileService"
            android:exported="true"
            android:label="@string/tile_label"
            android:permission="com.google.android.wearable.permission.BIND_TILE_PROVIDER">
            <intent-filter>
                <action android:name="androidx.wear.tiles.action.BIND_TILE_PROVIDER" />
            </intent-filter>

            <meta-data
                android:name="androidx.wear.tiles.PREVIEW"
                android:resource="@drawable/tile_preview" />
        </service>

        <uses-library android:name="com.google.android.wearable" android:required="true" />
        <uses-library android:name="wear-sdk" android:required="false" />

        <meta-data android:name="com.google.android.wearable.standalone" android:value="true" />

        <!-- singleTop: a Tile/Complication/notification tap reaches the existing top instance
             through onNewIntent instead of stacking a second copy of the activity. -->
        <activity
            android:name=".presentation.MainActivity"
            android:exported="true"
            android:launchMode="singleTop"
            android:taskAffinity=""
            android:theme="@style/MainActivityTheme.Starting">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
```

**On `singleTop`.** The Tile renderer and the watch face launch `MainActivity` from another process with `FLAG_ACTIVITY_NEW_TASK`. `singleTop` guarantees that when our activity is already at the top of the target task, the launch is delivered to it as `onNewIntent` rather than creating a second instance on top of the first. The extras are read there (and in `onCreate` for a cold start). `MainActivity` must stay `exported="true"` — the Tile renderer could not launch it otherwise.

**No `android:process` attribute anywhere.** `RecordingStateHolder` is an in-memory singleton and only works because the activity, service, Tile and Complication share one process.

### 3.12 File ownership after the scaffold (strictly disjoint)

| Unit | Files (all under `wear/src/`) |
|---|---|
| **NET** (4) | `main/java/.../net/ProtocolCodec.kt`, `main/java/.../net/OkHttpTranscriptionClient.kt` *(replaces the stub)*, `test/java/.../net/ProtocolCodecTest.kt`, `test/java/.../net/OkHttpTranscriptionClientTest.kt` |
| **CORE** (6) | `main/java/.../audio/AudioRecordCapture.kt`, `main/java/.../recording/RecordingSession.kt`, `main/java/.../service/RecordingService.kt` *(replaces the stub)*, `main/java/.../service/RecordingNotifications.kt`, `test/java/.../recording/RecordingSessionTest.kt`, `test/java/.../recording/Fakes.kt` |
| **UI** (6) | `main/java/.../presentation/MainActivity.kt` *(rewrite)*, `main/java/.../presentation/RecordingScreen.kt`, `main/java/.../presentation/SettingsScreen.kt`, `main/java/.../tile/MainTileService.kt` *(rewrite)*, `main/java/.../complication/MainComplicationService.kt` *(rewrite)*, `test/java/.../settings/SettingsValidationTest.kt` |

`presentation/theme/Theme.kt` is untouched by everyone.

**Cross-unit signatures pinned** (the only non-scaffold names one unit may use from another):

| Signature | Provided by | Used by |
|---|---|---|
| `class OkHttpTranscriptionClient(okHttpClient: OkHttpClient = sharedClient()) : TranscriptionClient` — **constructible as `OkHttpTranscriptionClient()`, proven by the scaffold compile (§3.2)** | scaffold stub → NET | CORE (`RecordingService`) |
| `class AudioRecordCapture : AudioCapture` (no-arg constructor) | CORE | CORE only |
| `com.aprouxdev.vocalhome.presentation.MainActivity` | UI | scaffold `Shortcuts`, manifest |
| `com.aprouxdev.vocalhome.tile.MainTileService : androidx.wear.tiles.TileService` | UI | scaffold `Shortcuts`, manifest |
| `com.aprouxdev.vocalhome.complication.MainComplicationService : SuspendingComplicationDataSourceService` | UI | scaffold `Shortcuts`, manifest |
| Every `R.string.*` of §3.10, `R.drawable.ic_mic`, `R.drawable.ic_stop` | scaffold | CORE, UI |

**Rules binding all three units**
1. Touch only your own files; do not run Gradle; do not add dependencies (everything needed is already declared).
2. No `android.*` import in `ProtocolCodec.kt`, `OkHttpTranscriptionClient.kt` or `RecordingSession.kt` — the unit-test `android.jar` is a throwing stub, so any `android.util.Log` reachable from tested code fails with "not mocked". Those files log through an injected `log: (String) -> Unit` that defaults to `{}`.
3. **JVM tests use JUnit 4 only** — `org.junit.Test`, `org.junit.Assert.*` (including `Assert.assertThrows`, added in JUnit 4.13). **`kotlin.test.*` is NOT on the unit-test classpath**: verified — `wear/build.gradle.kts` declares only `junit` 4.13.2, `okhttp-mockwebserver`, `kotlinx-coroutines-test` and `org.json`, and the Gradle descriptor for `kotlinx-coroutines-test-jvm:1.10.2` brings only `kotlinx-coroutines-core` and `kotlin-stdlib`. `import kotlin.test.assertEquals` will not resolve. Every test listed in §4 is implementable with JUnit 4 alone.
4. `internal` declarations (`ProtocolCodec`, `BackpressurePolicy`) are visible from `src/test`: AGP 9.1.1's built-in Kotlin adds the main variant's classes jar to the test compilation's friend paths.
---

## 4. Implementation units

### 4.1 Unit NET — protocol codec + OkHttp WebSocket client

**Files**
- `wear/src/main/java/com/aprouxdev/vocalhome/net/ProtocolCodec.kt`
- `wear/src/main/java/com/aprouxdev/vocalhome/net/OkHttpTranscriptionClient.kt` *(replaces the scaffold stub; keep the class shape of §3.2)*
- `wear/src/test/java/com/aprouxdev/vocalhome/net/ProtocolCodecTest.kt`
- `wear/src/test/java/com/aprouxdev/vocalhome/net/OkHttpTranscriptionClientTest.kt`

`org.json` comes from the platform at runtime and from the real `org.json:json` artifact in unit tests (already declared).

#### `ProtocolCodec`

```kotlin
internal object ProtocolCodec {
    fun encode(message: ClientMessage): String
    /** Never throws. null for malformed JSON, a missing `type`, or an unknown `type`. */
    fun decode(text: String): ServerMessage?
}
```
`internal` is visible to the module's own unit tests (§3.12 rule 4).

**Encoding**
- `Start` → `{"type":"start","protocolVersion":1,"sessionId":…,"deviceId":…,"format":{"encoding":"pcm_s16le","sampleRate":…,"channels":1},"language":"fr-FR"}`. **`language` is omitted entirely when null.**
- `Stop` / `Cancel` → `{"type":"stop"|"cancel","sessionId":…}`.

**Decoding**
- `JSONObject(text)` inside `try/catch(JSONException)` → null.
- Use `private fun JSONObject.str(k: String) = if (has(k) && !isNull(k)) getString(k) else null` and `private fun JSONObject.longOrNull(k: String) = (opt(k) as? Number)?.toLong()`. **Never `optString`/`optLong`:** Android's `org.json` returns the literal `"null"` for a JSON null while the reference jar returns the default, so the two behave differently on device and in tests.
- `ready` → `maxDurationMs` = `longOrNull("maxDurationMs")?.takeIf { it > 0 }` (null when absent/non-numeric/≤ 0; CORE applies the 60000 default).
- `partial` / `final` → missing `text` becomes `""`.
- `error` → `code ?: "internal"`, `message ?: ""`, `fatal` = the boolean field when present and boolean, otherwise `code != ProtocolV1.ERROR_TOO_LONG`.
- `done` → parsed. Anything else → null. Unknown fields are ignored by construction.

#### `OkHttpTranscriptionClient`

All of the following was verified with `javap` on `okhttp-4.12.0.jar`: `OkHttpClient.Builder.{connectTimeout, readTimeout, writeTimeout, pingInterval, retryOnConnectionFailure, minWebSocketMessageToCompress}`, `OkHttpClient.newWebSocket(Request, WebSocketListener)`, `WebSocket.{send(String), send(ByteString), queueSize(), close(int,String), cancel()}`, `WebSocketListener.{onOpen, onMessage(String), onMessage(ByteString), onClosing, onClosed, onFailure(WebSocket, Throwable, Response?)}`.

**Shared client** (lazy singleton in the companion, behind `sharedClient()`):
```kotlin
OkHttpClient.Builder()
    .connectTimeout(ProtocolV1.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .readTimeout(ProtocolV1.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .writeTimeout(10, TimeUnit.SECONDS)
    .pingInterval(ProtocolV1.PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
    .minWebSocketMessageToCompress(Long.MAX_VALUE)   // raw PCM barely compresses; save watch CPU
    .build()
```
- `readTimeout` only bounds the upgrade response. Verified in bytecode: `RealConnection.newWebSocketStreams` calls `socket.setSoTimeout(0)` and `WebSocketReader` clears the okio timeout while waiting for a frame header, so an idle open socket is never killed by it. A dead link is caught by the 15 s ping (a missed pong surfaces as `onFailure(SocketTimeoutException)`) and by CORE's own timers and queue check.
- **Leave `retryOnConnectionFailure` at its default `true`.** "One recording = one connection" is a *protocol* rule about sessions; disabling it would also kill OkHttp's route fallback (IPv6→IPv4, multiple A records) during the initial connect, which is transport-level retry and is desirable.

**`connect(url, token, listener)`**
1. `Request.Builder().url(url)` — OkHttp maps `ws`/`wss` to `http`/`https`. Wrap in `try/catch(IllegalArgumentException)`: on failure deliver `listener.onFailure(ConnectionFailure.Network("invalid url"))` **synchronously** and return an inert connection whose sends return false, `queuedBytes()` returns 0 and `close`/`cancel` are no-ops. `connect` never throws (per the scaffold contract).
2. `.header("Authorization", "Bearer $token")` only when `token.isNotBlank()`.
3. `client.newWebSocket(request, adapter)`; return a private `OkHttpConnection(ws)`.

**Listener adapter** — one `AtomicBoolean terminated` plus `@Volatile cancelled`; nothing is forwarded once either is set, and each forwarded call is wrapped in `try/catch(Throwable)` and logged (an exception escaping a `WebSocketListener` fails the socket).
- `onOpen` → `listener.onOpen()`.
- `onMessage(text)` → `ProtocolCodec.decode(text)?.let(listener::onMessage)`.
- `onMessage(bytes)` → log and ignore; inbound binary is not part of v1.
- **`onClosing(ws, code, reason)` → call `ws.close(1000, null)` first, then deliver `onClosed(code, reason)` once.** Verified in bytecode: OkHttp 4.12's `RealWebSocket.onReadClose` records the code and calls `listener.onClosing` but does **not** echo the close frame, so without this the connection lingers until `CANCEL_AFTER_CLOSE_MILLIS = 60000`. This frame is the WebSocket close handshake, not a protocol message.
- `onClosed` → deliver once (guarded by the same `terminated` flag).
- `onFailure(ws, t, response)` → `response?.code == 401` ⇒ `Unauthorized`; another non-null response ⇒ `HttpStatus(response.code)`; else `Network(t.message ?: t.javaClass.simpleName)`. A failed upgrade arrives as `ProtocolException("Expected HTTP 101 response but was '401 …'")` **together with** the `Response`.

**`OkHttpConnection`**
- `send(m)` = `ws.send(ProtocolCodec.encode(m))`
- `sendAudio(f)` = `require(f.isNotEmpty() && f.size % 2 == 0)`, then `ws.send(f.toByteString())` (`import okio.ByteString.Companion.toByteString`; it copies). The non-empty half of the guard matches the scaffold KDoc ("even, NON-ZERO size") and backs up §2.4's "skip a zero-length truncation" rule; an empty binary frame is a plausible trigger for a fatal `bad_format` on a strict backend.
- `queuedBytes()` = `ws.queueSize()`
- `cancel()` = set `cancelled = true`, cancel any pending grace task, `ws.cancel()`
- **`close(code, reason)`** = `runCatching { ws.close(code, reason?.take(60)) }.getOrDefault(false)`, **then schedule the mandated hard cancel**:
  ```kotlin
  graceTask = GRACE_EXECUTOR.schedule({ ws.cancel() }, ProtocolV1.CLOSE_GRACE_MS, TimeUnit.MILLISECONDS)
  ```
  The task is cancelled from the adapter's terminal callback. `GRACE_EXECUTOR` is one shared `ScheduledThreadPoolExecutor(1)` built with a **daemon** `ThreadFactory` — non-daemon would keep the unit-test JVM alive. This is what honours the scaffold's `close()` doc comment, so CORE relies on it without reading NET. It matters most on the "network too slow" path: OkHttp's outgoing queue is FIFO, so `cancel` and the close frame sit behind the backlog and the hard cancel is what actually ends the upload. A reason over 123 UTF-8 bytes or an invalid code makes `close` throw `IllegalArgumentException`, hence the `runCatching` and the `take(60)`.

**Edge cases.** `send` returns false after close/failure or if OkHttp's 16 MiB queue is full (CORE cancels at 2 s ≈ 64 KB, so never). Failures reported after the terminal callback are swallowed. Callbacks never run concurrently for one socket.

#### NET tests

Keep **`OkHttpTranscriptionClientTest` in one file**: the MockWebServer jar is not yet in the Gradle cache (§7.1), so if the first `testDebugUnitTest` has to run offline the integration agent can exclude that single file wholesale rather than partially rewriting a mixed one. `ProtocolCodecTest` needs only `org.json` and stays separate.

**`ProtocolCodecTest`** (parse the encoder output back with `JSONObject`; never compare strings):
1. `start` carries every field including the nested `format`, and `protocolVersion == 1`.
2. `language` is present when set and **absent (`!has("language")`)** when null.
3. `stop` / `cancel` shape.
4. `ready` with `maxDurationMs`, without it, `0`, negative, and as a string → the last four give `null`.
5. `partial`, `final` (incl. missing `text` → `""`), `done`.
6. `error`: `fatal` explicitly true, explicitly false, missing with `too_long` (⇒ false), missing with `bad_format` (⇒ true), non-boolean `fatal` (treated as missing).
7. `error` with no `sessionId`, and with JSON-`null` `sessionId` → `null`, **not** the string `"null"` (this is the Android/reference divergence).
8. Unknown type, missing type, `"{"`, `"[]"`, `""` → null. Extra unknown fields are ignored.

**`OkHttpTranscriptionClientTest`** (MockWebServer 4.12; callbacks recorded into `LinkedBlockingQueue`s polled with a 5 s timeout):
1. The upgrade carries `Authorization: Bearer secret` (`server.takeRequest().getHeader("Authorization")`); a blank token sends no header.
2. HTTP 401 ⇒ exactly one `onFailure(Unauthorized)`, no `onOpen` (wait 300 ms to prove nothing follows). HTTP 500 ⇒ `HttpStatus(500)`.
3. Nominal: `onOpen` → `send(Start)` arrives as parseable JSON → server sends `ready` → `onMessage(Ready)` → `sendAudio(ByteArray(3200))` arrives byte-identical → server `close(1000)` ⇒ exactly one `onClosed(1000, …)` **and the server observes the client's close echo** (proves the `onClosing` reply).
4. `sendAudio` rejects both a malformed size and an empty frame: `Assert.assertThrows(IllegalArgumentException::class.java) { conn.sendAudio(ByteArray(3)) }` and the same for `ByteArray(0)`.
5. Abrupt server disconnect ⇒ exactly one `onFailure(Network)`. A shut-down server ⇒ `onFailure(Network)`.
6. After `cancel()`, no callback fires; `close()` afterwards does not throw.
7. `"not a url"` ⇒ `connect` does **not** throw, `Network` is delivered, and the returned connection's `send` returns false.
8. A server binary frame is ignored (no callback); malformed JSON text produces no `onMessage` (codec returns null).
9. **`sharedClient().pingIntervalMillis == 15_000` and `sharedClient().minWebSocketMessageToCompress == Long.MAX_VALUE`.** Both are **properties — write them without `()`**. Probed under Kotlin 2.2.10 against the cached jar: `c.pingIntervalMillis` and `c.minWebSocketMessageToCompress` compile clean, while `c.pingIntervalMillis()` fails with *"'fun pingIntervalMillis(): Int' is deprecated. moved to val"* (ERROR level) and `c.minWebSocketMessageToCompress()` fails with *"expression … of type 'Long' cannot be invoked as a function"*. `javap` shows both as methods because a Kotlin `val` with a `@JvmName` compiles to a bare getter — do not be misled by it.

> The `mockwebserver-4.12.0` jar and the `org.json` jar are **not in the Gradle cache** (only `.pom`/`.module`), so the MockWebServer call shapes (`MockResponse().withWebSocketUpgrade(listener)`, `.setResponseCode(401)`, `server.url("/ws/audio")`, `takeRequest()`) are standard 4.x usage that the integration agent confirms on the first test run — which needs network access. §3 has the orchestrator resolve that classpath during the scaffold step so the problem surfaces early.
---

### 4.2 Unit CORE — capture, session state machine, foreground service

**Files**
- `wear/src/main/java/com/aprouxdev/vocalhome/audio/AudioRecordCapture.kt`
- `wear/src/main/java/com/aprouxdev/vocalhome/recording/RecordingSession.kt` (also holds `internal class BackpressurePolicy`)
- `wear/src/main/java/com/aprouxdev/vocalhome/service/RecordingService.kt` (replaces the stub)
- `wear/src/main/java/com/aprouxdev/vocalhome/service/RecordingNotifications.kt`
- `wear/src/test/java/com/aprouxdev/vocalhome/recording/RecordingSessionTest.kt`
- `wear/src/test/java/com/aprouxdev/vocalhome/recording/Fakes.kt`

#### `AudioRecordCapture : AudioCapture`

Verified against `android-36.1`: `AudioRecord.{Builder, getMinBufferSize, read(byte[],int,int), startRecording, stop, release, state, recordingState, STATE_INITIALIZED, RECORDSTATE_RECORDING}`, `MediaRecorder.AudioSource.{VOICE_RECOGNITION, MIC}`, `android.media.AudioFormat.{Builder, CHANNEL_IN_MONO, ENCODING_PCM_16BIT}`, `Process.THREAD_PRIORITY_URGENT_AUDIO`.

State: `private val lock = Any()`, `@Volatile private var stopped = false`, `private var record: AudioRecord? = null`, `private var thread: Thread? = null`.

**`start(onFrame, onError)`** — blocking; called on the session dispatcher, never on Main.
- **Probe *outside* the lock.** Up to six `AudioRecord` constructions take tens of ms each; holding `lock` across them would make a concurrent `stop()` block on Main for the whole probe — what §3.3's "`stop` must never block behind an in-flight `start`" forbids.
- Outer loop over `ProtocolV1.CAPTURE_SAMPLE_RATES` (16000, 48000, 44100), inner loop over sources `[VOICE_RECOGNITION, MIC]`. Rate is outer because 48 kHz costs 3× the bandwidth of 16 kHz; `VOICE_RECOGNITION` is the ASR-tuned source (no AGC/noise suppression), `MIC` the fallback.
- Skip a rate when `AudioRecord.getMinBufferSize(rate, CHANNEL_IN_MONO, ENCODING_PCM_16BIT) <= 0`.
- Build via `AudioRecord.Builder().setAudioSource(src).setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(rate).setChannelMask(CHANNEL_IN_MONO).setEncoding(ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(max(minBuf, frameSizeBytes * 4)).build()`. Catch `UnsupportedOperationException`/`IllegalArgumentException` → next combination; catch `SecurityException` → throw `AudioCaptureException(permissionDenied = true, …)`.
- Require `state == STATE_INITIALIZED`, then `startRecording()`, then `recordingState == RECORDSTATE_RECORDING` (catches "another app holds the mic"). Otherwise `release()` and continue. Check `stopped` between attempts and abandon the probe early.
- **Publish under the lock, last:** `synchronized(lock) { if (stopped) { rec.stop(); rec.release(); throw AudioCaptureException(false, "stopped before start completed") }; record = rec; thread = Thread(...).also { it.start() } }`. This is the whole race fix: either `stop()` wins and `start()` releases the microphone itself, or `start()` wins and `stop()` then sees a real `record`/`thread`. There is no window where a started `AudioRecord` has nobody to close it.
- Nothing worked ⇒ `AudioCaptureException(permissionDenied = false, …)`.
- `@SuppressLint("MissingPermission")`: the service checks first, and `SecurityException` is still mapped. Reference `android.media.AudioFormat` fully qualified to keep it distinct from `PcmFormat`.

**Capture thread `vh-audio`**
- `Process.setThreadPriority(THREAD_PRIORITY_URGENT_AUDIO)`.
- Fill a fresh `ByteArray(format.frameSizeBytes)` with `read(buf, off, len)` (the `byte[]` overload blocks) until full or `!running`; then `onFrame(buf)`.
- A negative read while running ⇒ `onError(AudioCaptureException(false, "read=$n"))`, then exit.
- On exit, deliver the remainder truncated to an even byte count **if it is > 0** — the tail of the last word is never dropped, and a zero-length tail is never emitted.
- **`finally { runCatching { record.stop() }; record.release() }` — release happens on this thread and nowhere else.**
- PCM read into a `ByteArray` is native order, little-endian on every Android ABI (assert once, log if not).

**`stop()`** — idempotent, bounded, safe before/during/after `start()`:
```
stopped = true                                  // @Volatile, set first and outside the lock
val (r, t) = synchronized(lock) { record to thread }
if (r == null) return                           // start() has not published yet: it will self-release
running = false
runCatching { r.stop() }                        // unblocks the pending read
t?.join(1000)
```
It returns only after the capture thread has exited, so **every tail frame is already queued on the session channel** before the caller proceeds. Because `release()` lives in the thread's `finally`, a timed-out join can never race a pending native read.

#### `RecordingSession` — zero `android.*` imports

```kotlin
data class SessionConfig(
    val url: String,
    val token: String,
    val deviceId: String,
    /** null => the `language` field is omitted and the server default applies. */
    val language: String?,
)

class RecordingSession(
    private val config: SessionConfig,
    private val client: TranscriptionClient,
    private val audio: AudioCapture,
    /** Serial, blocking-tolerant. Prod: Dispatchers.IO.limitedParallelism(1). Tests: backgroundScope. */
    private val scope: CoroutineScope,
    private val elapsedRealtime: () -> Long,
    private val newSessionId: () -> String = { java.util.UUID.randomUUID().toString() },
    private val log: (String) -> Unit = {},
) {
    /** Starts at RecordingState.Preparing, so the service collector never clobbers the CAS. */
    val state: StateFlow<RecordingState>

    fun start()     // thread-safe, non-blocking: posts Begin. Call once.
    fun stop()      // thread-safe: posts UserStop
    fun cancel()    // thread-safe: posts UserCancel
    fun shutdown()  // SYNCHRONOUS best effort, from Service.onDestroy on Main
}
```

Implementation rules:
- Exactly §2.6 — **the §2.6.0 pre-table rules first, then the per-state table, then the log-and-ignore default** — plus the audio rule of §2.4. In particular there is exactly one `Opened` handler and it is keyed on `startSent`, not on the published state.
- One `Channel<Event>(Channel.UNLIMITED)` drained by a single coroutine launched in `init`. Capture and OkHttp callbacks only `trySend`. No locks, no generation guard: the session is single-use. **The loop `return`s as soon as it publishes a non-active state**, so a service instance serving two sequential recordings does not accumulate an idle coroutine per finished session.
- **The loop body is wrapped** (§2.6.5): `try { handle(e) } catch (ce: CancellationException) { throw ce } catch (t: Throwable) { log(t.toString()); teardownCancel(); publish(Failed(ProtocolViolation("internal"), partialText)); return }`. `CancellationException` must be rethrown first — `sessionScope.cancel()` from `onDestroy` surfaces as one, and running `teardownCancel` on a scope being torn down would be wrong.
- The `Begin` handler bails on `dead` both before and after the blocking `audio.start()` (§2.6.1), calling `audio.stop()` in the second case so a `shutdown()` that arrived mid-probe cannot leave the microphone capturing for the life of the process, and never calling `client.connect()` afterwards (which would leave an orphan socket alive until the server's 5 s start timeout).
- Timers: `scope.launch { delay(x); events.trySend(ReadyTimeout/DoneTimeout) }`, keeping the `Job`s so transitions can cancel them. Works with `runTest` virtual time.
- `publish(state)` writes the internal `MutableStateFlow` and is a no-op once `dead` is set.
- `shutdown()` reads `@Volatile` mirrors the loop keeps current (`vConnection`, `vSessionId`, `vStartSent`, `vSendAllowed`) and does: `if (!dead.compareAndSet(false, true)) return`; `audio.stop()`; then **null-safely on `vConnection`** — `if (vStartSent && vSendAllowed) vConnection?.send(Cancel(...)); vConnection?.close(1001, "service destroyed")` — because `shutdown()` can legitimately arrive before `client.connect()` was ever called (§2.6.1); then publish `Failed(Interrupted)`. All operations are thread-safe and idempotent. A nanosecond window lets the loop publish one last state after `dead` is set; both outcomes are terminal, so it is benign.
- `sendAudio`/`send` returning false is **not** itself a transition: the transport's `onClosed`/`onFailure` follows and drives it.
- `maxBytes` uses the server's `maxDurationMs` **verbatim** (default 60000 only when absent or ≤ 0). The client stops when the limit is *reached* — no clamping, no safety margin.

**`internal class BackpressurePolicy`** (pure, same file, directly unit-tested):
```kotlin
internal class BackpressurePolicy(
    private val format: PcmFormat,
    private val maxPendingMs: Long = ProtocolV1.MAX_PENDING_AUDIO_MS,
) {
    private var flushedBytes = 0L
    private var flushedAtMs = 0L

    fun onFlush(bytes: Long, nowMs: Long) { flushedBytes = bytes; flushedAtMs = nowMs }

    fun isTooSlow(queuedBytes: Long, nowMs: Long): Boolean {
        val limit = format.bytesForMillis(maxPendingMs)
        if (queuedBytes <= limit) { flushedBytes = 0L; return false }   // drained: allowance gone for good
        val drained = (nowMs - flushedAtMs) * format.bytesPerSecond / 2000L   // 0.5x real time
        val allowance = (flushedBytes - drained).coerceAtLeast(0L)
        return queuedBytes > limit + allowance
    }
}
```
The one-off pre-ready flush (up to ~14 s of audio) must not look like a slow network, but a link that stays behind must still trip. The allowance starts at exactly the flushed byte count and **decays at half real time**: the backlog must drain at ≥ 0.5× real time *on top of* live audio, or the check fires. Once the queue drops to the limit the allowance is dropped permanently, so a later stall trips within ~2 s. The check runs after every live `sendAudio`, so it also detects a dead uplink well before the 15 s ping.

#### `RecordingService : LifecycleService`

Verified in core 1.16.0: `ServiceCompat.startForeground(Service, int, Notification, int)`, `ServiceCompat.stopForeground(Service, int)`, `ServiceCompat.STOP_FOREGROUND_REMOVE`. `ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE` from the platform. `LifecycleService.onStartCommand(Intent?, Int, Int)` in lifecycle-service 2.10.0.

Fields: `session: RecordingSession?`, `collectorJob: Job?`, `lastPhase: KClass<*>?`, `wasActive: Boolean`, `lastStartId: Int`.

**`onCreate`** — `super.onCreate()`; `sessionDispatcher = Dispatchers.IO.limitedParallelism(1)`; `sessionScope = CoroutineScope(SupervisorJob() + sessionDispatcher)`; `notifications.ensureChannel()`; `wakeLock = …`; and **warm the settings singleton off Main**: `sessionScope.launch { val r = SettingsRepository.get(this@RecordingService); r.load(); r.deviceId() }`. The first `getSharedPreferences(...).getString(...)` in a process blocks until the prefs file is read from disk; warming it here keeps that off the main thread in the common case.

**`onStartCommand(intent, flags, startId)`** — call `super.onStartCommand(...)` first (LifecycleService dispatches lifecycle events there), store `lastStartId = startId`, dispatch, and **always return `START_NOT_STICKY`** (a sticky restart would try to start a microphone FGS from the background, which fails on API 34+):
- `ACTION_START` → `startSession()`; `ACTION_STOP` → `session?.stop() ?: repairStale()`; `ACTION_CANCEL` → `session?.cancel() ?: repairStale()`; anything else / null intent → `repairStale()`.

**`repairStale()`** — if the holder is `Preparing` (a start that never reached a session, or a cancel during Preparing), publish `Idle`; then `stopSelf(lastStartId)`. This is what keeps `Preparing` from ever wedging the UI.

**`startSession()`**
1. If a session is already active, return. (Nothing owed to the system: the start was `startService`.) Then **`collectorJob?.cancel(); collectorJob = null`** — a new START can legitimately arrive after the previous session published a terminal state but before its collector ran `finish()`, and two live collectors mutating the shared `lastPhase`/`wasActive` fields would push stale notification rebuilds and spurious `Shortcuts.requestRefresh` calls.
2. `ContextCompat.checkSelfPermission(RECORD_AUDIO) != GRANTED` ⇒ `fail(PermissionDenied)`.
3. `val repo = SettingsRepository.get(this); val s = repo.load()`; `SettingsRepository.validate(s, repo.allowCleartext)?.let { fail(InvalidSettings(it)); return }`.
4. `try { ServiceCompat.startForeground(this, NOTIFICATION_ID, notifications.build(RecordingState.Preparing), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) } catch (e: SecurityException) { fail(ForegroundNotAllowed); return } catch (e: IllegalStateException) { fail(ForegroundNotAllowed); return }`.
5. `wakeLock.acquire(10 * 60_000L)`.
6. `val sess = RecordingSession(SessionConfig(s.url, s.token, repo.deviceId(), s.languageOrNull), OkHttpTranscriptionClient(), AudioRecordCapture(), sessionScope, SystemClock::elapsedRealtime, log = { Log.d(TAG, it) })`; `session = sess`. The no-arg `OkHttpTranscriptionClient()` is the shape the scaffold compile pinned (§3.2).
7. ```kotlin
   collectorJob = lifecycleScope.launch {
       sess.state.transformWhile { emit(it); it.isActive }.collect { st ->
           RecordingStateHolder.update(st)
           if (st::class != lastPhase) { notifications.update(st); lastPhase = st::class }
           if (st.isActive != wasActive) { Shortcuts.requestRefresh(this@RecordingService); wasActive = st.isActive }
           if (!st.isActive) finish(sess)
       }
   }
   ```
   then `sess.start()`. Because the flow starts at `Preparing` (active), the first emission is never mistaken for a terminal state, and the very first non-active state ends the session. `transformWhile` carries **no** `@ExperimentalCoroutinesApi` in coroutines 1.10.2 (checked in `Limit.kt`), and it makes the coroutine *complete* at the terminal state — a plain `StateFlow.collect` never returns, leaking one Main-dispatched collector per recording.

   > **`StateFlow` conflates.** `Connecting → Recording → Finalizing` emitted inside one loop step can reach this Main collector as `Finalizing` alone. Benign — no terminal state can be lost and the notification/shortcut updates are idempotent — but `lastPhase`/`wasActive` must not be written as if every phase is observed.

**`fail(error)`** — publish `Failed(error)`, release the wake lock, `stopSelf(lastStartId)`. Steps 2–4 run before `startForeground` succeeds, so there is nothing to stop-foreground.

**`finish(s)`** — `if (s !== session) return`; release the wake lock; `ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)`; `session = null`; **`lastPhase = null; wasActive = false`** (service-level fields reused across sequential recordings, which would otherwise carry over); `Shortcuts.requestRefresh(this)`; `stopSelf(lastStartId)`. Passing the start id means a newer START already queued is not killed.

**`onDestroy`** — if `session?.state?.value?.isActive == true`: `session.shutdown()` then `RecordingStateHolder.update(session.state.value)` directly (the collector's scope is being cancelled); release the wake lock; `sessionScope.cancel()`; then `super.onDestroy()`. `shutdown()` blocks Main for up to ~1 s (§2.6.5) — accepted, inside the destroy ANR budget.

**Do not override** `onTimeout` (API 35's FGS timeout applies to `dataSync`/`mediaProcessing`, not `microphone`) or `onTaskRemoved` (swiping the app away must not stop a recording).

**Wake lock** — `PowerManager.newWakeLock(PARTIAL_WAKE_LOCK, "VocalHome:recording")`, `setReferenceCounted(false)`, `acquire(10 * 60_000L)`, `release()` guarded by `isHeld` inside `runCatching`. AudioFlinger holds its own lock only while capturing; `Finalizing` (up to 10 s with the mic closed) and slow screen-off flushes still need the CPU.

#### `RecordingNotifications(context)`

Verified in wear-ongoing 1.1.0 (`javap`): `OngoingActivity.Builder(Context, int, NotificationCompat.Builder)`, `.setStaticIcon(int)`, `.setTouchIntent(PendingIntent)`, `.setStatus(Status)`, `.setCategory(String)`, `.build()`, `OngoingActivity.apply(Context)`, `Status.Builder().addTemplate(CharSequence).addPart(String, Status.Part).build()`, `Status.forPart(Part)`, `Status.TextPart(String)`, `Status.StopwatchPart(long)`.

- **Channel** — `NotificationChannelCompat.Builder("recording", IMPORTANCE_LOW).setName(…).setDescription(…).setShowBadge(false).build()` via `NotificationManagerCompat.createNotificationChannel`. `NOTIFICATION_ID = 1001`.
- **PendingIntents** — `PendingIntent.getActivity(ctx, Shortcuts.REQUEST_NOTIFICATION_OPEN, Shortcuts.openAppIntent(ctx), FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT)` and `PendingIntent.getService(ctx, Shortcuts.REQUEST_NOTIFICATION_STOP, RecordingCommands.intent(ctx, ACTION_STOP), FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT)`. Use the **platform** `PendingIntent.getActivity`, whose return type is non-null: `PendingIntentCompat.getActivity` is jspecify-`@Nullable` and would not compile against `OngoingActivity.Builder.setTouchIntent`, which is `@NonNull`.
- **`build(state): Notification`** — `NotificationCompat.Builder(ctx, "recording")` with `setSmallIcon(R.drawable.ic_mic)`, `setContentTitle(app_name)`, `setContentText(statusStringFor(state))`, `setOngoing(true)`, `setSilent(true)`, `setOnlyAlertOnce(true)`, `setCategory(CATEGORY_STOPWATCH)`, `setForegroundServiceBehavior(FOREGROUND_SERVICE_IMMEDIATE)` (otherwise API 31+ defers the notification up to 10 s), `setContentIntent(openPi)`, `addAction(R.drawable.ic_stop, getString(action_stop), stopPi)`. Then, **before** `builder.build()`: `OngoingActivity.Builder(ctx, NOTIFICATION_ID, builder).setStaticIcon(R.drawable.ic_mic).setTouchIntent(openPi).setCategory(CATEGORY_STOPWATCH).setStatus(statusFor(state)).build().apply(ctx)`.
- **Status** — `Recording` ⇒ `Status.Builder().addTemplate(getString(ongoing_status_recording)).addPart("time", Status.StopwatchPart(state.startedAtElapsedMs)).build()`; every other active state ⇒ `Status.forPart(Status.TextPart(statusStringFor(state)))`. `StopwatchPart` is taken to be on the `SystemClock.elapsedRealtime()` base, which is what `startedAtElapsedMs` carries — `javap` confirms the constructors and that rendering goes through `TimerStatusPart.getText(Context, long timeNowMillis)`, i.e. the clock is supplied by the renderer, but wear-ongoing ships no sources jar so this stays a device-pass item (§7.1 risk 7).
- **`update(state)`** — **rebuild the whole notification** (fresh builder, fresh `OngoingActivity.apply`) and `NotificationManagerCompat.from(ctx).notify(NOTIFICATION_ID, …)`, guarded by `areNotificationsEnabled()` and, on API 33+, a `POST_NOTIFICATIONS` check, inside `try/catch(SecurityException)`. Do **not** use `OngoingActivity.update(context, status)`: it swaps only the `Status`, leaving the content text frozen at "Starting…" for the whole session. Called only when the state *class* changes — never per `partial`.

#### CORE tests

`runTest`; the session gets `backgroundScope`, `elapsedRealtime = { testScheduler.currentTime }`; drive with `runCurrent()` / `advanceTimeBy()`. JUnit 4 assertions only (§3.12 rule 3).

**`Fakes.kt`**
- `FakeAudioCapture` — configurable `format` or a throwable for `start`; `emit(frame)` calls the captured `onFrame`; `emitError()`; `tailFrames` emitted **synchronously inside `stop()`** (mirroring the real join contract); counters `startCount`/`stopCount`; and a **synchronous re-entrancy hook** `var onStartInvoked: (() -> Unit)? = null`, called from inside `start()` *before* the fake publishes its running state, so a test can make something happen "while `start()` is still probing". It must be a plain call, **never a latch or any other blocking wait**: `backgroundScope` runs on `StandardTestDispatcher`, so the session loop executes on the test thread during `runCurrent()`, and a fake that blocks inside `start()` blocks the only thread that could release it. The fake also mirrors the §3.3 contract: once `stop()` has been called, a `start()` still in flight either throws `AudioCaptureException(false, …)` or returns without leaving capture running — tests must accept both.
- `FakeTranscriptionClient` — records `url`, `token`, `listener`; returns `FakeConnection`; a `connectCount` so a test can assert `connect` was never called.
- `FakeConnection` — `sent: MutableList<Any>` (a `ClientMessage` or a `ByteArray`, **in order**), settable `queued: Long`, `sendReturns: Boolean`, plus `closeCalls: MutableList<Int>` and `cancelled: Boolean`.

**`RecordingSessionTest`**
1. **Happy path.** `connect` uses the configured URL/token. `Opened` sends `Start` with the right `deviceId`, `format`, `language`. Frames before `ready` are **not** sent. `ready` flushes them in order, then live frames follow. `stop()`: the tail frames appear in `sent` **before** the `Stop` message. Then `Finalizing`, two `partial`s (the second replaces the first), `final`, `done`, `close(1000)`, `Completed(text)`.
2. `ready` without `maxDurationMs` ⇒ `Recording.maxDurationMs == 60000`; with it ⇒ used verbatim (no clamping).
3. **Stop before ready — three variants.**
   a. *Stop after `Opened`:* state becomes `Finalizing` **immediately** (not Connecting). No audio before `ready`. On `ready`: flush, then `Stop`. Then `final`/`done` ⇒ `Completed`.
   b. *Stop **before** `Opened`* (the §2.6.0 case): `start()` → `UserStop` while Connecting → `Opened` ⇒ **assert `Start` is in `sent`**; `Finalizing` was published at the stop; `ready` ⇒ buffered audio flushed, then `Stop`; `final`/`done` ⇒ `Completed`. Without the pre-table `Opened` rule this path sends no `start` at all and dies on the server's 5 s start timeout.
   c. *Pre-open failure after a stop:* `start()` → `UserStop` while Connecting → `Failure(Unauthorized)` ⇒ **`Failed(Unauthorized)`**, not `Failed(ConnectionLost)`.
4. **Max duration and truncation.** `ready(maxDurationMs = 250)` at 16 kHz ⇒ `maxBytes = 8000`. Feed four 3200-byte frames. Assert: exactly **8000** audio bytes sent; the third binary entry is **1600** bytes (the truncation branch of §2.4 actually runs — at 300 ms it would be 9600, three whole frames, and nothing would ever be truncated); **`sent` contains no empty `ByteArray`** (the fourth frame truncates to 0 and is skipped); `Stop` sent exactly once.
5. **Stop timeout.** No `final` after 10 000 ms of virtual time ⇒ `close(1000)` + `Failed(StopTimeout)` (assert it does *not* fire at 9 999 ms). With a `final` already received ⇒ `Completed`.
6. **Ready timeout at 12 000 ms.** Before `Opened`: `cancel()` and nothing sent. After `Opened`: `Cancel` then `close(1000)`. Both ⇒ `Failed(ReadyTimeout)`, audio stopped. Overflowing the pre-ready cap does the same.
7. `Failure(Unauthorized)` ⇒ `Failed(Unauthorized)`, `connect` not retried. `Failure(HttpStatus(500))` / `Failure(Network)` ⇒ `Failed(ConnectionFailed)`. A `Failure` arriving **after** `Opened` ⇒ `Failed(ConnectionLost(null))`.
8. **Fatal server error** during Recording ⇒ `connection.cancel()`, **no further entry in `sent`**, `Failed(Server(code, msg))`. Same during Connecting (`bad_format`).
9. **Non-fatal errors.** `too_long` ⇒ `Stop` sent, `Finalizing`. An unknown non-fatal code ⇒ ignored, still `Recording`, nothing sent.
10. **Network too slow.** Queue above 2 s of bytes ⇒ `Cancel`, `close(1000)`, `Failed(NetworkTooSlow)`. Assert the *policy*, never a wall-clock latency (§5.8).
11. **Flush allowance** (`BackpressurePolicy` directly): a 5 s pre-ready flush with the queue equal to the flushed size does not trip; a queue staying above the limit past the decay does trip; once the queue drops to the limit the allowance is gone, so a later stall trips within 2 s; threshold arithmetic at 16 kHz and 48 kHz; `bytesForMillis(5)` at 44 100 Hz is **440, i.e. even** (naive maths gives 441).
12. **User cancel.** During Recording ⇒ `Cancel`, `close(1000)`, `Idle`. During Connecting before `Opened` ⇒ `connection.cancel()`, nothing sent, `Idle`.
13. **Connection closed.** During Recording ⇒ `Failed(ConnectionLost(code))`. During Finalizing after a `final` ⇒ `Completed`.
14. **Setup failures.** `audio.start` throws with `permissionDenied = true` ⇒ `Failed(PermissionDenied)`, `connect` never called; `false` ⇒ `Failed(MicrophoneUnavailable)`.
15. **Strict protocol paths.** `done` without `final` (from Recording and from Finalizing) ⇒ `Failed(ProtocolViolation)`. A second `final` is ignored. An early `final` during Recording ⇒ `Finalizing`, completing on `done`.
16. **Shutdown and strays.** `shutdown()` while active ⇒ `Cancel` + `close(1001)` + `Failed(Interrupted)`, no publish afterwards. **`shutdown()` while `audio.start()` is still in flight** — set `fake.onStartInvoked = { session.shutdown() }`, then `start()` + `runCurrent()`. `shutdown()` runs inline on the test thread: `dead` set, `audio.stop()` returns at once (the fake has published nothing yet, mirroring the real `stop()`), no connection to close, `Failed(Interrupted)` published. The in-flight `start()` then takes **either** §2.6.1 row 3 (it throws; the publish is already a no-op because `dead` is set) **or** row 4 (it returns, the handler calls `audio.stop()` and bails) — the test must not assert which. Assert only the invariants: **`connectCount == 0`** (no orphan socket) and `stopCount >= 1` (no microphone left capturing), plus the terminal state. Messages with a foreign `sessionId` are ignored; a null `sessionId` is accepted. `AudioError` during Recording ⇒ `Cancel` + `Failed(MicrophoneUnavailable)`; `AudioError` during **Finalizing** ⇒ ignored, the session still completes on `final`/`done`.
17. **Idempotence.** `stop()` three times ⇒ exactly one `Stop`. `cancel()` after `stop()` during Finalizing ⇒ one `Cancel`, state `Idle`.
18. **Loop robustness.** A `FakeConnection` whose `sendAudio` throws `IllegalArgumentException` ⇒ the throwable does **not** escape the scope; the session lands in `Failed(ProtocolViolation("internal"))` and the socket is cancelled.
---

### 4.3 Unit UI — activity, Compose screens, Tile, Complication

**Files**
- `wear/src/main/java/com/aprouxdev/vocalhome/presentation/MainActivity.kt`
- `wear/src/main/java/com/aprouxdev/vocalhome/presentation/RecordingScreen.kt`
- `wear/src/main/java/com/aprouxdev/vocalhome/presentation/SettingsScreen.kt`
- `wear/src/main/java/com/aprouxdev/vocalhome/tile/MainTileService.kt`
- `wear/src/main/java/com/aprouxdev/vocalhome/complication/MainComplicationService.kt`
- `wear/src/test/java/com/aprouxdev/vocalhome/settings/SettingsValidationTest.kt`

Library notes: `libs.versions.toml` pins `androidx.activity` / `activity-compose` at **1.8.0** and compose BOM 2025.12.00 manages **no** `activity` artifact (checked: zero `activity` entries in `compose-bom-2025.12.00.pom`), so 1.8.0 is the declared version — but the cache also holds 1.8.2, 1.10.1 and 1.13.0, so a transitive bump is possible and the exact resolved version is not pinned here. It does not matter: this plan uses only `registerForActivityResult`, `setContent` and `BackHandler`, which exist in every one of those. **Do not conclude from this note that a newer API is unavailable — re-check the resolved version first if you want one.** `lifecycle-runtime-compose` 2.10 supplies `collectAsStateWithLifecycle`. Compose Foundation (`BasicTextField`) arrives transitively as an `api` dependency of wear `compose-foundation` 1.5.6; `material-icons-core` is runtime-only, so there is no icon library on the compile classpath.

#### `MainActivity : ComponentActivity`

```kotlin
private var pendingLaunchAction: String? = null

private val permissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestMultiplePermissions()
) { result ->
    if (result[Manifest.permission.RECORD_AUDIO] == true || RecordingCommands.hasMicPermission(this)) {
        // The FGS may only start while RESUMED. Returning from the permission dialog always
        // re-runs onResume, but start straight away if we are somehow already resumed.
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) RecordingCommands.start(this)
        else pendingLaunchAction = Shortcuts.LAUNCH_START
    } else {
        RecordingStateHolder.update(RecordingState.Failed(RecordingError.PermissionDenied))
    }
}
```

`onCreate`
- `installSplashScreen()` **before** `super.onCreate` — the template's theme is `MainActivityTheme.Starting` (`parent="Theme.SplashScreen"`, `postSplashScreenTheme=Theme.DeviceDefault`) and the template forgot this call, so today the splash theme is never swapped out.
- `if (savedInstanceState == null) { pendingLaunchAction = Shortcuts.launchAction(intent); Shortcuts.consume(intent) }` — reading only on a cold start, plus `Shortcuts`' own `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` guard and the `consume` call, means a Tile- or Complication-created task **cannot** replay `start` when reopened from recents or recreated after process death.
- `if (!RecordingStateHolder.state.value.isActive) Shortcuts.requestRefresh(this)` — repairs a Tile still reading "Stop" after a process death.
- `setContent { VocalHomeApp(onRecord = ::requestStart, onStop = { RecordingCommands.stop(this) }, onCancel = { RecordingCommands.cancel(this) }, onDismiss = { RecordingStateHolder.acknowledge() }, onOpenAppSettings = ::openAppSettings) }`.
- Keep the screen on while a session runs:
  ```kotlin
  lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
          RecordingStateHolder.state.map { it.isActive }.distinctUntilChanged().collect { active ->
              if (active) window.addFlags(FLAG_KEEP_SCREEN_ON) else window.clearFlags(FLAG_KEEP_SCREEN_ON)
          }
      }
  }
  ```
  Material3's `KeepScreenOn` is `internal` (verified, `KeepScreenOn.kt:28`), so it cannot be used. The flag is bounded by `maxDurationMs`.

`onNewIntent(intent)` → `super`; `setIntent(intent)`; `pendingLaunchAction = Shortcuts.launchAction(intent)`; `Shortcuts.consume(intent)`.

`onResume` → take `pendingLaunchAction` and null it. `LAUNCH_START` ⇒ `requestStart()`; `LAUNCH_STOP` ⇒ `RecordingCommands.stop(this)`. **This is the single place the FGS is started**, which is precisely the RESUMED guarantee the microphone while-in-use rule requires. Both are idempotent, so a stale Tile label is harmless.

`requestStart()` → return if `RecordingStateHolder.state.value.isActive`; if `RecordingCommands.hasMicPermission(this)` call `RecordingCommands.start(this)`; otherwise `permissionLauncher.launch(arrayOf(RECORD_AUDIO) + if (SDK_INT >= 33 && !granted(POST_NOTIFICATIONS)) arrayOf(POST_NOTIFICATIONS) else emptyArray())`. `POST_NOTIFICATIONS` is requested opportunistically and **never blocks recording**.

`openAppSettings()` → `startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))` inside `try/catch(ActivityNotFoundException)`.

#### `VocalHomeApp` (in `RecordingScreen.kt`)

```kotlin
VocalHomeTheme {
    AppScaffold {
        val state by RecordingStateHolder.state.collectAsStateWithLifecycle()
        var showSettings by rememberSaveable { mutableStateOf(false) }
        if (showSettings) {
            BackHandler { showSettings = false }
            SwipeToDismissBox(onDismissed = { showSettings = false }) { isBackground ->
                if (isBackground) RecordingScreen(state, /* interactions disabled */)
                else SettingsScreen(onDone = { showSettings = false })
            }
        } else {
            RecordingScreen(state, onRecord, onStop, onCancel, onDismiss, onOpenAppSettings,
                onOpenSettings = { showSettings = true })
        }
    }
}
```
Verified in material3 1.5.6: the overload `SwipeToDismissBox(onDismissed: () -> Unit, modifier, state, backgroundScrimColor, contentScrimColor, backgroundKey, contentKey, userSwipeEnabled, content: @Composable BoxScope.(isBackground: Boolean) -> Unit)` exists. Settings live inside the activity so the plan needs no extra manifest entry and no extra unit file; the Wear system swipe is what `SwipeToDismissBox` implements, and `BackHandler` covers the button/gesture path at targetSdk 36.

#### `RecordingScreen`

Verified in 1.5.6: `AppScaffold`, `ScreenScaffold(scrollState: TransformingLazyColumnState, edgeButton: @Composable BoxScope.() -> Unit, …, content: @Composable BoxScope.(PaddingValues) -> Unit)`, `EdgeButton(onClick, modifier, buttonSize, enabled, colors, border, interactionSource, content: @Composable RowScope.() -> Unit)`, `EdgeButtonSize.Large`, `Button`, `FilledTonalButton`, `OutlinedButton`, `ListHeader`, `TitleCard`, `Text`, `CircularProgressIndicator(progress: () -> Float, modifier, enabled, allowProgressOverflow, startAngle, endAngle, colors, strokeWidth, gapSize)` **and** the indeterminate `CircularProgressIndicator(modifier, colors, strokeWidth, gapSize)`, `AlertDialog(visible, onDismissRequest, edgeButton: @Composable BoxScope.() -> Unit, title, modifier, icon, text, …)`, `AlertDialogDefaults.EdgeButton`, `TransformingLazyColumn`, `rememberTransformingLazyColumnState`, `rememberTransformationSpec`, `transformedHeight`, `SurfaceTransformation`.

| State | Header / body | EdgeButton | Other |
|---|---|---|---|
| `Idle` | `status_idle` | `action_record` (`EdgeButtonSize.Large`, `ic_mic`, cd `cd_start_recording`) | `FilledTonalButton` → Settings |
| `Preparing` | `status_preparing`, indeterminate `CircularProgressIndicator` | `action_stop` (disabled) | `OutlinedButton` → Cancel |
| `Connecting` | `status_connecting` + `status_speak_now` hint (audio is already being buffered, so the user may start talking), indeterminate indicator | `action_stop` — **enabled**, and tapping it is now fully specified even before the socket opens (§2.6.0/§2.6.4) | `OutlinedButton` → Cancel |
| `Recording` | `status_recording`, elapsed `mm:ss`, live `partialText` | `action_stop` (`ic_stop`, `ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError)`) | `OutlinedButton` → Cancel; **full-screen determinate ring** |
| `Finalizing` | `status_finalizing`, dimmed `partialText`, indeterminate indicator | `action_cancel` | — |
| `Completed` | `status_completed`, transcript in a `TitleCard` (or `transcript_empty`) | `action_record` | Dismiss (`action_dismiss`) → `acknowledge()`; Settings |
| `Failed` | error `AlertDialog` (below) over the idle body | — | — |

- **`TitleCard` needs an `onClick`.** Verified `Card.kt:452`: `public fun TitleCard(onClick: () -> Unit, title: @Composable RowScope.() -> Unit, modifier: Modifier = Modifier, …)` — `onClick` is the first parameter and has **no default**. The transcript card is a read-only surface, so pass `onClick = {}` explicitly (or use `Card`, whose shape is the same); do not stall looking for a non-clickable overload.
- **Time-limit ring.** `Recording` wraps the `ScreenScaffold` in a `Box` and draws `CircularProgressIndicator(progress = { (elapsed / maxDurationMs).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxSize().padding(2.dp))` behind it.
- **Elapsed time** is ticked locally, never pushed through the StateFlow: `produceState` / `LaunchedEffect` with `delay(500)` recomputing `SystemClock.elapsedRealtime() - startedAtElapsedMs`, formatted with `elapsed_format`.
- **Haptics.** `LaunchedEffect(sessionId, state::class)` → `LocalHapticFeedback.current.performHapticFeedback(HapticFeedbackType.Confirm)` when entering `Recording` and `Completed`, `HapticFeedbackType.Reject` on `Failed`. Verified: both exist on `HapticFeedbackType.Companion` in compose-ui 1.10.
- **Failed** uses `AlertDialog(visible = true, onDismissRequest = onDismiss, edgeButton = { AlertDialogDefaults.EdgeButton(onClick = primaryActionFor(error)) { Text(labelFor(error)) } }, title = { Text(stringResource(status_failed)) }, icon = { Icon(painterResource(ic_stop), null) }, text = { Text(errorText(error)) })`. The primary action is **Settings** for `Unauthorized`, `InvalidSettings` and `ConnectionFailed`; **Open app settings** for `PermissionDenied`; **Retry** (`acknowledge()` then `onRecord()`) otherwise.

**Exhaustive error mapping** (one `when` in this file; every scaffold case must appear):

| `RecordingError` | String |
|---|---|
| `PermissionDenied` | `error_permission_denied` |
| `MicrophoneUnavailable` | `error_microphone_unavailable` |
| `ForegroundNotAllowed` | `error_foreground_not_allowed` |
| `InvalidSettings(problem)` | `settings_error_url_empty` / `_url_invalid` / `_url_cleartext` / `_token_invalid` / `_language_invalid` — the exact string the settings screen shows for the same problem |
| `Unauthorized` | `error_unauthorized` |
| `ConnectionFailed` | `error_connection_failed` |
| `ReadyTimeout` | `error_ready_timeout` |
| `Server(code, _)` | `error_server` formatted with `code` |
| `NetworkTooSlow` | `error_network_too_slow` |
| `StopTimeout` | `error_stop_timeout` |
| `ConnectionLost` | `error_connection_lost` |
| `ProtocolViolation` | `error_protocol` |
| `Interrupted` | `error_interrupted` |

#### `SettingsScreen(onDone)`

- `val repo = remember { SettingsRepository.get(context) }`. **Read the stored values off the composition thread**: `val loaded by produceState<BackendSettings?>(null, repo) { value = withContext(Dispatchers.IO) { repo.load() } }` and likewise for `repo.deviceId()`. Both take a lock and hit SharedPreferences, and `deviceId()` may `apply()` a freshly generated UUID; doing that during composition is avoidable jank on a watch. Show the indeterminate `CircularProgressIndicator` until `loaded != null`, then seed the `rememberSaveable` fields from it.
- `ListHeader(settings_title)`, then three labelled `androidx.compose.foundation.text.BasicTextField`s inside styled `Box`es:
  - URL — `KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done)`, `singleLine = true`, `textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface)`, `cursorBrush = SolidColor(MaterialTheme.colorScheme.primary)`;
  - token — same plus `PasswordVisualTransformation()`;
  - language — `settings_language_label` makes the blank-means-server-default behaviour explicit.
- Device ID shown read-only.
- `FilledTonalButton(action_reset_defaults)` → `repo.resetToDefaults()` (off Main) and reload the fields.
- EdgeButton `action_save`, enabled when `SettingsRepository.validate(draft, repo.allowCleartext) == null`; the current problem's `settings_error_*` string is shown inline otherwise. On save: `repo.save(draft)` (off Main), then the confirmation:
  ```kotlin
  val savedText = stringResource(R.string.settings_saved)          // hoisted: the lambda below
  val curvedStyle = ConfirmationDialogDefaults.curvedTextStyle      // is NOT @Composable
  SuccessConfirmationDialog(
      visible = showSaved,
      onDismissRequest = onDone,
      curvedText = { confirmationDialogCurvedText(savedText, curvedStyle) },
  )
  ```
  Verified `ConfirmationDialog.kt:330` — `SuccessConfirmationDialog(visible, onDismissRequest, curvedText: (CurvedScope.() -> Unit)?, …)`: `curvedText` has **no default** and `null` renders no text at all, which would leave `R.string.settings_saved` an orphan resource. `CurvedScope.confirmationDialogCurvedText(text: String, style: CurvedTextStyle)` is at `ConfirmationDialog.kt:536` and is what the KDoc recommends; `ConfirmationDialogDefaults.curvedTextStyle` is a `@Composable get()`, so it and `stringResource` must both be read **outside** the non-composable `curvedText` lambda.

Wear M3 1.5.6 has no `TextField` and `androidx.wear:wear-input` is not a dependency, so `BasicTextField` is the only option. This is why the defaults live in `BuildConfig`.

#### `MainTileService : TileService`

Verified: `onTileRequest(RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile>`, `onTileResourcesRequest`, `requestParams.deviceConfiguration`, `TimelineBuilders.Timeline.fromLayoutElement`, `materialScope(context, deviceConfiguration, …) { }`, `MaterialScope.primaryLayout(mainSlot, titleSlot, bottomSlot, labelForBottomSlot, onClick, margins)`, `MaterialScope.textEdgeButton(onClick: Clickable, modifier: LayoutModifier, colors: ButtonColors, labelContent: MaterialScope.() -> LayoutElement)`, `MaterialScope.text(text: LayoutString, modifier, typography, …, maxLines, …)`, `String.layoutString`, `androidx.wear.protolayout.modifiers.clickable(action: Action, id: String?, …): Clickable`, `LayoutModifier.contentDescription(String, DynamicString?)`, and **`ActionBuilders.launchAction(ComponentName)`, `ActionBuilders.launchAction(ComponentName, Map<String, AndroidExtra>)` and `ActionBuilders.stringExtra(String)` all exist in protolayout 1.3.0** (read directly from `ActionBuilders.java` in the sources jar), so no raw-builder fallback is needed.

```kotlin
val active = RecordingStateHolder.state.value.isActive
val action = ActionBuilders.launchAction(
    ComponentName(context, MainActivity::class.java),
    mapOf<String, ActionBuilders.AndroidExtra>(
        Shortcuts.EXTRA_LAUNCH_ACTION to ActionBuilders.stringExtra(
            if (active) Shortcuts.LAUNCH_STOP else Shortcuts.LAUNCH_START
        )
    ),
)
materialScope(context, requestParams.deviceConfiguration) {
    primaryLayout(
        titleSlot = { text(context.getString(R.string.app_name).layoutString) },
        mainSlot = {
            text(
                context.getString(if (active) R.string.tile_state_active else R.string.tile_state_idle).layoutString,
                typography = Typography.BODY_MEDIUM,
                maxLines = 3,
            )
        },
        bottomSlot = {
            textEdgeButton(
                onClick = clickable(action = action, id = if (active) "stop" else "record"),
                modifier = LayoutModifier.contentDescription(
                    context.getString(if (active) R.string.cd_stop_recording else R.string.cd_start_recording)
                ),
            ) { text(context.getString(if (active) R.string.action_stop else R.string.action_record).layoutString) }
        },
        onClick = clickable(action = ActionBuilders.launchAction(ComponentName(context, MainActivity::class.java)), id = "open"),
    )
}
```
Text only, so there are no image resources and `RESOURCES_VERSION` stays `"0"`. Keep the `@Preview` + `TilePreviewData` functions, rendering the idle layout. There is no freshness interval: refresh is push-only, from `Shortcuts.requestRefresh`.

#### `MainComplicationService : SuspendingComplicationDataSourceService`

Verified in 1.2.1: `suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData?`, `getPreviewData(type)`, `request.complicationType`, `ShortTextComplicationData.Builder(text, contentDescription).setMonochromaticImage(…).setTapAction(PendingIntent?)`, `MonochromaticImageComplicationData.Builder(image, contentDescription).setTapAction(…)`, `MonochromaticImage.Builder(Icon)`, `PlainComplicationText.Builder`, `NoDataComplicationData`.

- `active = RecordingStateHolder.state.value.isActive`.
- `tap = PendingIntent.getActivity(this, if (active) Shortcuts.REQUEST_COMPLICATION_STOP else Shortcuts.REQUEST_COMPLICATION_START, Shortcuts.openAppIntent(this, if (active) Shortcuts.LAUNCH_STOP else Shortcuts.LAUNCH_START), FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT)`. The distinct request codes are load-bearing: `PendingIntent` identity ignores extras, so without them both variants would collapse into one.
- `icon = MonochromaticImage.Builder(Icon.createWithResource(this, if (active) R.drawable.ic_stop else R.drawable.ic_mic)).build()`.
- `when (request.complicationType)`: `SHORT_TEXT` ⇒ `complication_text_record` / `complication_text_stop` + icon + content description + `tap`. **`MONOCHROMATIC_IMAGE`** ⇒ icon + description + `tap` — the enum constant name is correct even though the manifest spells the same type `ICON` (§3.11). Anything else ⇒ `NoDataComplicationData()`.
- **`getPreviewData(type)` must reuse the same `when (type)`** and return the idle variants with `tapAction = null`, `null` for anything else. It is not a formality: `ComplicationDataSourceService.kt:622` does `require(dataType == ComplicationType.NO_DATA || dataType == expectedDataType)` and line 627 `require(complicationData.validTimeRange == TimeRange.ALWAYS)`, so returning a `SHORT_TEXT` preview for a `MONOCHROMATIC_IMAGE` request throws inside the complication picker. Since the manifest now advertises both types, both branches are reachable.

#### UI test

**`SettingsValidationTest`** — pure JVM, over `SettingsRepository.validate`, JUnit 4 assertions only:
- `ws://10.0.2.2:8080/ws/audio` with `allowCleartext = true` ⇒ null; **the same URL with `allowCleartext = false` ⇒ `CLEARTEXT_NOT_ALLOWED`**, not a misleading "can't reach the server" at runtime.
- `wss://example.com/ws/audio` ⇒ null in both modes.
- `""` ⇒ `EMPTY_URL`; `http://x/y`, `ws://`, `"foo"`, `"ws:// bad"` ⇒ `INVALID_URL`; surrounding whitespace is trimmed.
- Token containing `\n` or `é` ⇒ `INVALID_TOKEN`; a normal ASCII token ⇒ null.
- Language `""` ⇒ null; `fr-FR` and `en` ⇒ null; `fr_FR` and `f` ⇒ `INVALID_LANGUAGE`.

Compose and Tile layouts have no JVM tests in v1; they are covered by the device pass in §7.3.

---

### 4.4 Integration step (single agent, after the three units)

1. `./gradlew :wear:assembleDebug :wear:testDebugUnitTest`; fix compile errors (expected to be import-level only) and confirm the MockWebServer call shapes. If the test classpath cannot be resolved offline, exclude `OkHttpTranscriptionClientTest` wholesale (it is deliberately a single file) and record it as outstanding.
2. Delete `hello_world` from `strings.xml` once `grep -rn hello_world wear/src` is empty. `settings_saved` is **not** an orphan — it is rendered by the `SuccessConfirmationDialog` in §4.3.
3. `grep -rn "android\." wear/src/main/java/com/aprouxdev/vocalhome/net/ wear/src/main/java/com/aprouxdev/vocalhome/recording/RecordingSession.kt` must return nothing.
4. Confirm no unit touched a file outside its list, and apply any `SCAFFOLD-CHANGE-REQUEST`.
5. Confirm the three UI FQNs are unchanged. (`OkHttpTranscriptionClient()`'s no-arg constructibility no longer needs a manual check — the scaffold compile proved it, and NET only replaced the body.)
6. Confirm the complication manifest still says `SHORT_TEXT,ICON`. This is the one place a well-meaning "fix" to `MONOCHROMATIC_IMAGE` would silently break a user-facing trigger; the manifest comment explains why.
7. Optional: regenerate `tile_preview.png`.
---

## 5. Platform specifics

### 5.1 Microphone foreground service rules (API 30 → 36)

- **API 30 (the Wear OS floor).** Background mic access needs an FGS with `foregroundServiceType="microphone"` **started while the app was visible**. Otherwise `AudioRecord` silently delivers zeros.
- **API 31.** `startForegroundService` from the background throws `ForegroundServiceStartNotAllowedException` (a subclass of `IllegalStateException`). Service notifications are deferred up to 10 s unless `FOREGROUND_SERVICE_IMMEDIATE` is set — it is. Notification trampolines are banned, so the content intent opens the activity directly.
- **API 33.** `POST_NOTIFICATIONS` is a runtime permission. Requested alongside `RECORD_AUDIO`; if denied, the FGS still runs but the notification and Ongoing chip are hidden. **Recording is never blocked by it.**
- **API 34+.** `foregroundServiceType` plus `FOREGROUND_SERVICE_MICROPHONE` are mandatory (both declared). `startForeground(…, TYPE_MICROPHONE)` throws `SecurityException` when `RECORD_AUDIO` is not granted *at that moment* or the app is not eligible for while-in-use access — hence the activity pre-check, the service re-check, and the `catch`.
- **API 35.** A `PendingIntent` creator no longer grants background-activity-launch rights by default. Complication taps are sent by the visible watch face and Tile `LaunchAction`s by the SysUI renderer, so both launch with the **sender's** foreground status and work.
- **API 36.** Predictive back is on by default at targetSdk 36 and `onBackPressed` is no longer called — nothing overrides it; `BackHandler` + `SwipeToDismissBox` cover the settings screen.
- **Consequence for shortcuts.** A Tile or Complication **must not** start the service: a `LoadAction` handler or `PendingIntent.getForegroundService` would run from the background and fail the while-in-use check. Both launch `MainActivity`, which starts the FGS from `onResume`.
- **`startService`, not `startForegroundService`.** The service legitimately bails out (permission revoked between check and call, invalid URL). With `startForegroundService` every such path would crash with `ForegroundServiceDidNotStartInTimeException`. A plain `startService` from a resumed activity is allowed, and the service promotes itself once its checks pass.
- **FGS time limits.** The API 35 `dataSync`/`mediaProcessing` timeouts do not apply to `microphone`, and a session is at most 60 s + 10 s. `START_NOT_STICKY` means no restart after a kill.
- **Residual race.** `RECORD_AUDIO` revoked between the check and `startForeground` surfaces as the caught `SecurityException` → `Failed(ForegroundNotAllowed)`. Accepted.

### 5.2 Permissions

- `RECORD_AUDIO` via `ActivityResultContracts.RequestMultiplePermissions`. A denial — including a permanent one, which returns denied immediately — becomes `Failed(PermissionDenied)` whose dialog offers **Open app settings**.
- `POST_NOTIFICATIONS` requested opportunistically, best-effort, never blocking.
- Revocation mid-session: `AudioRecord` throws `SecurityException`, mapped to `Failed(PermissionDenied)`.

### 5.3 OngoingActivity

- Built on the FGS notification and `apply(context)`-ed onto the builder **before** `builder.build()` and `startForeground`. Static icon and touch intent are both set explicitly.
- `Status.StopwatchPart(startedAtElapsedMs)` is assumed to be on the `SystemClock.elapsedRealtime()` base, so the chip ticks by itself at no update cost. wear-ongoing 1.1.0 ships no sources jar, so this is the one API claim the cache cannot settle — §7.1 risk 7 and the device pass.
- The `#name#` template syntax of `ongoing_status_recording` **is** confirmed: `javap -c androidx.wear.ongoing.Status` shows `processTemplate` scanning for the literal `"#"` delimiter.
- The chip on the watch face and in recents is how the user returns to the app after the screen goes off. Because the notification is rebuilt on every phase change (§4.2), the chip text never goes stale.

### 5.4 Tile and Complication refresh

- Tile: `TileService.getUpdater(ctx).requestUpdate(MainTileService::class.java)`. Complication: `ComplicationDataSourceUpdateRequester.create(ctx, ComponentName(ctx, MainComplicationService::class.java)).requestUpdateAll()`. Both wrapped in `try/catch(RuntimeException)` inside `Shortcuts.requestRefresh` so an uninstalled surface can never break a session.
- Called only when `isActive` flips, plus once on app launch when idle. The system rate-limits both; no update is pushed per `partial`.
- Labels can therefore be stale — which is why the actions are **explicit `start`/`stop`, never a toggle**: a stale tap is a no-op that just opens the app, whereas a toggle could stop a recording the user meant to start.
- `SUPPORTED_TYPES` uses **tag names**, not enum names (`ICON`, not `MONOCHROMATIC_IMAGE`) — §3.11. Getting that wrong silently removes the complication from the picker or from every non-`SHORT_TEXT` slot, i.e. removes one of the three required triggers.

### 5.5 AudioRecord

- Source `VOICE_RECOGNITION` (ASR-tuned, no AGC/noise suppression) then `MIC`; rates 16000 → 48000 → 44100, each screened by `getMinBufferSize`, `STATE_INITIALIZED` and `RECORDSTATE_RECORDING`.
- 100 ms frames read with the blocking `read(byte[], int, int)` on a dedicated `THREAD_PRIORITY_URGENT_AUDIO` thread; `release()` only on that thread.
- The probe runs **outside** the capture object's lock and publishes record/thread under it at the very end, so a `stop()` arriving from `onDestroy` during the probe neither blocks Main nor leaves a started `AudioRecord` unowned (§4.2).
- Since Android 10 a higher-priority capture (Assistant hotword, a call) can silence ours, giving silent audio with no error. Nothing detects it in v1 — a risk; `isClientSilenced` handling is a follow-up.
- On the emulator, enable "Virtual microphone uses host audio input".

### 5.6 Wake lock

`PARTIAL_WAKE_LOCK`, non-reference-counted, acquired with a 10-minute timeout, released in `finish()` / `onDestroy()`. AudioFlinger keeps the audio path awake only while capturing; `Finalizing` (up to 10 s with the mic closed) and slow screen-off flushes still need the CPU for network I/O. FGS processes retain network access in Doze.

### 5.7 Ambient mode and screen off

- No `AmbientLifecycleObserver`: `androidx.wear:wear` is not on the main classpath and wear compose-foundation 1.5.6 has no `AmbientAware` (checked).
- `FLAG_KEEP_SCREEN_ON` is set only while `isActive`, bounded by `maxDurationMs`, so partials stay visible for a normal session.
- If the screen still goes off, the activity stops but the FGS keeps capturing and streaming. On return the UI rebuilds from the holder, and a `Completed` result is still there.
- Battery: no periodic Tile/Complication updates, one shared `OkHttpClient`, no permessage-deflate on PCM, the capture thread ends with the session, the service stops immediately on the terminal state.

### 5.8 Network

- A standalone Wear app uses whatever default network the system provides: Wi-Fi, LTE, or the phone's Bluetooth proxy. Wear may switch from Wi-Fi to the proxy when the screen turns off.
- 16 kHz PCM16 is 256 kbit/s — fine on Wi-Fi/LTE, borderline over the Bluetooth proxy. The 2 s queue rule turns that into a clean, explicit `NetworkTooSlow` error instead of an unbounded backlog.
- **`queueSize()` measures OkHttp's own writer queue, not the socket.** It counts bytes enqueued in OkHttp and not yet handed to the kernel; on Android the kernel send buffer alone is typically hundreds of KB, i.e. several seconds of 16 kHz PCM at 32 KB/s. Real network lag can therefore build well past the nominal 2 s before `queueSize()` moves, so `NetworkTooSlow` fires later than 2 s of wall-clock lag. This is the faithful reading of the protocol's "the client monitors its outgoing queue" and is the intended v1 behaviour — **not a bug to file later**. CORE's tests assert the *policy* (a queue above the threshold trips), never a latency.
- Relatedly, the `cancel` frame on that path is best effort and usually loses to the 2 s hard cancel (§2.6.3, §6). The backend should treat an abrupt disconnect as the real signal (§7.2 Q3).
- **No `ConnectivityManager` pre-flight check.** On Wear, `activeNetwork` is briefly null across Bluetooth-proxy transitions, so a pre-check produces false "no network" failures. OkHttp's own `ConnectFailed` already covers the real case, with a real message.
- Release builds block `ws://` twice over: `usesCleartextTraffic=false` in the manifest (OkHttp then fails with `UnknownServiceException`) and `SettingsRepository.validate`, which rejects the URL up front with a precise message.

---

## 6. Protocol conformance checklist

| Requirement (`docs/websocket-protocol.md`) | Implemented by | Test |
|---|---|---|
| Configurable `ws(s)://…/ws/audio`; release uses `wss://` | `SettingsRepository` (BuildConfig defaults + `validate`), `SettingsScreen`, manifest cleartext placeholder | UI validation test |
| `Authorization: Bearer <token>` on the upgrade | NET `connect` (header omitted when blank) | NET #1 |
| HTTP 401 on auth failure, no WebSocket | NET `onFailure(response.code == 401)` → `ConnectionFailure.Unauthorized`; §2.6.0 maps it to `Failed(Unauthorized)` **in every active state while `!socketOpen`**, so a 401 landing after the user pressed Stop is still reported as a bad token, not "connection lost" | NET #2, CORE #7, #3c |
| One recording = one connection, no reconnect/resume | `RecordingSession` is single-use and calls `connect` once; service is `START_NOT_STICKY` | CORE #7 |
| Client pings every 15 s | `pingInterval(15 s)`; a missed pong surfaces as `onFailure` → `ConnectionLost` | NET #9 |
| **`start` first, exactly once, within 5 s of the upgrade** | §2.6.0: a single `Opened` rule, guarded by `!startSent && sendAllowed` and **independent of the published state**, so `start` goes out even when the user has already pressed Stop and the session shows `Finalizing` | CORE #1, **#3b** |
| `start` fields: `protocolVersion` 1, UUID v4 `sessionId`, persisted random `deviceId`, `format`, optional `language` | `ProtocolCodec.encode`, `UUID.randomUUID`, `SettingsRepository.deviceId()` (+ `allowBackup=false`), `languageOrNull` | NET #1–#3, CORE #1 |
| `pcm_s16le`, `channels: 1`, 16 kHz preferred, 44.1/48 kHz fallback | `AudioRecordCapture` rate/source loop; `PcmFormat`; codec | CORE #1 |
| Text frames are JSON with `type`; unknown fields ignored; binary is audio only | `ProtocolCodec` (unknown type/fields dropped); NET ignores inbound binary | NET #5–#8 |
| Audio frames have an **even** byte count, ~100 ms | `PcmFormat.frameSizeBytes`; `bytesForMillis` rounds to a whole sample; even truncation of the tail and of the max-duration frame; **zero-length truncations are skipped**; NET guards with `require(frame.isNotEmpty() && frame.size % 2 == 0)` | CORE #4, #11; NET #4 |
| **Audio only after `ready`**; earlier audio buffered and flushed in order | The single audio rule of §2.4 + `preReady` deque | CORE #1, #3 |
| **`stop`: no audio follows** | Same rule (`stopSent` gate) + `beginStop`, whose `audio.stop()` returns only once the tail is queued ahead of `FinishStop` | CORE #1, #3 |
| After `stop`, wait 10 s for `final` + `done`, then close 1000 | Done timer (`STOP_TIMEOUT_MS` + queued-audio allowance ≤ 16 s, A16) → `close(1000)` | CORE #5 |
| `cancel`: no `final` expected, session ends | `teardownCancel` (`Cancel` + `close(1000)`) → `Idle` | CORE #12 |
| `ready.maxDurationMs` (default 60000); client auto-stops when reached | `maxBytes` from the server value verbatim, counted in audio bytes; auto `beginStop` | CORE #2, #4 |
| `partial` **replaces** the previous one | `partialText = text` | CORE #1 |
| Exactly one `final`, after `stop` | First `final` wins, later ones ignored; `done` without one is a `ProtocolViolation` | CORE #15 |
| `error{code, message, fatal}`; `sessionId` may be absent | Codec (nullable `sessionId`, `fatal` defaults to `code != too_long`); the session accepts a null `sessionId` and drops foreign ones | NET #6–#7, CORE #16 |
| **After a fatal error the client sends nothing else** | `sendAllowed = false` + `connection.cancel()` — no frame of any kind, not even a close frame; §2.6.0's `Opened` rule is itself guarded by `sendAllowed`, so a socket opening after a fatal error sends no `start` either | CORE #8 |
| `too_long` is non-fatal; `final` + `done` still arrive | → `beginStop` → `Finalizing`, waits for `final`/`done` | CORE #9 |
| `done` ends the session; close 1000 | → `close(1000)` → `Completed`; NET echoes the server's close in `onClosing` | CORE #1, NET #3 |
| Close 1001 when the app/service is destroyed mid-session | `onDestroy` → `session.shutdown()` → `close(1001)` | CORE #16 |
| Server closes 1008 / 1011 are handled | NET `onClosed(code)` → `Failed(ConnectionLost(code))`, or `Failed(Server)` when the `error` arrived first | CORE #13 |
| More than ~2 s of audio pending ⇒ `cancel` + "network too slow" | `BackpressurePolicy` on `queuedBytes()` → `Cancel` + `close(1000)` → `Failed(NetworkTooSlow)` → `error_network_too_slow`. **Caveat for the backend team:** the `cancel` frame is enqueued behind the very backlog that tripped the check (OkHttp's queue is FIFO), so `close()`'s 2 s hard cancel normally kills the socket first and what the server observes is an abrupt disconnect, not `cancel`. `queueSize()` also only sees OkHttp's queue, not the kernel buffer, so the trip point lags the nominal 2 s (§5.8). | CORE #10, #11 |
---

## 7. Risks, open questions, out of scope

### 7.1 Risks

1. **MockWebServer and `org.json` jars are not in the Gradle cache** (only `.pom`/`.module` — re-confirmed). The MockWebServer call shapes in §4.1 are standard 4.x usage but were not `javap`-verified, and the first `:wear:testDebugUnitTest` needs network access. Mitigations: the orchestrator resolves `testDebugUnitTestRuntimeClasspath` during the scaffold step (§3) so a network problem surfaces before three agents spend a cycle, and `OkHttpTranscriptionClientTest` is deliberately one file so it can be excluded wholesale if the integration step must run offline.
2. **Complication tap launches** depend on watch-face/SysUI background-activity-start behaviour on API 34+. It is the standard pattern, but it must be confirmed on a real device and on an API 36 emulator. Same for the Tile `LaunchAction`.
3. **Text entry on a watch.** `BasicTextField` + IME works but typing a long URL or token is painful, and IME behaviour varies by OEM. `BuildConfig` defaults are the primary path; `RemoteInput`/`wear-input` or phone provisioning is a follow-up.
4. **Bluetooth-proxy bandwidth.** `NetworkTooSlow` may be common on the proxy. That is the protocol's intended behaviour; the real fix is Opus (v2) or requesting Wi-Fi. Note the trip point lags the nominal 2 s (§5.8).
5. **Silenced capture.** Another app holding the mic yields silence with no error, so the server transcribes nothing and the UI shows `transcript_empty`.
6. **Token storage** is plain app-private `SharedPreferences`. Mitigated by `allowBackup=false`; `EncryptedSharedPreferences` is deprecated, so Keystore-backed storage is a follow-up.
7. **`Status.StopwatchPart` time base** is taken to be `elapsedRealtime` (as in the official sample). wear-ongoing 1.1.0 ships **no sources jar**, so the cache cannot settle it: `javap` confirms the constructors `StopwatchPart(long)`/`(long,long)`/`(long,long,long)` and that rendering goes through `TimerStatusPart.getText(Context, long timeNowMillis)` — the clock is supplied by the renderer, not read internally — which makes the assumption plausible but unproven. **Stays on the device-pass checklist** (§7.3): verify the chip counts up correctly.
8. **`shutdown()` publish race.** *(Corrected by A19.)* The original premise — "a nanosecond window lets the loop publish one last state after `dead` is set; both outcomes are terminal, so it is benign" — was wrong: the loop also publishes `Connecting`/`Recording`/`Finalizing`, and an active state landing after `Failed(Interrupted)` would wedge the holder once the service is gone. `publish()`'s check-then-write and `shutdown()`'s `dead` CAS are now serialised by one lock, so the window no longer exists. `shutdown()` also blocks Main for up to ~1 s in `Service.onDestroy` — bounded and inside the ANR budget, accepted deliberately (§2.6.5).
9. **Exported `MainActivity`.** Any app can launch it with `extra=start`. The recording is visible and uses the user's own permission, and the Tile renderer needs the export, so this is accepted.
10. **`StateFlow` conflation** means the service's Main collector may not observe every phase (§4.2). Benign by construction, but `lastPhase`/`wasActive` bookkeeping must not assume otherwise.

### 7.2 Open questions for the backend team

1. Does `maxDurationMs` count audio buffered before `ready`? The client counts `sentBytes`, i.e. everything actually put on the wire, pre-ready audio included once flushed. (`capturedBytes` is logged separately so this can be answered from a trace if the server disagrees.)
2. Is a `stop` sent after a non-fatal `too_long` accepted? The client sends it; it should be harmless.
3. **Is a TCP disconnect without `stop`/`cancel` treated as a cancel with no transcript kept?** This is the real "network too slow" contract: the client's `cancel` frame is best effort and usually loses to the hard close (§2.6.3, §5.8, §6).
4. Is an empty `final.text` the correct answer for silence? The client shows "Nothing was recognised".
5. Are 44.1 kHz and 48 kHz genuinely accepted, or will they draw a fatal `bad_format`? The spec says *should*.
6. Is `fatal` always present on `error`? The client defaults it to `code != "too_long"`.
7. Maximum message size and ping/pong tolerance on any proxy in front of the backend.

### 7.3 Device pass (integration agent, API 34 and API 36 emulators)

Record from the app, the Tile and the Complication; **add the complication to a `SHORT_TEXT` slot and to an icon-only slot** to confirm the `ICON` manifest tag works and the picker lists the data source; deny the permission; wrong token (401); backend down; kill the backend mid-stream; throttle the network until `NetworkTooSlow`; **press Stop while the screen still says "Connecting…"** and confirm a transcript still arrives (the §2.6.0 `Opened` path); swipe the app away while recording; turn the screen off mid-session and return via the Ongoing chip — **confirm the chip's stopwatch counts up from 0, which is the only check for risk 7**; relaunch from recents a task created by a Tile tap and confirm **no** recording starts.

### 7.4 Review findings → where each is fixed

| Finding | Fix |
|---|---|
| **BLOCKING — `SUPPORTED_TYPES` used the enum name `MONOCHROMATIC_IMAGE` instead of the manifest tag `ICON`** | **Confirmed** against `watchface-complications-data-source-1.2.1-sources.jar` (`ComplicationDataSourceService.kt`, "Manifest requirements": `MonochromaticImageComplicationData` → tag `ICON`; documented example `RANGED_VALUE,SHORT_TEXT,ICON`). §3.11 now emits `SHORT_TEXT,ICON` with a comment explaining tag-name ≠ enum-name; §4.3 keeps the Kotlin `when` on `ComplicationType.MONOCHROMATIC_IMAGE` (constant confirmed with `javap`); §4.4 item 6 and §7.3 guard against a regression. |
| **BLOCKING — the `Finalizing` table had no `Opened` row, so stop-before-ready never sent `start`** | **Confirmed** by reading §2.6: `Connecting`/`UserStop` went to `Finalizing` without `beginStop`, `startSent` stayed false, and the sole `startSent = true` writer was the `Connecting`/`Opened` row, which `Finalizing` did not have; the catch-all covered non-active states only. §2.6.0 now holds **one** `Opened` rule that runs in every active state and is keyed on `!startSent`, so the stop-before-open path sends `start`, gets `ready`, flushes and sends `stop` normally. CORE test #3b covers it end to end. |
| **BLOCKING — the same hole also misclassified pre-open transport failures, and active states had no default rule** | **Confirmed.** §2.6.0 adds a `Failure` rule guarded by `!socketOpen` that maps `Unauthorized`/`HttpStatus`/`Network` exactly as `Connecting` did, in every active state — so a 401 after a Stop is still `Failed(Unauthorized)` (§6 conformance row, CORE test #3c). The per-state `Closed`/`Failure` rows now handle only the post-open case (`ConnectionLost`). §2.6.0 also states the missing default explicitly: any unlisted event in an active state is logged and ignored. |
| Finalizing had no `AudioError` row | §2.6.4 adds one: log and ignore — `beginStop`'s `audio.stop()` has already returned, so the tail is out and a late read failure must not abort a session one message from a transcript. Covered by CORE test #16. |
| `TitleCard` has no default `onClick` | §4.3 pins `onClick = {}` (verified `Card.kt:452`). |
| `shutdown()` performs a bounded ~1 s join on Main | §1.4, §2.6.5, §7.1 risk 8 state it explicitly and accept it. Deliberately **not** fixed by adding a `joinMillis` parameter: that would change a compile-verified scaffold interface and force every CORE fake to match, for no behavioural gain. |
| `settings_saved` was declared but never rendered | §4.3 renders it with `confirmationDialogCurvedText(savedText, curvedStyle)` (verified `ConfirmationDialog.kt:536` and `:330`), hoisting both `stringResource` and the `@Composable` style out of the non-composable lambda. §4.4 item 2 no longer treats it as an orphan. |
| `getPreviewData` must keep the same type switch | §4.3 spells it out, with the two `require`s at `ComplicationDataSourceService.kt:622/627` as the reason. |
| CORE test #4 did not exercise the truncation branch | §4.2 test #4 uses `maxDurationMs = 250` (`maxBytes = 8000`), so the third frame truncates to 1600 and the fourth truncates to 0 and is skipped — one test now covers both truncation and the zero-length guard. |
| Max duration could emit a zero-length binary frame | §2.4 skips a zero-length truncation; NET's guard becomes `require(frame.isNotEmpty() && …)`; the scaffold KDoc says "even, NON-ZERO"; NET test #4 and CORE test #4 assert it. |
| `audio.stop()` racing an in-flight `audio.start()`; orphan socket on a cancelled scope | §3.3 KDoc pins the contract; §4.2 implements it (probe outside the lock, publish under it, self-release when `stopped` won); §2.6.1 adds the loop-side `if (dead) { audio.stop(); return }` **before `connect()`**; CORE test #16 asserts `connectCount == 0` and the mic released. |
| The session loop had no exception handler | §2.6.5 + §4.2: the loop body is `try/catch(CancellationException → rethrow)/catch(Throwable → teardownCancel + Failed(ProtocolViolation("internal")))`. CORE test #18. |
| The service's state collector never completed; two collectors were possible | §4.2 uses `transformWhile { emit(it); it.isActive }` (verified non-experimental in coroutines 1.10.2), keeps the `Job` in `collectorJob`, cancels it at the top of `startSession()`, and resets `lastPhase`/`wasActive` in `finish()`. |
| `OkHttpTranscriptionClient` was a cross-unit type outside the frozen scaffold | §3.2 scaffolds it as a stub; the scaffold compile now *proves* `OkHttpTranscriptionClient()` is constructible (`javap` output quoted), and §4.4 item 5 drops the manual check. |
| `queueSize()` only sees OkHttp's queue | §5.8 says so, and CORE tests #10/#11 assert policy, not latency. |
| `capturedBytes` was defined but unused | §2.2 now says it is diagnostics-only, that **no** transition reads it, and what it is for (§7.2 Q1). |
| `SettingsRepository` did synchronous disk I/O on the calling thread | §3.6 KDoc says callers must be off Main; §4.2 warms the singleton on the session dispatcher in `onCreate`; §4.3 reads through `produceState` + `Dispatchers.IO`. |
| Test assertion API unpinned; `kotlin.test` is not on the classpath | §3.12 rule 3 pins JUnit 4 only, with the evidence (build file declares no kotlin-test; coroutines-test brings only core + stdlib). |
| `cancel` will rarely reach the server on the NetworkTooSlow path | §2.6.3, §5.8, §6 and §7.2 Q3 all say the frame is best effort and the abrupt close is the real contract. |
| MockWebServer/`org.json` jars absent — pre-fetch | §3 has the orchestrator resolve the test classpath during the scaffold step; §7.1 risk 1 and §4.4 item 1 carry the fallback. |
| `StateFlow` conflation can skip a phase | §4.2 note + §7.1 risk 10. |
| "androidx.activity resolves to 1.8.0" | **Not accepted as stale.** `gradle/libs.versions.toml` pins `activity = "1.8.0"` and `activityCompose = "1.8.0"`, and `compose-bom-2025.12.00.pom` contains **zero** `activity` entries, so the BOM cannot bump it; the 1.10.1/1.13.0 copies in the cache belong to other projects. The note was nonetheless reworded in §4.3 to state that the *resolved* version is not pinned by this plan and that a unit wanting a newer API should re-check rather than assume — which is the useful half of the suggestion. |
| *(findings from earlier drafts, all still fixed in this one)* `pingIntervalMillis()` function form → §4.1 test #9 (property form); session loop on Main → §1.4 (`Dispatchers.IO.limitedParallelism(1)`); `language` forced to the device locale → §3.6 (validated BCP-47 setting, blank = omit); `READY_TIMEOUT_MS` equal to the connect timeout → §3.1 (12 s, invariant documented); `ws://` accepted in release → §3.6 (`CLEARTEXT_NOT_ALLOWED`); `allowBackup="true"` → §3.11; no `Preparing` state → §3.4 CAS + §4.2 `repairStale()`; lenient `done`-without-`final` → §2.6 `ProtocolViolation`; wrong `singleTop` rationale → §3.11; `PendingIntentCompat` nullability → §4.2 (platform API); "no `launchAction()` helper" → §4.3 (both overloads exist); clamped `maxDurationMs` → §4.2 (verbatim); launch extras replayed from recents → §3.7 `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`; clipped trailing speech → §3.3/§2.5 (tail queued before `stop`); `stopSelf()` without a start id → §4.2; `isNetworkAvailable()` pre-flight and `retryOnConnectionFailure(false)` → §5.8/§4.1; `ongoing.update()` leaving stale text → §4.2 (full rebuild); extra v1 surface → §3.12 (NET 4 / CORE 6 / UI 6). |

### 7.5 Explicitly out of scope for v1 (follow-ups)

1. Reconnection and session resume.
2. Opus encoding (`format.encoding = "opus"`) to fit the Bluetooth proxy.
3. Phone relay over the Data Layer (`:mobile` stays untouched).
4. Forcing a Wi-Fi / high-bandwidth network (`ConnectivityManager.requestNetwork(TRANSPORT_WIFI)` bound to OkHttp's socket factory).
5. Settings provisioning from the phone, `RemoteInput`, or a QR code.
6. A result notification when the app is not visible at `final`.
7. Silence/VAD auto-stop and silenced-client detection (`isClientSilenced`).
8. Ambient-mode UI (`AmbientLifecycleObserver`).
9. Tile dynamic state (protolayout dynamic data instead of `requestUpdate`).
10. Keystore-encrypted token storage.
11. Localised strings (`values-fr`), instrumented and Compose UI tests, on-device battery benchmarking.
12. Byte-accurate backpressure (a socket-level write-ahead measure rather than OkHttp's `queueSize()`), if the lag noted in §5.8 proves to matter in practice.

---

## 8. Orchestrator amendments (binding — they override any conflicting sentence above)

Applied after the second critique round. The scaffold of §3 is **already written and compiled** in the repo with A1–A3 included.

- **A1 (§3, line "Unit UI must keep all three unchanged").** What is frozen is the three fully-qualified names and supertypes (`presentation.MainActivity : ComponentActivity`, `tile.MainTileService : androidx.wear.tiles.TileService`, `complication.MainComplicationService : SuspendingComplicationDataSourceService`). Their **bodies are rewritten by Unit UI** per §4.3.
- **A2 (§3.2).** The scaffold stub is `class OkHttpTranscriptionClient(okHttpClient: OkHttpClient = sharedClient(), log: (String) -> Unit = {}) : TranscriptionClient`. NET logs through `log`; CORE constructs it as `OkHttpTranscriptionClient(log = { Log.d(TAG, it) })` (still constructible as `OkHttpTranscriptionClient()`).
- **A3 (§3.6 / §4.2 step 3 and 6).** `RecordingService.startSession()` reads settings and `deviceId()` on Main (bounded one-time read, accepted, KDoc updated). The `onCreate` warm-up is optional.
- **A4 (CORE, wake lock).** When the collector first observes `Recording(maxDurationMs)`, re-`acquire` the (non-reference-counted) wake lock with timeout `maxDurationMs + STOP_TIMEOUT_MS + 30_000`, so a server `maxDurationMs` above 10 min is still covered.
- **A5 (CORE, wall-clock backstop).** On `ready`, arm a third timer `delay(maxDurationMs + 2_000)` → internal event `MaxDurationTimeout` → `beginStop` if `!stopping` (Recording/Finalizing), cancelled on every transition to a non-active state. Add a test: frames stop arriving after `ready` (no `Audio` events) ⇒ `Stop` sent after `maxDurationMs + 2 s` of virtual time.
- **A6 (CORE, null-safety).** `private var connection: TranscriptionConnection? = null`; `teardownCancel` uses `connection?.…`; the §2.6.5 catch body is itself wrapped in `runCatching` so nothing thrown while tearing down escapes the loop.
- **A7 (CORE).** §2.6.4 `UserCancel` row and §2.6.3 `AudioError` row use `teardownCancel` (not a raw "send Cancel; close(1000)").
- **A8 (CORE, §4.2 startSession step 1).** If a session is already active, do not silently return: `RecordingStateHolder.update(session.state.value)` first (repairs a holder wedged at `Preparing`), then return.
- **A9 (CORE).** Implement the `Ready` handling of §2.6.2 and §2.6.4 as ONE private `onReady(maxDurationMs)` helper with `if (!stopRequested) publish(Recording(...))`.
- **A10 (CORE).** Finalizing's `ReadyTimeout` row is guarded by `!readyReceived`, symmetric with the `Ready` row.
- **A11 (CORE, §4.2 shutdown).** `shutdown()` sets `dead` then publishes `Failed(Interrupted)` through a private `publishForced()` that bypasses the `dead` guard; `dead` only gates the loop's own `publish`. `onDestroy` then mirrors `session.state.value` (now `Failed(Interrupted)`) into the holder.
- **A12 (test classpath).** Already resolved by the orchestrator: MockWebServer 4.12.0 and org.json jars are downloaded, and a probe test confirmed that `internal` main declarations are visible from `src/test` (§3.12 rule 4 holds). No offline fallback needed.
- **A13 (UI, new test file).** Unit UI also owns `wear/src/test/java/com/aprouxdev/vocalhome/recording/RecordingStateHolderTest.kt`: Idle→Preparing returns true; second call while Preparing returns false; Completed/Failed→Preparing returns true; `acknowledge()` is a no-op on Idle and on every active state and clears terminal states. Reset the holder with `RecordingStateHolder.update(RecordingState.Idle)` in `@Before`.
- **A14 (docs).** The worst-case tolerated backlog right after a large pre-ready flush (§4.2 BackpressurePolicy, up to ~14 s) is documented for the backend in `docs/websocket-protocol.md` §5 by the orchestrator; units do nothing.
- **A15 (integration finding).** AGP 9 does not align the compile classpath with the runtime one: `androidx.core` is **1.10.1 at compile time** (1.16.0 at runtime), so `ServiceCompat.startForeground` (core ≥ 1.12) is unavailable; `RecordingService` uses the platform `Service.startForeground(id, notification, FOREGROUND_SERVICE_TYPE_MICROPHONE)` (API 29+) instead. Same root cause for lint `InvalidFragmentVersionForActivityResult` (fragment 1.0.0 via play-services-wearable on the compile classpath): `androidx.fragment:fragment:1.5.4` (the runtime version) is declared explicitly in `wear/build.gradle.kts`.

Applied after the implementation review round (they override §2.6.4, §3.6, §4.2, §4.3, §6 and A4 where they conflict):

- **A16 (CORE, done timer — §2.6.4 `FinishStop` row, §6 "wait 10 s" row).** `stop` is only *enqueued* behind whatever audio OkHttp has not written yet (FIFO), so a 10 s timer started at enqueue could expire before the server even reads `stop` (stop during Connecting on a slow link, then a large pre-ready flush). `FinishStop` now arms the done timer with `STOP_TIMEOUT_MS + millisForBytes(queuedBytes())`, the allowance capped at `READY_TIMEOUT_MS + 2 000 + MAX_PENDING_AUDIO_MS` (16 s, the largest backlog the session can queue). The wire protocol is unchanged: the 10 s now effectively count from when the server can have read `stop` (stated as client behaviour in `docs/websocket-protocol.md` §2.1 `stop`, worst case 26 s). The kernel send buffer (§5.8) remains invisible to this estimate. Tests: `stopTimeout_isExtendedByTheAudioStillQueuedBehindStop`, `stopBeforeReady_onASlowLink_stillCompletesAfterTheFlushUploads`, `stopTimeout_uploadAllowanceIsCapped`; CORE #5 (queue empty ⇒ exactly 10 s) still holds.
- **A17 (CORE, wake lock — amends A4).** The Recording wake-lock timeout is `min(maxDurationMs, 24 h) + STOP_TIMEOUT_MS + 30 000` (top-level `recordingWakeLockTimeoutMs`, unit-tested). The previous saturation to `Long.MAX_VALUE` overflowed `Handler.postDelayed` (`uptimeMillis() + delay`), which released the lock immediately for an "unlimited" server `maxDurationMs`. The session still uses the server value verbatim; the 30 s margin also covers the A5 2 s backstop and the A16 allowance (≤ 16 s).
- **A18 (NET, hostile input).** `ProtocolCodec.decode` drops text frames longer than 64 000 chars unparsed and catches `StackOverflowError` (Android's org.json recurses without a depth limit; the JVM test jar converts it into a `JSONException` itself, so only the size cap is unit-testable). `error.code`/`error.message` are truncated to 64/200 chars, transport failure messages (`ConnectionFailure.Network`) to 200 chars, and `ListenerAdapter.onMessage` wraps decoding in `catch (Throwable)` because OkHttp's reader only catches `Exception`. UI: the haptics phase key for `Failed` is `failed:<error class>:<error hashCode>`, never the error text, so no peer-controlled string reaches the saved-instance-state Bundle.
- **A19 (CORE/service, publish race — corrects §7.1 risk 8 and §2.7 "Stale Preparing").** `RecordingSession.publish()` does its `dead` check and write under a lock that `shutdown()` also takes to set `dead`. `repairStale()` (STOP/CANCEL/unknown intent with no session) resets `Preparing` → `Idle` as before and any other active holder state (`Connecting`/`Recording`/`Finalizing`) → `Failed(Interrupted)`; `onDestroy` never mirrors an active state. No deterministic JVM test exists for the race itself (no seam between the check and the write).
- **A20 (UI, §4.3 table).** (a) While a session is active, `RecordingScreen` pins the list's last item right above the edge button on every phase or partial-text change (`LaunchedEffect(state)`: `scrollToItem(last)`, which only centres it, then `scrollBy(viewport height)`, which stops at the column's end); other states scroll back to item 0. On small screens the status header may scroll partly off the top in exchange. `ScreenScaffold` sizes the edge button from the space below the last item, so without this a growing partial transcript — or a small screen — shrank Stop to 0 dp. (b) The `Finalizing` edge button stays `action_cancel`, but is disabled for the first 1 000 ms of each Finalizing session, so a double tap on Stop cannot land on Cancel and discard the transcript. (c) Settings close automatically when the state becomes active **or `Failed`**, so a Tile/Complication start that fails straight away (permission denied, invalid settings) shows its dialog instead of an unexplained vibration on the settings form.
- **A21 (§3.6, `validate`).** URLs are validated with the transport's own parser: `ws:`/`wss:` (case-insensitive) mapped to `http:`/`https:` exactly like `Request.Builder.url(String)`, then `toHttpUrlOrNull()`. `java.net.URI` accepted ports OkHttp rejects (99999, 0) and rejected hosts OkHttp accepts (underscore, IDN). Test `validUrlIffOkHttpRequestBuilderAcceptsIt` pins the equivalence.
- **A22 (CORE, capture).** The frame assembly of `AudioRecordCapture.captureLoop` lives in the pure `audio/PcmFrameReader.kt` (`readPcmFrames`), unit-tested for: a new array per frame (the pre-ready buffer keeps references), short reads stitched, even tail only when non-empty, no frame after `onError`, no error for a failing read after stop. `Shortcuts.launchAction` likewise delegates to a pure `(flags, extra)` overload with a test for the recents guard. The rest of `RecordingService` stays device-pass-only (§7.3).
- **A23 (NET, text-frame cap — supersedes the 64 000 figure of A18).** `ProtocolCodec.MAX_TEXT_FRAME_CHARS` is **1 000 000** UTF-16 units. `partial` is cumulative and `final` carries the whole transcript while `maxDurationMs` is unbounded (§4.2, verbatim), so 64 000 chars silently dropped every frame of a transcript longer than ~1 h of speech (less with `\uXXXX` escaping) and ended in `ProtocolViolation("done without final")`. The new cap assumes ≤ 20 chars/s of speech, ≤ 120 JSON chars/s fully escaped: ≥ ~2.3 h worst case, ~14 h unescaped. The cap is not the crash guard (the `StackOverflowError` catch and the adapter's `catch (Throwable)` are, A18); it only bounds parse cost and the text a hostile frame hands the UI. Raising it does not reopen the saved-state finding: transcripts and partials are never put in a Bundle (A18 haptics key, no `rememberSaveable` of peer text). The limit and the `error.code`/`error.message` truncation (64/200) are documented for the backend as client limits in `docs/websocket-protocol.md` §2 (no wire change, no version bump). Test: `longTranscriptsWithinTheDocumentedClientLimitStillDecode` (1 h of escaped French, 2 h fully escaped).
- **A24 (§3.11 manifest, found in the final lint pass).** On API 31+ `android:allowBackup="false"` only disables cloud backup; device-to-device transfer still copies app data. `wear/src/main/res/xml/data_extraction_rules.xml` excludes the `sharedpref` domain from both `cloud-backup` and `device-transfer`, referenced by `android:dataExtractionRules`; `allowBackup="false"` stays for API 30, with a matching `xml/backup_rules.xml` (`android:fullBackupContent`) as a belt-and-braces exclusion.
- **A25 (dev setup).** The debug default URL is `ws://127.0.0.1:8080/ws/audio`, reached through `adb reverse tcp:8080 tcp:8080` on an emulator or a real watch. `vocalhome.wsUrl` / `vocalhome.wsToken` in `local.properties` (git-ignored) or `-P` override `BuildConfig.DEFAULT_WS_URL` / `DEFAULT_WS_TOKEN`. `tools/mock-backend/mock_backend.py` implements protocol v1 (no transcription; saves each recording as WAV) with flags for the failure scenarios.
