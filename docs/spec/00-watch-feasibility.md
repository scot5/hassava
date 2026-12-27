# Phase 0: what does the watch allow?

Goal: find out on the real watch what works, before designing around it. The result is a filled-in table and a decision per feature, not a finished app.

## Ground rules

- Build one throwaway Wear OS app, the **probe app**. None of its code has to survive.
- No Home Assistant, Mistral or shared library needed, except in test D2.
- Test on the real watch. The emulator says nothing useful about battery, microphone or service limits.
- Test unplugged and disconnected from the debugger where possible; both can hide background limits. For battery tests, turn Wireless debugging off on the watch: an open connection to the computer keeps waking it (see E3).
- Use a current target SDK, so results match the app that will be built later.

## Probe app

- One screen with a button per test and the last result
- A log file on the watch: time, event, screen state, battery level, result or full error
- Service start, stop and restart events are always logged
- Log export to the computer over ADB
- Recorded audio stays on the watch and can be deleted with one button

## Test device

Fill in first, since results may only hold for this combination.

| Item | Value |
| --- | --- |
| Watch model | Pixel Watch 5 |
| Wear OS and Android version | Android 17 (API 37), security patch 2026-12-05 |
| Manufacturer skin and version | Google, build CP4A.261205.006 |
| Always-on display on or off | Off; Tilt to wake on for the first tests, off since the tilt sensor tests |
| Battery saver settings | |

## Tests

Result: **Yes**, **Partly** (say how) or **No**. A crash or refusal is a useful result; record the exact error.

### A. Microphone and background service

| # | Question | How | Result |
| --- | --- | --- | --- |
| A1 | Can the app record while open? | Record 5 seconds, play back | **Yes.** Real sound, first audio after 134 to 310 ms |
| A2 | Can a microphone foreground service keep recording with the app closed? | Start in app, leave, record 30 seconds | **Yes.** Full 30 s, app closed and screen off almost throughout, not silenced |
| A3 | Can that service close the microphone and reopen it later from the background? | Reopen after 1, 10 and 60 minutes | **Yes.** Real sound after 1, 10 and 60 minutes with the screen off, not silenced, first audio after 122 to 149 ms |
| A4 | Does the service survive a night? | Start in the evening, read the log in the morning | **Yes, with raise to talk off.** Same process from 01:01 to 08:59, off the charger, bedtime mode on from about 01:16. All 7 hourly microphone checks gave real sound with the screen off, not silenced, first audio after 126 to 165 ms. Not tested: a night with raise to talk on. **Bedtime mode holds back raise to wake** (confirmed by the user), and the log agrees: no tilt events between 01:16 and 08:57. So raise to talk does not work while bedtime mode is on |
| A5 | If stopped, does it come back, and with microphone access? | Force low memory, then check | |
| A6 | What is possible after a reboot? | Reboot without opening the app | |

### B. Raise to talk

| # | Question | How | Result |
| --- | --- | --- | --- |
| B1 | Does the service receive screen-on events in the background? | Raise the watch 20 times, count events | **Not by itself.** A low-power chip draws the raised watch face while the CPU sleeps, so neither `ACTION_SCREEN_ON` nor a `DisplayListener` saw any of 10 counted raises. The wake-up tilt sensor (type 26) registers without a permission, but the chip holds its events back while it controls the display: again 0 of 10. **Our own detection from the wake-up accelerometer works:** with it on, the microphone opened on 10 of 10 raises (9 from the accelerometer, 1 from the tilt sensor, which gets through while the CPU is awake). It opened once without the screen lighting up. But it costs too much battery, see E3. **With the watch setting Tilt to wake turned off, the tilt sensor works:** 10 of 10 raises with the screen off, no false triggers, and it also reports the wrist going down. The app then has to light the screen itself, which worked on 5 of 5 raises, 0.11 to 0.17 s after the signal; it went dark again when the wrist dropped. **Held up for a full day of wear** (2026-12-26, 12 h 23 min): the log has 132 raises, the screen was on or came on for all of them, and the user noticed no missed raise. The log cannot show a raise that the sensor itself missed |
| B2 | Does that still work with the always-on display enabled? | Repeat B1 | |
| B3 | Can a raise be told apart from a touch or notification? | Trigger each 10 times, compare the log | |
| B4 | How long from screen-on to first audio? | Log timestamps, 20 runs | **Good so far, 10 runs.** With accelerometer detection, first audio came 0 to 0.33 s before the app saw the display turn on, and 0.13 to 0.17 s after detection. With the tilt sensor, a full day gave 130 runs: 0.19 s median from the raise signal to first audio, 0.25 s at most, never silenced. The screen came on after 0.16 s median, 0.39 s at most |
| B5 | Does on-device speech detection work here? | 20 raises speaking, 20 silent, some with others talking | |
| B6 | Can off-wrist, charging and bedtime mode be detected? | Switch each one, check the log | |

### C. Device control

| # | Question | How | Result |
| --- | --- | --- | --- |
| C1 | Change volume? | Set to 50% | |
| C2 | Vibrate from the background? | Trigger from the service | |
| C3 | Switch Bluetooth directly? | Call it, record the return value | |
| C4 | Switch Wi-Fi directly? | Same | |
| C5 | Which settings screens can be opened? | Try Bluetooth, Wi-Fi, display, sound | |
| C6 | Open another app, from the foreground and from the background? | Try both | |
| C7 | Does elevated access work (Shizuku or permissions granted over ADB)? | Repeat C3 and C4 with it | |

C3 and C4 are expected to fail without elevated access. Confirm it anyway.

### D. Network and launching

| # | Question | How | Result |
| --- | --- | --- | --- |
| D1 | Can the service hold a WebSocket open with the screen off? | Test server, ping each minute for 2 hours; over the phone and over Wi-Fi | |
| D2 | Can the watch reach Home Assistant directly? | Connect at home and away | |
| D3 | How fast does a dropped connection return on screen-on? | Log 20 reconnects | |
| D4 | Can a tile or watch face shortcut start listening in one tap? | Build a minimal tile | |
| D5 | Can the app be set to a hardware button? | Check the watch settings | **Yes, via the assistant setting.** The system's voice input settings screen (`android.settings.VOICE_INPUT_SETTINGS`) opens on the watch and lists the available device assistant apps. Verified 2026-12-27 (Pixel Watch 5, Android 17) |
| D6 | Can it replace the default assistant? | Check whether the app can be offered as one | **Yes, via the ASSIST intent filter — not via VoiceInteractionService.** An app that declares `android.intent.action.ASSIST` on its main activity is offered in the device assistant setting (the probe app appeared there). An app that declares a `VoiceInteractionService` (the phone's approach, issue #33) is **not** offered on Wear OS (hassava did not appear in the same setting). Verified 2026-12-27 (Pixel Watch 5, Android 17) |

D1 to D3 are run on the real watch as part of issue #46 (milestone 6, watch app); results are recorded here when reported. D5 and D6 were verified on the real watch as part of issue #48 on 2026-12-27 (Pixel Watch 5, Android 17): the device assistant setting opens via `android.settings.VOICE_INPUT_SETTINGS`, the probe app (ASSIST intent filter) is offered there, and the hassava app (VoiceInteractionService) is not — Wear OS uses the ASSIST intent filter, not the phone's VoiceInteractionService pattern.

### E. Battery

Run last, one full day each, with similar use. Note start and end percentage and hours worn.

| # | Setup | Drain |
| --- | --- | --- |
| E1 | Probe app not running (baseline) | |
| E2 | Service idle, microphone closed | Overnight only: about 2.5% an hour (99% to 79% in 7 h 56 min), bedtime mode on, tilt sensor registered, one 3-second microphone check an hour. Sleep as Android was also in use, so this is not the service's cost alone. No baseline night (E1) to compare with yet |
| E3 | Raise to talk active, normal wear | **Accelerometer detection: about 5.5% an hour** (56% to 44% in 2 h 12 min), against about 2% an hour earlier the same day. The CPU never slept. Too expensive. **Tilt sensor, full day: about 4.4% an hour** (100% to 45% in 12 h 23 min, 132 raises). This is the whole watch, not the cost of raise to talk: Wi-Fi was connected 93% of the time and woke the watch about 2,500 times an hour, against almost none during the E2 night with Wi-Fi off. The hours with 1 to 4 raises drained as fast as those with about 20. Android attributes about 1% of the drain to the probe, but that estimate leaves out the microphone, the sensor and lighting the screen. The 2% an hour above was measured with Wi-Fi off, so it is not a fair baseline. Needs an E1 day with similar Wi-Fi use before deciding |
| E4 | Same as E3, with an open WebSocket | |

One day is a rough indication. Repeat any result that decides a feature.

## Order

1. A1 to A3 and B1. **If A3 or B1 fails, raise to talk in its current form is off**; go to the fallbacks.
2. C1 to C7 and D4 to D6, all short tests.
3. B2 to B6 and D1 to D3.
4. A4 to A6, overnight.
5. E1 to E4, only for what still looks feasible.

## Decisions

| Feature | Go if | Otherwise |
| --- | --- | --- |
| Raise to talk | A3, A4 and B1 work; audio starts within about 0.5 s; E3 costs an acceptable amount over E1 | Hardware button, tile or watch face shortcut |
| Permanent connection | D1 holds and E4 is acceptable | Connect on demand; send watch commands through the phone |
| Bluetooth and Wi-Fi switching | C3, C4 or C7 works | Open the settings screen, or leave it out |
| Direct connection to HA | D2 works | Relay through the phone app |

Agree on "acceptable" battery cost before running E, for example at most 5 percentage points a day over the baseline.

## Done when

- [ ] Every test has a result or a reason for skipping it
- [ ] Every row under Decisions has an outcome
- [ ] `01-voice-core.md` and `02-device-control.md` are updated with the findings
- [ ] The probe app is archived or deleted, not grown into the real app
