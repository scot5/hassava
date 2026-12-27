# Chat UI

Status: decided with the owner on 2026-12-25. Replaces the bare milestone 2
talk screen on phone and tablet. Area: `app`.

The chat thread is the main screen of the app. It is built to host the cards
of spec 03 later: each reply can carry a card rendered as a thread item.

## Decisions

- **One continuous thread.** Everything goes into a single thread per app
  session; there are no separate conversation threads to switch between.
- **Session-only history.** The thread lives in memory and is deleted when
  the app closes. Nothing is written to disk; HA already sees every
  transcript because it runs the pipeline.
- **Clear action.** A clear button empties the thread and starts a fresh HA
  `conversation_id`, so the next message has no follow-up context. Clear also
  retires any active run: a run still waiting for the connection is cancelled
  so it never dispatches, and late events of a retired run are discarded, so
  they cannot repopulate the cleared thread or restore the old conversation
  id. A voice command ("clear the conversation") should do the same later,
  through an integration tool like `control_client` (spec 02); the button is
  in scope now, the voice path is not.
- **Typed input.** A message field next to the hold-to-talk button; typed
  messages appear in the thread like spoken ones (SPEC.md capability
  "Typed input as an alternative"). The core already supports typed runs
  (`start_stage` `intent`, spec 01). Admission follows hold-to-talk
  (spec 01 § State machine): refused while listening, processing or
  disconnected; while a reply plays, sending stops playback and starts the
  typed run. The draft is cleared only when the send is accepted. While the
  connection is down, a typed message is accepted, appears in the thread and
  is sent when the connection recovers (decision with the owner,
  2026-12-25); at most one message waits, and Clear and Cancel both retract
  it (issue #30).
- **Waiting for the connection** (issue #30). A hold-to-talk press accepted
  while the connection is down waits the same way as a typed message. At most
  one run waits at a time: further submissions while one waits are refused,
  so runs cannot pile up. The waiting slot is shared by the main app and the
  sheet (issue #33, CodeRabbit review of PR #36): while one screen's run
  waits, the other screen's submissions are refused too, at any status — on
  recovery the core publishes Idle before the waiting run registers, and the
  slot is only released once that run is active or its collector ends.
- **In-progress messages carry their own Cancel** (issue #30, decision with
  the owner 2026-12-25). A run in progress shows as a pending bubble in the
  thread with a cancel button on the bubble — there is no separate Cancel
  button at the bottom. A voice run shows a placeholder bubble from the
  press; the transcript fills it in place when HA sends it. The reply ends
  the pending state. Cancelling removes the run's bubble from the thread. A
  run cancelled while still waiting for the connection is never transmitted;
  a connected run may already have sent its command, which cancel cannot
  undo (spec 01). A reply that is playing offers a stop button on its
  bubble (spec 01: cancel works from every active state). Only the active
  run's bubbles ever show a cancel or stop control — an old bubble's button
  cannot cancel a newer run (issue #30).
- **Busy animation stops when the message is sent** (issue #38 follow-up).
  The animated "…" on an outgoing bubble shows only while the message is
  still being recorded or transmitted: for voice until the transcript
  arrives, for typed until HA accepts the run (`run-start`). Once the
  message is sent, the animation stops and the cancel button stays until
  the run ends — the user sees their message is with HA, not still being
  recorded.
- **Assistant reply shows a loading indicator while processing** (issue #38
  follow-up). When the user's message is sent, a pending assistant bubble
  appears in the thread with the busy animation — the assistant is
  "thinking". When the reply text arrives, it fills the bubble in place
  and the animation stops. A run that ends without delivering a reply
  (error, cancel) removes the pending bubble, so no empty loading
  indicator is left behind.

## Layout

- Message list: the user's messages (spoken transcript or typed text) and
  the assistant's replies as chat bubbles; the run status (Waiting for
  connection, Listening, Processing, Speaking) shows as a transient line,
  and errors appear in the thread.
- Input bar at the bottom: talk button (tap-to-talk and hold-to-talk, issue
  #38) and the text field with a send action.
- Cancel lives on the in-progress message bubbles (pending user messages and
  a playing reply), not in a separate button, and the talk button must not
  move while a gesture is in progress — the milestone 2 lesson.

## Behaviour

- **Tap-to-talk and hold-to-talk** (issue #38, decision with the owner
  2026-12-25). Finger down starts a voice run immediately. If the finger is
  released before the 300 ms hold threshold, the run keeps listening in tap
  mode: the on-device VAD (spec 01 § Assist pipeline, issue #37) sends the
  end-of-speech byte after 2 s of silence, or surfaces NoSpeechDetected
  after 5 s without speech. If the finger is still down at the threshold,
  the gesture converts to push-to-talk: releasing the finger stops the audio
  input as before. A second tap while a tap-mode run listens cancels it
  (toggle off); the button label reads "Listening… (tap to cancel)" in that
  state. Tap mode lasts exactly as long as the audio flow is open: when the
  flow completes — the VAD endpointed, the no-speech timeout fired, or the
  input was stopped — the button reverts to its default label like after a
  push-to-talk release, and cancel lives on the in-progress bubble
  (issue #67). A tap-mode run accepted while the connection is down waits
  for it to recover (spec 01 § State machine) and never reaches LISTENING;
  while its audio flow is still open the label reads "Waiting… (tap to
  cancel)", and once the flow completes the button reverts although the run
  stays pending with its buffered audio. Cancel stays reachable on the
  in-progress bubbles in every active
  state. Push-to-talk always remains available (spec 01 § Later: raise to
  talk). The button is shared by the main screen and the assistant sheet.
  In push-to-talk mode, releasing the finger when the VAD detected no
  speech surfaces NoSpeechDetected locally — silence is never sent to HA
  (issue #38 follow-up). The "No speech detected" error dismisses itself
  from the thread after 5 seconds: it is transient, the user just talks
  again. All other errors stay in the thread.
- Follow-up questions keep the HA `conversation_id` until the thread is
  cleared.
- A run that waits for the connection shows "Waiting for connection…"; its
  pending bubble carries the cancel button, and cancelling removes the
  bubble and means the run is never transmitted when the connection
  recovers (issue #30).
- Starting to talk while a reply is playing stops playback (spec 01 § State
  machine); a typed send does the same.
- The message list follows appended messages while the reader is at the end;
  a reader scrolled up keeps their position. The typed draft survives
  rotation and screen switches.
- The thread survives rotation (shares the fix with issue #6); it does not
  survive process death — session-only means session-only.
- Cards (milestone 5, spec 03) render as thread items; "keep recent cards in
  the conversation history" (spec 03 § Behaviour) means this thread.

## Assistant sheet (Android device assistant)

Added 2026-12-25 (issue #33, decisions with the owner the same day).
Milestone: before milestone 5 — milestone 4 is deferred and Android
improvements come first (SPEC.md). Area: `app`.

- **Device assistant.** hassava registers as an Android voice interaction
  service (`HassavaVoiceInteractionService` plus `HassavaSessionService` in
  `apps/android/src/main/AndroidManifest.xml`, described in
  `res/xml/voice_interaction_service.xml`), so the user can pick it under
  Settings → Default apps → Device assistance app and invoke it with the
  system assistant gesture (home long-press or corner swipe). The user must
  select it there; it cannot be the default out of the box.
- **Partial bottom sheet.** The session (`AssistantSession`) shows a partial
  bottom sheet over the current app — the bottom 60% of the display — with
  the chat thread (bubbles and run status, this spec) and a hold-to-talk
  button. No settings, clear or typed input. The window stays transparent
  and only the sheet area is touchable (`onComputeInsets`), so the current
  app stays visible and usable above the sheet.
- **Dismissing.** Touches above the sheet pass through to the current app,
  so the sheet carries its own dismiss affordance: the handle at the top is
  draggable — dragging the sheet down past a threshold (120 dp) dismisses
  the session, below it the sheet springs back. The sheet cannot be dragged
  up over the current app.
- **Hiding counts as closing.** Back or Home hides the session without
  destroying it (`VoiceInteractionSession`'s default back behavior calls
  `hide`, not `finish`). Hiding retracts the session's own run, deletes its
  thread and releases its hold on the shared connection, so a hidden session
  never dispatches a command; the next invocation starts a fresh thread
  (owner decision 2026-12-25, CodeRabbit review of PR #36).
- **Insecure transport warning.** A saved `ws://` profile (local addresses
  only, spec 01) shows its cleartext warning on the sheet as on the main
  screen: the sheet must not authenticate over cleartext without the
  warning ever being shown (CodeRabbit review of PR #36).
- **Own session thread.** The sheet hosts its own session-only thread
  (`AssistantViewModel` with its own `ChatThread` and `RunHost`), separate
  from the main app's thread, with its own HA `conversation_id` (owner
  decision 2026-12-25). It is deleted when the session ends.
- **One shared connection.** The main app and the sheet share the single
  process-wide HA connection (`HaConnection`, spec 01: one connection, one
  login; spec 02: one registration), so a command from HA is received and
  executed once. The connection is reference counted: it starts when the
  first screen opens and stops when the last one closes. A settings change
  replaces the client and every screen starts a fresh thread. Starting a run
  from one screen retires the other screen's active run (spec 01: one run at
  a time); a closing screen retracts only its own run. Clear and Cancel
  retract only the screen's own run too: runs carry their screen's owner
  token and the core retires by that token (spec 01, CodeRabbit review of
  PR #36).
- **Not configured.** If no HA URL and token are stored, the sheet shows a
  warning and an action that opens the main app. If the microphone permission
  is missing, the sheet says so and offers the same action; the main app
  requests the permission on its own hold-to-talk press.
- **Listen on invocation.** When the system assistant gesture shows the
  session, the sheet starts a voice run immediately instead of waiting for
  the talk button (issue #35, owner decision 2026-12-26). The run starts in
  tap mode (issue #38): the on-device VAD (issue #37) ends speech on
  silence, and Cancel stays reachable in every active state (spec 01 §
  State machine) — a second tap on the button cancels, as does the cancel
  control on the pending bubble. Auto-listen is skipped when no valid HA
  profile is stored or the microphone permission is missing; the sheet
  shows its warning and the button keeps its permission hint. On a cold
  start the run starts once the shared connection leaves DISCONNECTED
  (authenticated, or failed — where it waits for the connection like a
  button press does, issue #30); while any run is active or a reply plays,
  auto-listen refuses and the user talks via the button (spec 01: one run at
  a time) — an explicit button press still interrupts a playing reply
  (CodeRabbit review of PR #44). Hiding the sheet cancels a pending auto-listen, so a hidden
  session never starts a run when the connection recovers. What happens
  after a reply — listen again automatically for follow-up questions or
  fall back to the button — is still open (owner decision pending, split
  off from issue #35).
- **Microphone while floating.** The sheet floats over other apps, where
  Android no longer counts hassava as in-use: with a while-in-use
  microphone grant the system then rejects microphone access and the
  recorder receives silence, which the VAD reports as "No speech detected"
  (found on device 2026-12-26, Galaxy Tab SM-X620, Android 17 — the main
  app recorded fine, the sheet did not; app ops showed the rejection at
  each invocation). While the session is shown, `HassavaSessionService`
  therefore promotes itself to a microphone foreground service
  (`foregroundServiceType="microphone"`), which permits microphone access
  from the background; the promotion stops when the sheet hides or the
  session ends, so the microphone capability exists only while the sheet
  is visible. The foreground service shows an ongoing notification while
  the sheet is open. Verified on device 2026-12-27 (Galaxy Tab SM-X620,
  Android 17, owner report + adb log): invoked over the home screen, the
  microphone app op was noted, the recorder ran and the spoken reply
  played.
- **Android 12+.** On Android 11 and earlier the platform requires a
  `RecognitionService` component in the voice interaction service
  description, which hassava does not provide; the assistant sheet targets
  Android 12 and later.

## Watch assistant (Wear OS device assistant)

Added 2026-12-27 (issue #48, decisions with the owner the same day; approach
corrected the same day after on-device verification). Milestone: 6 (watch
app, pulled ahead of milestone 5). Area: `watch`.

- **Device assistant via ASSIST intent filter.** Wear OS offers an app as a
  device assistant when its main activity declares an `android.intent.action.ASSIST`
  intent filter — not through the phone's `VoiceInteractionService` pattern
  (issue #33). Verified on device 2026-12-27 (Pixel Watch 5, Android 17):
  the probe app (ASSIST intent filter) appeared in the device assistant
  setting; the hassava app (VoiceInteractionService) did not (spec 00 D6).
  The watch app's `MainActivity` declares the ASSIST intent filter with
  `launchMode="singleTask"`, so a long-press of the hardware button opens
  the app (or brings it forward) with `action=ASSIST`.
- **Full-screen, starts listening immediately.** The ASSIST intent opens the
  existing main screen full-screen — no separate session window, no
  bottom-sheet metaphor on Wear OS. `MainActivity` detects the ASSIST action
  in `onCreate`/`onNewIntent` and calls `WearViewModel.onAssistantInvocation()`,
  which starts a voice run right away (like the phone since issue #35).
  Auto-listen is skipped when no valid HA profile is stored, the
  microphone permission is missing, or the app does not hold the
  device-assistant role. On a cold start the run starts once the
  shared connection leaves DISCONNECTED; the wait shows as "Waiting for
  connection…" and Cancel withdraws it (CodeRabbit review, PR #52). While
  any run is active or a reply plays, auto-listen refuses (spec 01: one
  run at a time); an explicit button tap still interrupts a playing reply.
- **Assistant role required, sender unverified** (owner decision
  2026-12-27, CodeRabbit review of PR #52). Any app on the watch can fire
  an explicit ASSIST intent at the exported `MainActivity`, so the
  invocation is only honoured while hassava holds `RoleManager.ROLE_ASSISTANT`
  (the user picked it in the device assistant setting). That does not
  distinguish the system from another app while the role is held;
  verifying the sender (launching uid or referrer) needs on-device
  research, tracked in issue #53. The launch intent is handled only on
  fresh creation (`savedInstanceState == null`), so a configuration change
  never replays a consumed invocation.
- **Tap-to-toggle, not hold-to-talk** (owner decision 2026-12-27, issue
  #48). The watch's talk button is a toggle: a tap starts listening, a
  second tap stops and sends the audio. Hold-to-talk (the original issue
  #46 design) felt awkward on the watch. Without on-device VAD (which
  belongs to issue #49) the second tap is the end-of-speech signal. When
  the assistant invocation starts listening, the first tap is already done
  — the user speaks and taps to stop. A tap while a reply plays interrupts
  it (spec 01). The button sends an explicit start or stop decided from
  the rendered state, not a toggle re-decided from the live connection
  state, so a tap meant to stop a run that already ended cannot start a
  new recording (CodeRabbit review, PR #52). While a run or an invocation
  waits for the connection, the button shows "Waiting for connection…"
  and is disabled; Cancel stays available. **Limitation until #49:** without VAD there is no local
  no-speech detection — if the user taps to start, says nothing and taps
  to stop, silence is sent to HA (the phone's VadAudioInput, issue #37,
  surfaces NoSpeechDetected locally in this case). Issue #49 adds the
  Silero VAD to the watch.
- **Same screen, same ViewModel.** There is no separate assistant session or
  ViewModel on the watch — the ASSIST intent opens the same `MainActivity`
  and `WearViewModel` as a normal app launch. The tap-to-toggle button,
  status, transcript, reply text and Cancel are the same UI.
- **Hiding counts as closing.** `onScreenStop()` cancels a pending
  auto-listen, so a hidden app never starts a run when the connection
  recovers (mirrors the phone's issue #35).
- **No microphone foreground service.** The ASSIST intent opens the app as a
  normal full-screen activity, where the while-in-use microphone grant
  applies. The phone's microphone foreground service promotion (spec 06 §
  Assistant sheet) is not needed and not used on the watch.
- **After the reply.** Left open for now; mirrors whatever issue #43 decides
  for the phone.

## Acceptance criteria

- [ ] Spoken and typed messages both appear in the thread with their replies
- [ ] The thread survives rotation; it is gone after the app is closed and reopened
- [ ] The clear button empties the thread and the next message starts a fresh conversation
- [ ] The hold button does not move while a gesture is in progress
- [ ] Typed input works as an alternative to hold-to-talk
- [ ] The assistant sheet opens over the current app with its own session thread and hold-to-talk (on device)
- [x] The assistant sheet starts listening immediately when invoked with the system assistant gesture (on device; verified 2026-12-27, Galaxy Tab SM-X620, Android 17)
- [x] The assistant sheet records speech while floating over another app (on device; verified 2026-12-27 over the home screen, Galaxy Tab SM-X620, Android 17)
- [ ] The sheet's thread and conversation id stay separate from the main app's thread
