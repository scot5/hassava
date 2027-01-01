# Voice core library

Shared Kotlin Multiplatform module. No UI and no direct platform calls. Targets: Android, Wear OS, JVM desktop; iOS and watchOS later.

## Responsibilities

- Connect and authenticate to HA
- Run Assist pipelines and expose progress as state
- Register the client with the companion integration
- Receive commands and cards and hand them to the app

## Connection

- HA WebSocket API over `wss://`. Allow `ws://` only for local addresses, with a warning. Local means: `localhost`, `.local` names, the loopback literals (`127.0.0.0/8`, `::1`) and complete RFC 1918 IPv4 literals (`10/8`, `172.16/12`, `192.168/16`). A DNS name that merely starts with a range prefix is not local, and URLs with userinfo (`user:password@host`) are rejected, so the local-only check always sees the real destination host.
- Sign in through HA's OAuth flow. A long-lived token is acceptable for early development only.
- Store tokens in the platform's secure storage, never in plain files or logs.
- Early development (milestone 2 app): the app takes the HA URL and a long-lived token in a settings screen and keeps them in the platform's secure storage (Android: EncryptedSharedPreferences, see `apps/android`), written as one committed profile so a partial write cannot pair a new endpoint with an old token. OAuth sign-in replaces the long-lived token later.
- **Wear OS sign-in (issue #46, owner decision 2026-12-27):** the watch has no typed settings screen. The phone app pushes the HA URL and long-lived token to the paired watch over the Wear OS data layer (path `/hassava/config`); the watch keeps them in its secure storage as one committed profile. Sent only to the paired watch; the token is never logged. The watch connects directly to HA over WebSocket, on demand while the app is visible (no permanent connection yet; the E4 battery drain of an open socket is untested, spec 00). Raise to talk (issue #49) is the exception: it acquires the shared connection on a raise and releases it when the session ends — connect on raise, not a permanent connection (owner decision 2026-12-27).
- Support a local and a remote URL and pick whichever is reachable.
- **Android 17 local network protection (verified on a Pixel 11, Android 17 / API 37, 2027-01-01):** both apps target SDK 37, so the platform blocks every connection from the app to a private address until the runtime `ACCESS_LOCAL_NETWORK` permission is granted. Without it a LAN Home Assistant is unreachable while internet destinations still work: the socket stays in `SYN_SENT` and the client reports "HA unreachable" after its connect timeout, with nothing in the HA log because no packet arrives. Both app modules therefore declare the permission and ask for it when the talk screen opens; the reconnect loop picks the connection up as soon as it is granted.
- Reconnect automatically with increasing delay, then register again. Registration is the `hassava/register` command of spec 02, sent right after auth and then again every 5 minutes while the connection stays up — an integration reload drops the sessions while the client's socket stays open, and only a fresh register restores command delivery. A register or subscribe whose acknowledgement is lost is retried with a fresh message id (HA records both before it answers), and a failed register or subscribe is retried at the next interval, so an integration installed or re-enabled while the socket stays open starts working without a reconnect. Registration must not delay the voice loop, and its failure (integration not installed) leaves the voice loop working.
- Command ids must strictly increase on the wire across one connection: HA rejects a message whose id is not greater than every previous one with `id_reuse`. Every numbered message — run starts, retirement unsubscribes, register, subscribe, command results — allocates its id and sends it under one lock, so allocation order and wire order always match. When starting a run retires an earlier one, the retirement's `unsubscribe_events` is sent first, so its command id is lower than the new run's id.

## Assist pipeline

Start a run with `assist_pipeline/run`:

| Input | `start_stage` | `end_stage` |
| --- | --- | --- |
| Voice | `stt` | `tts` |
| Typed | `intent` | `intent` |

- Audio: 16 kHz, 16-bit, mono PCM, streamed as raw frames with no container header. HA labels the stream as WAV in the STT metadata but passes the bytes through unchanged; a provider that needs a container (the `mistral_ai` STT integration) wraps the PCM itself. Verified against HA 2026.12.3 with the `mistral_ai` STT engine: a raw-PCM run transcribed synthetic speech correctly. An empty stream (the end-of-speech byte with no audio before it) makes that engine return an error result, which HA surfaces as `stt-stream-failed` "speech-to-text failed" without a log entry.
- Wait for `stt-start` before sending audio. Capture starts at run start, not at `stt-start`: chunks buffer in the core until `stt-start` arrives, then flush in capture order, so the opening word is not cut off while HA prepares the pipeline (issue #67, owner decision 2026-12-27: capture while waiting, the same pattern as the watch's raise buffering below). The buffer is bounded at 300 chunks (30 s); when it fills with no drainer — the connection is down and the user keeps talking — capture aborts gracefully and the run sends what it has, like the watch's raise buffer.
- Prefix every binary chunk with the `stt_binary_handler_id` byte from `run-start`. Send that byte alone to mark the end of speech. On Android the end-of-speech byte can also come from an on-device VAD wrapper around `AudioInput` (`VadAudioInput` in `apps/android`, issue #37): it completes the audio flow after 2 s of silence following speech, which makes the core send the byte, and throws `HaException` with `HaError.NoSpeechDetected` when no speech starts within 5 s. Since issue #38, an external `stop()` (push-to-talk release) before any speech was detected also surfaces `NoSpeechDetected` locally, so silence is never sent to HA. A `stop()` that lands after the wrapper started collecting but before the recorder registered its session (the IO dispatcher hop in `AndroidAudioInput`) is a stop before recording, not a release during capture: it completes silently like a stop before start. The delegate signals that case by completing `start()`'s flow with the app-module `StopBeforeStartSignal`, which travels with the completion itself, because both cases can end the flow with zero chunks (PR #68 review). The core `AudioInput` interface and `HaClient` are unchanged; the wrapper is purely in the app module.
- Pass `conversation_id` to continue a conversation.
- Pass `device_id` — since milestone 3 the id the companion integration returned at registration (spec 02), kept by the core and added to every run automatically — so HA knows which client is asking. "This device" depends on it.
- Let the user pick a pipeline; default to HA's preferred one.
- Play the audio URL from `tts-end`, resolved against the current HA URL. Absolute URLs are accepted only on the configured HA origin; URLs to other origins are refused, so a reply cannot send audio or data to a different host.

## State machine

```
Disconnected -> Idle -> Listening -> Processing -> Speaking -> Idle
                          (any active state) -> Error -> Idle
```

- Expose as a `StateFlow` with transcript, reply text, card and error.
- Cancel works from every active state. Cancelling an Assist run sends `unsubscribe_events` (a fresh command id, the run id as `subscription`) and returns to Idle without waiting for HA to acknowledge the cancellation. Decision 2026-12-25: fire-and-forget for now; waiting for the acknowledgment before returning to Idle is tracked as a follow-up issue.
- Starting to talk while a reply is playing stops playback.
- One run at a time: starting a run retires any active run — HA is unsubscribed for it, its audio endpoints stop, and its late events no longer touch the shared state. Cancel retires the run the same way, so a queued reply cannot start playback after Cancel returns. Each run carries its caller's owner token and `cancelActiveRun(owner)` retires only that owner's runs, so one screen never cancels another screen's run on the shared client (issue #33, CodeRabbit review of PR #36); called without a token it retires every active run. A run that ends without HA confirming it (microphone failure, collector gone) is unsubscribed so HA does not wait for audio until its pipeline timeout.
- Background speech (spec 07) occupies `SPEAKING` with no run: `playBackgroundAnswer` fills the same active-audio slot, so a new run, `cancelActiveRun(owner)` or a dropped connection ends it like a reply, and a Cancel from another screen leaves it playing.
- A dropped connection retires every active run the same way: audio stops, queued events are discarded, and each run's collector receives `ConnectionLost` so it can surface the failure. Buffered events that arrived before the drop are never played.
- A run started while the connection is down waits for the connection to recover before it registers (decision 2026-12-25, issue #30). Until it registers it has no command id, so `cancelActiveRun` cannot retract it: the caller retracts it by cancelling the run's collection, and a cancelled waiting run is never transmitted. For a voice run, capture starts immediately and the audio buffers until the run registers and `stt-start` arrives, so speech during the wait is sent on recovery (issue #67); if the audio fails while waiting (microphone permission, the VAD's no-speech timeout, a recorder failure), the run surfaces that error without registering; an audio failure that completes together with the connection recovery also fails the run without registering (the failure wins the tie, PR #68 review).

## Platform interfaces

```kotlin
interface AudioInput { fun start(): Flow<ByteArray>; fun stop() }
interface AudioOutput { suspend fun play(url: String); fun stop() }
interface SecureStore { /* get, put, delete */ }
interface DeviceController { /* see 02-device-control.md */ }
```

`AudioOutput.stop()` latches: after it has been called, `play()` must not start playback — the stop check and the player registration are one atomic step in the implementation, so a stop that runs first refuses the playback and a stop that runs after always reaches the player. Callers use a fresh output per run. This is what makes "a queued reply cannot start playback after Cancel returns" hold even when the run loop passed its currency check just before the cancel.

Implemented for Android in `apps/android`: `AndroidAudioInput` (AudioRecord, 16 kHz mono PCM chunks), `AndroidAudioOutput` (MediaPlayer), `AndroidSecureStore` (EncryptedSharedPreferences), and since milestone 3 `AndroidDeviceController` (volume on the music stream, spec 02). Since issue #37, `VadAudioInput` wraps `AndroidAudioInput` with on-device Silero VAD (TFLite) silence detection; since issue #38 it is wired into the talk button of both the main screen and the assistant sheet, where it ends tap-mode runs on silence (spec 06 § Behaviour). Since issue #54 the VAD classes live once in the shared `apps/vad` library module — `VadDetector`, `SileroVadDetector` (with the bundled model asset and the TFLite dependency), and the `VadDecision` state machine (threshold crossing, no-speech timeout, endpoint silence window, pre-speech buffering, PCM conversion) — and both app modules adapt them to their own pattern: `VadAudioInput` on the phone wraps `AudioInput` and auto-endpoints runs; `RaiseVad` on the watch (issue #49) emits `SPEECH_STARTED`/`SPEECH_ENDED`/`NO_SPEECH` events for raise-to-talk sessions, where `RaiseAudioInput` buffers the audio captured from the raise so the opening word is not cut off.

## Errors the user must be able to tell apart

- HA unreachable
- Login expired
- Microphone permission missing
- No speech detected (from HA's `no-text-recognized`, or locally on Android from the on-device VAD wrapper's 5 s no-speech timeout, issue #37)
- Pipeline failure (show HA's message)

## Acceptance criteria

- [x] A typed question returns a reply in the command-line client
- [x] A spoken English and a spoken Dutch command both work
- [x] A follow-up question keeps its context
- [x] The client recovers by itself after HA restarts
- [x] Cancelling stops both recording and playback
- [x] Protocol code has unit tests against a fake WebSocket server

Results, 2026-12-25: a typed reply, follow-up context, `:quit`, recovery after a Home Assistant restart, and a Dutch typed command were reported working against the owner's own Home Assistant (HA version not recorded). The Dutch result was typed text, so the spoken English/Dutch criterion stays open until the voice loop exists. The unit-test criterion was verified in the same session: 23 tests pass with `./gradlew :core:jvmTest` against a fake WebSocket.

Results, 2026-12-25 (milestone 2): a diagnostic voice run (start_stage `stt`, end_stage `stt`) against the owner's HA 2026.12.3 streamed raw PCM exactly as the app does, and the `mistral_ai` STT engine transcribed synthetic speech correctly — the WebSocket audio protocol is verified end to end. The app's own spoken run is still pending on-device verification; its first attempt failed because the hold gesture was cancelled mid-press (see the milestone 2 PR).

Results, 2026-12-25 (milestone 2, on device): the owner reported a spoken English command, a spoken Dutch command, a follow-up question keeping context, and cancel working both while recording and during playback, on a OnePlus NE2213 running Android 16 (security patch 2026-06-01) against their HA 2026.12.3 with the `mistral_ai` STT engine. All voice-loop acceptance criteria above are now ticked on that report.

Results, 2026-12-25 (milestone 2, on device, tablet): pressing hold-to-talk while a reply was playing first failed with `Pipeline failure [id_reuse]` — HA requires command ids to strictly increase on the wire, and the retirement unsubscribe went out with a higher id before the new run command (reproduced against the owner's HA 2026.12.3: old order rejected, fixed order accepted). After allocating ids in wire order, the owner reported the interrupt working on a Samsung Galaxy Tab S10 FE (SM-X620) running Android 17 (security patch 2026-12-05) against their HA 2026.12.3: the reply stops and a new run starts.

## Later: raise to talk (Wear OS)

Raise the watch and speak, with no wake word or button. Implemented in `apps/wear` (issue #49) as `RaiseToTalkService`, with the session logic in `RaiseSessionController` and the VAD decision machine in `RaiseVad`. The flow below is corrected with the phase 0 findings (spec 00); the previous version assumed the microphone opens on screen-on, which phase 0 showed does not happen on this watch.

### Flow

1. The user turns the feature on in the app (off by default), which starts a microphone foreground service with a visible notification. The service waits for the **wake-up tilt sensor** (the hidden `TYPE_WRIST_TILT_GESTURE`, type 26) with the watch setting **Tilt to wake turned off** — with it on, the low-power chip holds the sensor events back (spec 00 B1). **The microphone is closed while waiting.** Screen-on events never fire on a raise (B1), so they are not used.
2. On a raise signal (`values[0] == 1`; any other value is the wrist going down, B1): the app **lights the screen itself** (a `SCREEN_BRIGHT_WAKE_LOCK or ACQUIRE_CAUSES_WAKEUP` wake lock; worked 5 of 5 raises, 0.11 to 0.17 s after the signal), opens the microphone, starts the on-device Silero VAD and **acquires the HA connection** (connect on raise, owner decision 2026-12-27). Audio captured from the raise is buffered.
3. No speech within the window (default 2 s): close the microphone, release the connection and the screen. Nothing leaves the watch.
4. Speech detected: vibrate briefly, start the Assist run and send the buffered audio first, so the opening word is not lost. First audio came a median 0.19 s after the raise signal over a full day (B4). If the connection is still pending when the user finishes, the transmission stays pending and sends when the run gets there (the core waits for the connection before registering, § State machine).
5. Close the microphone at the end of speech (2 s of silence per the VAD), on cancel, or when the wrist drops (the tilt sensor reports it, B1); the run then completes with the captured audio. The session ends when the run ends.

### Rules

- Off by default. Tap-to-toggle (a toggle: tap to start, tap to stop and send) always remains available through the app and a tile. On the watch, tap-to-toggle replaces the original hold-to-talk design (owner decision 2026-12-27, issue #48); on the phone, both tap-to-talk and hold-to-talk are available (issue #38). The second tap stays the end-of-speech signal in tap mode; the on-device VAD serves raise to talk.
- Do not listen when the watch is off the wrist (off-body sensor; its value mapping is documented but unverified — spec 00 B6, issue #50; an absent sensor fails open), charging, or in a call. Theater and bedtime mode hold back raise-to-wake at the system level, so no raise signal arrives in them (owner observation 2026-12-27; verification is spec 00 B6, issue #50). The gates are enforced ongoing, not only at the raise (owner decision 2026-12-27, CodeRabbit review of PR #56): an active session stops listening — microphone closed, run cancelled — when the off-body sensor reports off-wrist, when charging starts, or when a call starts mid-session (the call-state listener needs API 31; below that the in-call gate is checked at raise time only).
- The app toggle is the pause option. A battery level below 20% (owner decision 2026-12-27), discharging, switches the feature itself off.
- A screen-on from a touch or a notification is not a raise: only tilt sensor events start a session, so screen-on events are ignored entirely.
- Speech near the watch may be somebody else talking. The screen lights and the watch vibrates when speech starts, and cancelling is one tap (the app's Cancel button cancels an active raise session too).
- Commands such as PC shutdown keep their countdown, which limits the damage of a false trigger.
- Accelerometer-based raise detection is forbidden (spec 00 E3: the CPU never slept, about 5.5% an hour).
- One run at a time in both directions (owner decision 2026-12-27, CodeRabbit review of PR #56): a raise during an active run (tap-to-talk or a previous raise) is ignored (§ State machine), and when a manual run is active (listening, processing or speaking) at the moment raise speech is detected, the raise yields — the raise session aborts instead of replacing the manual run. A manual run still waiting for the connection is not yet visible in the shared status and can be replaced; that window is accepted for now.

### Phase 0 results behind this design (spec 00)

- A2 to A4: a microphone foreground service records with the app closed and the screen off, reopens the microphone after 1, 10 and 60 minutes idle and survives a night.
- B1: screen-on events never fire on a raise; the wake-up tilt sensor works with Tilt to wake off and also reports the wrist going down; the app lighting the screen itself worked 5 of 5 raises, 0.11 to 0.17 s after the signal.
- B4: first audio a median 0.19 s after the raise signal (129 raises over a full day).
- E3: accelerometer detection kept the CPU awake (about 5.5% an hour) — not used.

### Still open (on device, tracked in issue #50)

- B5: whether on-device speech detection works well on the watch.
- B6: off-wrist, charging and mode detection.
- E1 to E4: the battery cost over a full day against the baseline and the agreed acceptable cost; E2 (service idle, microphone closed) is this feature's idle state.
- A5, A6: service recovery after low memory and after a reboot (after a reboot the user may have to open the app again).

### Acceptance criteria

- [ ] Raising the watch and speaking runs a command without touching it
- [ ] Raising it in silence sends no audio
- [ ] The first word is not cut off
- [ ] It still works after a full day of wear
- [ ] The battery cost over a full day is measured against the E1 baseline and compared with the agreed acceptable cost
- [ ] Off by default, and tap-to-talk stays available through the app

## Later: wake word

Detect it on the device, so audio is not streamed constantly. Android needs a foreground service with a visible notification. Expect notable battery use; leave it off by default and skip it on the watch.
