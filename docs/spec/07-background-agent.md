# Background agent

Status: decided with the owner on 2026-12-27. Written against
commit `efcdd84`. Areas: `integration`, `core`, `watch`, `app`.
Milestone: before milestone 5 (cards), by owner exception recorded in SPEC.md
on 2026-12-27.

Some questions are too slow for a voice run. The Hermes agent, for example,
can take a long time to look something up. Today the user hears nothing until
it finishes. With this spec the assistant confirms at once ("I'm asking
Hermes"), the voice run ends normally, and the real answer arrives later as a
second message that is shown and spoken.

The protocol calls the slow agent the **background agent**. Hermes is only the
first one, so clients contain nothing specific to it (SPEC.md § Decisions).

## Why the integration and not custom HA events

- The integration already has a subscription to every client (spec 02), so
  this adds messages, not a second channel.
- HA only lets administrators subscribe to or fire custom events over the
  WebSocket API. The integration's own commands have no such limit.
- HA passes the asking client's `device_id` to LLM tools and sentence
  triggers, so the answer goes to the device that asked. A plain HA script
  called by the model does not receive it.
- The integration can keep an answer until the client is back. The watch
  disconnects whenever its screen stops (spec 01 § Connection), so this will
  happen often. HA events are not replayed.

## Flow

```
Client               hassava integration              Background agent
  | voice run (device_id) ->|                                |
  |                         | tool or action called          |
  | <- background_pending --|------ question --------------> |
  | <- normal reply, run ends ("I'm asking Hermes")          |
  |                         |                                | (slow)
  |                         | <----- answer ---------------- |
  | <- background_answer ---|                                |
  |--- background_ack ----->| answer deleted                 |
```

If the client is offline, the last two steps happen on its next subscribe.

## Integration

### Settings

The integration has no options yet, so this adds an options flow:

| Option | Default | Meaning |
| --- | --- | --- |
| Background agent | none | A `conversation` entity. The feature is off while empty |
| Forward for | "email, web lookups and longer tasks" | What the model should hand over. Part of the tool description |
| Do not forward for | "the calendar or controlling devices" | What the model must keep to itself. Part of the tool description |
| Agents that may ask | none | Conversation agents allowed to hand a question over. Empty allows any agent except the background agent itself |
| Spoken name | empty | Used in the tool description and the confirmation. Empty uses the agent entity's own name, so renaming the agent renames it everywhere, and falls back to "Hermes" only when that is unknown |
| Time limit | 10 minutes | After this the request fails |
| Keep answers for | 1 hour | How long an undelivered answer is kept |

### The switch decides who may ask

The integration adds one `switch` entity, named "Background agent", on a
device of its own. It is named for the role and not for Hermes, because any
capable conversation agent can fill it.

- **On or off.** While it is off, `hub.start_background` refuses for both
  routes, so the action and the tool are off together. The choice is stored
  in the config entry's options.
- **Exposure.** It is also the exposure point for the tool: the tool is
  offered to an assistant only when the switch is exposed to that assistant
  (`async_should_expose`). Settings → Voice assistants → Expose therefore
  decides which assistants may hand a question over, like any other entity,
  and the exposure is per assistant.
- **Before the entity exists.** If the switch platform has not been set up
  yet, the tool is offered, so a race does not hide the feature. HA exposes
  a switch by default, so this matches what the user sees.
- **Which agent.** Separately, the "Agents that may ask" option filters on
  `llm_context.agent_id`, so only the chosen conversation agents see the
  tool at all.

### Two ways in, one code path

Both call `hub.start_background(device_id, query, language, user_id)`, which
returns at once.

1. **LLM tool `ask_background(query)`**, for questions the model decides to
   hand over. It takes the client from `llm_context.device_id`. Suggested
   description:

   > Hand a question to Hermes, a slower but more capable assistant. Use it
   > for email, web lookups and longer tasks. Do not use it for the calendar
   > or to control devices. The answer arrives later as a separate message.
   > Afterwards, only tell the user briefly that you are asking Hermes.

   It returns `{"status": "started"}`, or an error the model must report.

   How it is built: the integration contributes the tool through HA's `llm`
   platform (`custom_components/hassava/llm.py`, `async_get_tools`), which
   HA calls for every API instance it builds for a conversation agent, so
   the model sees the tool next to its others without extra configuration.
   The tool is named `hassava__ask_background`, because HA requires the
   domain of the providing integration as a prefix (reported from HA
   2026.12, enforced from 2027.3), and it is offered to the Assist API
   only. Its description is assembled from the agent name and the two
   routing options above, so the user decides what the model hands over
   without any code change. A call returns `{"status": "started"}`, or `{"error": "<reason>"}`
   with the tool result marked as an error. Every refusal reaches the model
   that way: no background agent set, a device that is not a hassava
   client, three requests already running, no owning user, and no
   `llm_context.device_id`. A call from the background agent itself
   (`llm_context.agent_id` equal to the configured agent entity) is refused
   before a request starts, so it cannot loop.

2. **HA action `hassava.ask_background`** (`device_id`, `query`), for the
   direct "ask Hermes" sentence, which skips the model:

   ```yaml
   alias: Ask Hermes by voice
   triggers:
     - trigger: conversation
       command:
         - "ask hermes {query}"
         - "vraag hermes {query}"
   actions:
     - action: hassava.ask_background
       data:
         device_id: "{{ trigger.device_id }}"
         query: "{{ trigger.slots.query }}"
     - set_conversation_response: "Okay, I'm asking Hermes."
   mode: parallel
   ```

These replace the current "Ask Hermes" script. Remove that script from Assist
so the model does not see two tools for the same job.

### Pinned LLM API

The LLM tools API changes often (SPEC.md § Open questions), so this spec
pins it for its own tool and for the tools in specs 02 and 05: HA 2026.12.3
with the `llm` platform (`async_get_tools`) and `homeassistant.helpers.llm`
(`LLMContext`, `Tool`, `ToolInput`, `ToolResult`), and tool names prefixed
with the integration's domain. Checked against the HA source on 2026-12-28,
not yet on a running instance: the tool route is the first on-device check
below.

### Rules

- Refuse, with a clear error, when no background agent is set, when the
  switch is off, when the device is not a hassava client, or when the client
  already has 3 requests running.
- Refuse a call from the background agent itself (`llm_context.agent_id`), so
  it cannot call itself in a loop.
- Every request starts a new conversation with the background agent.
- Run the request as a background task owned by the config entry. Unloading
  the integration cancels it.
- An agent error or the time limit produces an answer with status `failed`.
  Never report success for it.
- **Store requests per `client_id` in the hub, not in `ClientSession`.** A
  client registers again every 5 minutes, and each registration creates a new
  session object, so anything kept there would be lost.
- **Bind each request to the HA user that asked.** An offline session can be
  taken over by another user (spec 02). Answers can hold email content, so
  only deliver to a session with the same `user_id`.
- **Automation-called actions have no context user.** When `user_id` is
  `None` (for example an automation calling `hassava.ask_background`),
  `start_background` resolves the owner from the target session's registered
  `user_id`. If the session has no registered user, the request is rejected
  with a clear error. The same-user delivery and acknowledgement checks are
  unchanged.
- Keep requests in memory only. An HA restart loses them.
- Do not write questions or answers to the command log or HA's log.

### Speech

HA creates the audio, so clients still hold no speech keys. When delivering
an answer, the integration takes the text-to-speech engine, voice and language
from the preferred Assist pipeline and creates a stream URL with
`tts.async_create_stream`. Create a new URL for every delivery, because HA
drops unused ones after a while. If this fails, deliver the text without a URL.

## Wire protocol

This extends spec 02 § Wire protocol. Both events use the existing
`hassava/subscribe_commands` subscription. Current clients ignore event types
other than `command`, so an older client is unaffected.

**Pending**, sent when a request starts:

```json
{"type": "background_pending", "request_id": "<uuid>", "query": "Any new email?", "agent_name": "Hermes"}
```

**Answer**, sent when it finishes, and again on each subscribe until
acknowledged:

```json
{"type": "background_answer", "request_id": "<uuid>", "query": "Any new email?", "agent_name": "Hermes", "status": "success", "text": "You have two new emails.", "tts_url": "/api/tts_proxy/<token>.mp3", "age_seconds": 0}
```

- `status` is `success` or `failed`. With `failed`, `text` is a short reason.
- `tts_url` is optional. Resolve it with `HaConfig.resolveUrl`, which refuses
  other origins (spec 01).
- `age_seconds` is the time since the answer was finished. The integration
  calculates it for each delivery, so device clocks do not matter.

**Acknowledge**, client to HA:

```json
{"id": 12, "type": "hassava/background_ack", "request_id": "<uuid>"}
```

- The client acknowledges once the answer is in its UI state, not after
  speech. The integration then deletes it. Unknown IDs are ignored.
- The command schema must declare its own `type` literal (spec 02).
- On subscribe, send the result message **first** and stored answers after it.
  `subscribeWithRetry` treats an event before the result as a lost
  acknowledgement.
- On subscribe, also resend `background_pending` for requests still running.
- Clients drop a repeated `request_id` they have already shown, and
  acknowledge it again.

## Core

Built in #58.

- `BackgroundEvent.Pending` and `BackgroundEvent.Answer`, with
  `parseBackgroundEvent` beside `parseCommandEvent`. The answer carries the
  outcome, the text, `age_seconds` and an optional `tts_url`; a malformed
  event is dropped, never half-shown.
- `collectCommands` used to drop every event that is not a command. Both types
  now go to `backgroundEvents` on `HaClient`, routed in `dispatch` before the
  run-channel lookup, so they arrive even when no run is active and never
  reach a run's collector. They also arrive when `deviceController` is null,
  as it is on the watch.
- **Each event is emitted once.** A repeated request id of the same type is
  dropped, and an answer this client already acknowledged is acknowledged
  again, so a lost acknowledgement does not leave the integration re-sending
  forever (spec 02). The flow never blocks the connection loop: an answer
  nobody collected stays unacknowledged, and the integration sends it again
  on the next subscribe.
- **Attribute a pending request to a screen.** The phone's main app and sheet
  share one client. `background_pending` arrives while the asking run is still
  active, so the owner token of `currentRunId` is taken when the frame is read
  in `dispatch`, not later in the collector. After a reconnect there is no
  owner, and `BackgroundEvent.owner` is null.
- **`acknowledgeBackground(requestId)`** sends `hassava/background_ack`
  (spec 02). The app calls it once it has taken the answer, because only then
  may the integration delete it: a client that is not collecting still finds
  the answer on its next subscribe.
- **`playBackgroundAnswer(url, audioOutput, owner)`** speaks an answer and
  returns `BackgroundSpeech.Played`, `Busy` (the status is not `IDLE`: keep
  the answer and retry when it is), `Refused` (a URL outside the HA origin,
  resolved with `HaConfig.resolveUrl`) or `Failed`. It fills the active-audio
  slot, so a new run, `cancelActiveRun` with the same owner token, `stop()` or
  a dropped connection ends the speech like it ends a reply, and the status is
  `SPEAKING` while it plays (spec 01 § State machine). The slot's input is
  optional for it: nothing is recording, so Cancel only stops the playback.

## Client behaviour

### Both apps

- Show and speak an answer only on the device that asked.
- If a run is active or a reply is playing, show the answer at once and speak
  it when the status returns to `IDLE`. Speak several answers in order.
- Never open the microphone after a background answer.
- An answer older than 30 seconds on arrival is shown but not spoken, so
  opening the app does not read out old email (`age_seconds`; owner decision
  2026-12-27).
- Cancel stops the current run or speech. It does not stop a background
  request in the first version.

### Watch

- `WearUiState` holds one transcript and one reply, and the core overwrites
  both on each run. Add separate fields for pending requests and the latest
  background answer.
- While a request runs, show "Hermes is working…" under the normal reply. The
  talk button stays usable.
- Show an answer with its question above it, since the user may have asked
  something else since. Vibrate briefly when it arrives.
- **When the screen stops, the connection closes.** The answer is delivered
  on the next subscribe when the app opens again. This spec does not add a
  permanent connection: its battery cost is still untested (spec 00 E4).
- **Notification while the app is closed** (owner decision 2026-12-27). When
  an answer stays undelivered for 15 seconds, the integration calls HA's
  Companion app `notify` action with the answer text in the notification and
  a "Read aloud" action. Tapping "Read aloud" plays the answer through HA's
  TTS (the same `tts_url` stream), not through the watch app.

### Phone and tablet

- Add a pending assistant bubble for the request and fill it in place, like
  `appendPendingReply` and `setReplyText`. It must not use `activeReplyId`,
  because `finishBubble` removes that pending reply when the run ends.
- Filling it must not change the thread's `conversationId`.
- After Clear, acknowledge and drop answers to requests from the cleared
  thread (spec 06: nothing repopulates a cleared thread).
- An answer without a known owner, for example after the sheet was closed,
  goes to the main app's thread as a question and answer pair.

## Limitations of the first version

- No partial answers while the background agent works.
- The normal assistant does not know the background answer, so "tell me more
  about the second one" has no context.

## Owner decisions (2026-12-27)

1. **Watch notification.** When the watch app is closed, the user gets a
   notification through HA's Companion app with the answer text and a
   "Read aloud" action that plays the answer via HA's TTS. Showing the answer
   on the next app open alone is not enough.
2. **Speak age limit: 30 seconds.** An answer older than 30 seconds on arrival
   is shown but not spoken.
3. **Milestone order: before milestone 5 (cards).** Recorded as an exception
   in SPEC.md, same as the watch app was pulled ahead on 2026-12-27.

## Check first

- [x] Can the Mistral conversation agent use a second LLM API next to Assist
  on the owner's HA 2026.12.3? The tool in this spec depends on it. The
  "ask Hermes" sentence does not. **Verified by owner report on 2026-12-28**
  (recorded in issue #63): it can. No new run was made in that session.
- [ ] Does the llama.cpp conversation entity wait long enough for a slow
  Hermes answer, or does it time out first?

## Build order

1. **Integration, direct route:** options, request store, action, both events,
   acknowledgement, tests. Verify with the "ask Hermes" sentence.
2. **Core:** parser, event flow, owner attribution, tests with the fake
   transport.
3. **Watch:** pending and answer text, without speech.
4. **Speech:** stream URL and `playBackgroundAnswer`.
5. **LLM tool:** after the first check above passes.
6. **Phone and tablet:** thread bubbles.

In the first change, also add this file to the tables in `SPEC.md` and
`AGENTS.md`, and add the new messages to spec 02.

## Acceptance criteria

Automated:

- [ ] An answer finished while the client is offline is delivered on its next
  subscribe, and only once after the acknowledgement
- [ ] A re-registration during a request does not lose the answer
- [ ] An answer is never delivered to a different HA user
- [ ] An agent error and the time limit both give a `failed` answer
- [x] A new run stops a background answer that is being spoken (core, #58)
- [ ] An answer arriving after Clear does not appear in the thread

On a real device:

- [ ] "Ask Hermes what is two plus two" on the watch is confirmed without
  waiting for Hermes, and the answer is later shown and spoken
- [ ] A question about email, without the word Hermes, takes the same route
- [ ] A light command and a calendar question do not
- [ ] Closing the watch app while Hermes works: a notification with the answer
  text and a Read aloud action arrives via HA Companion; reopening the app
  also shows the answer
- [ ] Questions from the phone and watch at the same time each return to the
  device that asked
- [ ] None of these questions appear in the main Hermes agent
