# Home Assistant audio-visual assistant: overview

A voice assistant client for Home Assistant (HA). HA stays the brain: it runs speech-to-text, the language model and text-to-speech. Each client is two things at once:

1. **A voice endpoint**: talk to it, hear and see the answer.
2. **A device in HA**: it can be controlled from any other client.

## Specs

| File | Covers |
| --- | --- |
| `SPEC.md` | Architecture, capability list, milestones |
| `00-watch-feasibility.md` | Phase 0: testing what the watch allows |
| `01-voice-core.md` | Shared library: connection, audio, conversation |
| `02-device-control.md` | Capabilities per platform, remote commands, safety |
| `03-cards.md` | Card format, rendering, casting |
| `04-satellite-display.md` | ESP microphone paired with a Nest Hub |
| `05-one-off-automations.md` | One-off automations created by voice (designed, after milestone 4) |
| `06-chat-ui.md` | Chat UI: session-only thread, typed input, clear (phone and tablet) |
| `07-background-agent.md` | Background agent: slow questions answered as a second message |

## Architecture

```
 Phone / tablet     Watch       PC (Windows, Linux)
        \             |             /
         shared Kotlin core library
                      |
            HA WebSocket API (one connection)
                      |
 Home Assistant
   |- Assist pipeline (existing Mistral STT, LLM, TTS)
   '- companion integration (custom, Python)
        |- registers each client as an HA device with entities
        |- gives the LLM extra tools (control a client, show a card)
        '- sends commands and cards to clients

 ESP microphone (ESPHome) -> HA -> display page cast to Nest Hub
```

### Decisions

- **Kotlin Multiplatform** for the core; **Compose Multiplatform** for phone, tablet and desktop UI; separate Compose UI for Wear OS.
- **Existing pipeline is reused.** Clients hold no Mistral keys and contain no model-specific code. Speech-to-text, language and text-to-speech models run in HA. A small on-device voice-activity detector (VAD, for example Silero) is not a speech or language model: it only decides when speech starts and stops, so the client can end a voice run on silence (spec 01 § Assist pipeline, issue #37). It is the one permitted exception.
- **A custom HA integration is required.** Tool calls run inside HA, not in the client, so HA needs a component that forwards them to the right device.
- **No MQTT.** The integration creates the entities, so a client needs one connection and one login, with no broker.
- **Project name: hassava.** Modules and packages use it, for example `core/` with package `hassava.core`. The license is still open.
- **AGP 9 module structure.** AGP 9 no longer allows the Kotlin Multiplatform plugin next to `com.android.application` or `com.android.library`, so each app entry point is a plain Android module (for example `apps/android/`) and shared code stays in `core/` behind AGP's Android-KMP library plugin. Compose UI inside an entry module uses the Jetpack Compose artifacts; the shared Compose Multiplatform `ui/` module arrives with the desktop milestone.
- **Minimum SDK 26** (Android 8) for the phone app; raise it deliberately, together in `core/` and the app.
- **Linux desktops: GNOME and KDE.** Decided 2026-12-25 while planning milestone 4: both are supported first. Sleep and shutdown go through systemd-logind, which works on either desktop.

### Suggested repository layout

```
core/             shared Kotlin library, no UI
cli/              command-line test client (milestone 1)
ui/               shared Compose UI (phone, tablet, desktop)
apps/android/
apps/wear/
apps/desktop/     Windows and Linux
cards/            web card templates
ha-integration/   custom_components/<name>/
docs/spec/        these specs
```

## Capability list

**V** = first version, **L** = later.

### Voice
- [x] V Push-to-talk with streamed audio
- [x] V Spoken reply and on-screen transcript
- [x] V Typed input as an alternative
- [x] V Chat UI: one session-only thread with a clear action, see `06-chat-ui.md`
- [ ] V Android: invoke as the device assistant — a partial bottom sheet over the current app that starts listening on invocation, see `06-chat-ui.md` § Assistant sheet
- [ ] V Wear OS: invoke as the device assistant — the ASSIST intent filter on the main activity offers the app in the device assistant setting; invocation opens the app full-screen and starts listening immediately, see `06-chat-ui.md` § Watch assistant
- [x] V Follow-up questions in the same conversation
- [x] V Cancel or interrupt a reply
- [x] V English and Dutch, through the existing assistant
- [ ] L Raise to talk on the watch, without a wake word
- [ ] L Wake word on tablet and PC

### Home and device control
- [ ] V Everything exposed to Assist in HA (lights and so on)
- [ ] V "This device" resolves to the client that heard the command
- [ ] V Control another client by name ("put my PC to sleep")
- [ ] V PC: shut down, restart, sleep, lock, volume, delayed sleep or shutdown
- [ ] V One-off automations by voice — designed in `05-one-off-automations.md`, deliberately scheduled after milestone 4
- [ ] V Android: volume, flashlight, open app, settings panels
- [ ] L Android: direct Bluetooth and Wi-Fi switching (needs elevated access)

### Cards
- [ ] V Weather card with a scrollable multi-day forecast
- [ ] V Generic text and list card as a fallback
- [ ] V Follow-up card after a command, such as a brightness slider for a light
- [ ] V Shutdown card with countdown and cancel
- [ ] L Live timer, room and media cards
- [ ] L Event cards from HA automations, such as a doorbell camera
- [ ] L Full conversation screen and cards on a Nest Hub, see `04-satellite-display.md`

### Platforms
- [ ] V Android phone and tablet
- [ ] V Windows and Linux
- [ ] L Wear OS
- [ ] L ESP microphone plus Nest Hub
- [ ] L iOS and Apple Watch

## Milestones

Finish each one before starting the next, unless an owner decision records an exception (for example milestone 6 pulled ahead of milestone 5 on 2026-12-27, issue #46; the background agent of `07-background-agent.md` pulled ahead of milestone 5 on 2026-12-27).

0. **Watch feasibility.** Throwaway probe app on the real watch, see `00-watch-feasibility.md`. The overnight and battery tests can run alongside milestone 1.
1. **Text loop.** The core connects to HA, sends typed text and prints the reply. Command-line test client.
2. **Voice loop.** Bare Android app: hold a button, speak, hear the answer.
3. **Integration.** The Android app appears as an HA device, and a volume command from HA works.
4. **PC client.** Sleep, shutdown and restart on Windows and Linux (GNOME and KDE), delayed power actions with a cancellable countdown, custom local scripts called by name, and push-to-talk on the PC itself — triggered by voice from the phone or the PC. See `02-device-control.md` § PC notes. The one-off automations of `05-one-off-automations.md` are designed but deliberately not part of this milestone. The milestone itself is deferred to a later date (owner decision 2026-12-25); Android improvements come first.
5. **First cards.** Scrollable weather forecast on phone and PC, then the light slider and the shutdown card.
6. **Watch app.** Push-to-talk first, then raise to talk if phase 0 showed it is feasible. **Pulled ahead of milestone 5** (owner decision 2026-12-27, issue #46): the watch app is built before the cards milestone.
7. **ESP microphone and Nest Hub.** See `04-satellite-display.md`. Its tests T1 to T6 need no code of ours, so run them before milestone 5 fixes the card layouts.

## Not in scope

- Running speech-to-text, language or text-to-speech models on the client (a small on-device VAD that only detects speech presence is allowed, see the decision above)
- Replacing the HA dashboard
- Accounts or a hosted service

## Open questions

- License
- Minimum HA version: milestone 3 is verified against HA 2026.12.3 (the owner's instance); older versions are untested. The LLM tools API changes often, so pin one and test against it in milestone 4, which adds the first LLM tool (`control_client`). The first LLM tool is now `ask_background` from spec 07 (2026-12-28), which pins HA 2026.12.3's `llm` platform and `homeassistant.helpers.llm` and the domain-prefixed tool names; `control_client` uses the same surface
- Is elevated access on Android acceptable? See `02-device-control.md`
