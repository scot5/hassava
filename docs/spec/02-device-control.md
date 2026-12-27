# Device control

Each client reports what it can do. HA turns that into entities and LLM tools. Anything a platform cannot do is simply not reported.

## Client interface

```kotlin
interface DeviceController {
    fun capabilities(): Set<Capability>
    suspend fun execute(command: Command): CommandResult
}
```

`CommandResult` is one of `Success`, `NeedsUserAction`, `Unsupported` or `Failed(reason)`. The assistant must report the real result and never claim success early.

## Capabilities per platform

| Capability | Windows / Linux | Android | Wear OS | iOS (later) |
| --- | --- | --- | --- | --- |
| Volume | Yes | Yes | Yes | No |
| Shut down, restart | Yes | No | No | No |
| Sleep | Yes | No | No | No |
| Lock | Yes | With device admin | No | No |
| Delayed sleep or shutdown | Yes | No | No | No |
| Open app | Yes | Yes, while in the foreground | Limited | Limited |
| Flashlight | No | Yes | No | Yes, while open |
| Bluetooth on/off | Yes | Restricted, see below | Restricted | No |
| Wi-Fi on/off | Yes | Restricted, see below | Restricted | No |

Confirm each entry on real hardware before building on it.

### Android Bluetooth and Wi-Fi

Normal modern Android apps cannot switch these silently. Bluetooth switching always fails for apps targeting Android 13 or newer, and Wi-Fi switching for apps targeting Android 10 or newer. Options:

1. **Default:** open the system panel or prompt so the user taps once. Returns `NeedsUserAction`.
2. **Optional:** elevated access through Shizuku, set up by the user on their own device.
3. **Dedicated devices:** make the app device owner, for example on a wall tablet. Usually requires a factory reset.

Build option 1 first. Turning Wi-Fi off can cut the client off from HA, so send the result before executing.

### PC notes

- Windows: system APIs or `shutdown.exe`. Linux: `systemd-logind` over D-Bus.
- Run in the tray and start at login.
- Delayed actions run on the PC itself, so they still fire if HA disconnects. Show a notification with a cancel button.
- A sleeping PC cannot receive commands. Wake it with HA's Wake-on-LAN.
- Milestone 4 scope (decided 2026-12-25): sleep, shutdown and restart on Windows and Linux (GNOME and KDE), the delayed countdown above, custom scripts defined in the app's settings and called by name, and push-to-talk on the PC itself. Lock stays a follow-up.

## Companion integration

- On connect, a client sends a stable ID, name, platform, app version and capabilities. The integration creates or updates the HA device and returns its `device_id`.
- Entities by type: buttons (sleep, shut down), number (volume), switch (Bluetooth where possible), sensors (battery, pending timer).
- Entities become unavailable when the client disconnects.
- LLM tools, offered through HA's LLM API:
  - `control_client(target, command, arguments)`
  - `show_card(type, data)`, see `03-cards.md`
  - `schedule_one_off(trigger, action)` — designed in `05-one-off-automations.md`, after milestone 4
- `target` defaults to the client that started the conversation. If it is unclear, the assistant asks.
- Offer only the tools relevant to the clients that are online.

### Wire protocol (decided 2026-12-25, milestone 3)

Registration and commands run over the client's own HA WebSocket connection, through commands the integration registers with `websocket_api.async_register_command`. The client keeps its own increasing message ids (spec 01); the integration pushes commands back as events on the client's subscription id, which cannot collide with them because HA only checks id increase on client-to-server messages.

1. **Register** — client to HA, once per connection, right after auth:
   `{"id": N, "type": "hassava/register", "client_id": "<stable id>", "name": "<device name>", "platform": "android", "app_version": "<version>", "capabilities": ["volume"]}`
   The result carries `{"device_id": "<HA device registry id>"}`. The client keeps the device_id and passes it as `device_id` in every Assist run (spec 01). When the integration is not installed HA answers `unknown_command`; the client then continues without device features — the voice loop must keep working. The integration stores the HA user behind the connection with the session: a re-register from a different user is rejected while the existing session is online, so a known client_id cannot be hijacked; same-user reconnects and takeovers of offline sessions keep working. The client registers again every 5 minutes while the connection stays up (an integration reload drops the sessions while the socket stays open), retries with a fresh message id when an acknowledgement is lost, and retries a failed register or subscribe at the next interval, so an integration installed or re-enabled while the socket stays open starts working without a reconnect.
2. **Subscribe** — client to HA, right after registering:
   `{"id": M, "type": "hassava/subscribe_commands"}`. The integration records the subscription id as the address it pushes command events to. The disconnect callback is installed earlier, at register time, in `connection.subscriptions` keyed by the register message id; HA runs every cancel callback when the socket closes, which is how the integration marks the client's entities unavailable — including a client that registered but never subscribed. The client retries the subscribe with a fresh message id when its acknowledgement is lost: the integration records the subscription before it answers, so a lost acknowledgement must not end command collection.
3. **Command** — integration to client, as an event on the subscription id:
   `{"id": M, "type": "event", "event": {"type": "command", "command": { ...the message format below... }}}`
   The client drops expired commands and duplicate command ids, executes the rest through its `DeviceController`, and answers:
4. **Result** — client to HA:
   `{"id": K, "type": "hassava/command_result", "command_id": "<uuid>", "result": "success" | "needs_user_action" | "unsupported" | "failed", "error": "<reason, only with failed>"}`

**Volume (milestone 3).** The command is `volume.set` with `arguments.volume` a float from 0.0 to 1.0 of the stream maximum. Android sets the music stream (`AudioManager.STREAM_MUSIC`), the stream the app plays its replies on. HA exposes the volume as a `number` entity (0 to 1, step 0.01, slider) on the client's device; moving the slider sends the command and waits for the result, so the entity state only changes when the client confirms it.

**Background agent messages** (decided 2026-12-27, spec 07). Both events use the existing `hassava/subscribe_commands` subscription. Current clients ignore event types other than `command`, so an older client is unaffected.

- **Pending** — integration to client, when a background request starts:
  `{"type": "background_pending", "request_id": "<uuid>", "query": "<question>", "agent_name": "<spoken name>"}`
- **Answer** — integration to client, when the request finishes, and again on each subscribe until acknowledged:
  `{"type": "background_answer", "request_id": "<uuid>", "query": "<question>", "agent_name": "<spoken name>", "status": "success" | "failed", "text": "<answer or short reason>", "tts_url": "<optional stream URL>", "age_seconds": <seconds since finished>}`
- **Acknowledge** — client to HA, once the answer is in its UI state:
  `{"id": K, "type": "hassava/background_ack", "request_id": "<uuid>"}`. The integration then deletes the answer; unknown IDs are ignored. The command schema must declare its own `type` literal.

On subscribe, the integration sends the result message **first** and stored answers after it (`subscribeWithRetry` treats an event before the result as a lost acknowledgement), and also resends `background_pending` for requests still running. Clients drop a repeated `request_id` they have already shown, and acknowledge it again. See `07-background-agent.md` for the full design.

**The integration** is a standard custom component with a config flow (a single entry, no credentials). Install: copy `ha-integration/custom_components/hassava` into HA's `config/custom_components/`, restart HA, then add "hassava" under Settings → Devices & services. Developed against HA 2026.12.3, whose validation engine is `probatio`; the integration falls back to `voluptuous` on older HA versions. On HA 2026.12 each command schema must declare its own `type` key as a literal — undeclared keys are rejected ("not a valid option at 'type'"), which cost a debug cycle against a real HA on 2026-12-25.

## Message format

```json
{
  "id": "uuid",
  "command": "power.sleep",
  "arguments": { "delay_minutes": 20 },
  "expires_at": "2027-01-01T20:00:00Z"
}
```

- The client answers with the same `id` and a result.
- Expired commands are dropped, so a shutdown never fires hours late.
- Duplicate IDs are ignored: the client remembers each id until its command expires, across re-registrations on the same connection, not for a fixed number of commands.

## Safety

- Clients accept a fixed list of commands only. **No arbitrary shell commands from the language model.**
- Custom scripts may be added, but only ones defined locally on the PC and called by name.
- Shutdown and restart show a cancellable countdown (default 15 seconds).
- Each capability can be turned off per device.
- Keep a local log of executed commands.

### Milestone 3 acceptance

- [x] The Android app appears as an HA device with a volume number entity while it is connected
- [x] Moving the volume slider in HA changes the phone's volume, and the entity state follows the client's confirmed result
- [x] The entity becomes unavailable when the app disconnects
- [x] The voice loop still works when the integration is not installed

Results, 2026-12-25 (on device): verified on a Samsung Galaxy Tab S10 FE (SM-X620, Android 17, security patch 2026-12-05) against the owner's HA 2026.12.3, reading HA's WebSocket API and the tablet over adb in the same session. The app registered as device "SM-X620" (app version 0.3) with entity `number.sm_x620_volume` (slider 0 to 1, step 0.01). A `number.set_value` of 0.3 succeeded, the entity state became 0.3, and the tablet's music stream volume read back index 5 of max 15 over adb — the entity follows the client's confirmed result. Force-stopping the app made the entity unavailable; relaunching made it available again. For the last criterion the hassava config entry was disabled over the HA API (no restart): `hassava/register` then answered `not_loaded`, the same non-success result an absent integration produces, and the owner reported hold-to-talk still working in that state; the entry was re-enabled afterwards and the app re-registered. The owner also reported hold-to-talk working after these changes with the integration loaded. The first real-HA attempt failed with "not a valid option at 'type'": on HA 2026.12 each command schema must declare its `type` literal (fixed and recorded above).

## Acceptance criteria

- [ ] "Put my PC to sleep in twenty minutes", said to the phone, works on Windows and Linux
- [ ] The same action works from an HA automation
- [ ] "Turn the volume down" affects the device that heard it
- [ ] Commands to an offline device give a clear spoken error
- [ ] An unsupported command is reported as unsupported
