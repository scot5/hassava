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
  so runs cannot pile up.
- **In-progress messages carry their own Cancel** (issue #30, decision with
  the owner 2026-12-25). A run in progress shows as a pending bubble in the
  thread with an animated "…" and a cancel button on the bubble — there is no
  separate Cancel button at the bottom. A voice run shows a placeholder
  bubble from the press; the transcript fills it in place when HA sends it.
  The reply ends the pending state. Cancelling removes the run's bubble from
  the thread. A run cancelled while still waiting for the connection is never
  transmitted; a connected run may already have sent its command, which
  cancel cannot undo (spec 01). A reply that is playing offers a stop button
  on its bubble (spec 01: cancel works from every active state). Only the
  active run's bubbles ever show a cancel or stop control — an old bubble's
  button cannot cancel a newer run (issue #30).

## Layout

- Message list: the user's messages (spoken transcript or typed text) and
  the assistant's replies as chat bubbles; the run status (Waiting for
  connection, Listening, Processing, Speaking) shows as a transient line,
  and errors appear in the thread.
- Input bar at the bottom: hold-to-talk button and the text field with a
  send action.
- Cancel lives on the in-progress message bubbles (pending user messages and
  a playing reply), not in a separate button, and the hold button must not
  move while a gesture is in progress — the milestone 2 lesson.

## Behaviour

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

## Acceptance criteria

- [ ] Spoken and typed messages both appear in the thread with their replies
- [ ] The thread survives rotation; it is gone after the app is closed and reopened
- [ ] The clear button empties the thread and the next message starts a fresh conversation
- [ ] The hold button does not move while a gesture is in progress
- [ ] Typed input works as an alternative to hold-to-talk
