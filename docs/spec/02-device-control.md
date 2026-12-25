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

## Companion integration

- On connect, a client sends a stable ID, name, platform, app version and capabilities. The integration creates or updates the HA device and returns its `device_id`.
- Entities by type: buttons (sleep, shut down), number (volume), switch (Bluetooth where possible), sensors (battery, pending timer).
- Entities become unavailable when the client disconnects.
- LLM tools, offered through HA's LLM API:
  - `control_client(target, command, arguments)`
  - `show_card(type, data)`, see `03-cards.md`
- `target` defaults to the client that started the conversation. If it is unclear, the assistant asks.
- Offer only the tools relevant to the clients that are online.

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
- Duplicate IDs are ignored.

## Safety

- Clients accept a fixed list of commands only. **No arbitrary shell commands from the language model.**
- Custom scripts may be added, but only ones defined locally on the PC and called by name.
- Shutdown and restart show a cancellable countdown (default 15 seconds).
- Each capability can be turned off per device.
- Keep a local log of executed commands.

## Acceptance criteria

- [ ] "Put my PC to sleep in twenty minutes", said to the phone, works on Windows and Linux
- [ ] The same action works from an HA automation
- [ ] "Turn the volume down" affects the device that heard it
- [ ] Commands to an offline device give a clear spoken error
- [ ] An unsupported command is reported as unsupported
