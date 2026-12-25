# Satellite and display: ESP microphone with a Nest Hub

One client made of two devices. An ESPHome satellite listens; a Nest Hub shows the result. Together they should feel like the phone or PC app: the same states, conversation and cards.

It is asymmetrical: neither device runs our core library. The ESP only handles audio, the Nest Hub only shows a web page, and the companion integration does the work the core does elsewhere.

```
 speech -> ESP satellite -> HA Assist pipeline -> spoken reply
                |                  |
                | states, text     | show_card, commands
                v                  v
              companion integration (pairing, session)
                         |
                         | live updates over HA's WebSocket
                         v
              display page on the Nest Hub (Home Assistant Cast)
                         |
                         '-> touch: sliders, scroll, cancel
```

## Pairing

- A **pair** is one satellite, one display and one reply speaker. It is set up in the integration's options.
- Several satellites may share a display. A satellite has at most one display.
- The pair appears in HA as one device, with the display's availability shown separately.
- "This device" means the pair. Volume applies to its reply speaker.
- A satellite without a display still works, by voice only.

## Same interface as the apps

| Part of the interface | Phone, PC | Nest Hub |
| --- | --- | --- |
| Listening, processing, speaking and error states | Yes | Yes |
| Transcript and reply text | Yes | Yes |
| Cards | Yes | Yes, same templates |
| Follow-up controls, such as a light slider | Yes | Yes, if touch works (T2) |
| Cancel | Button | Button if touch works, and by voice |
| Start talking | Button | Wake word or button on the ESP |
| Typed input, settings | Yes | No |

The apps draw everything around the card in Compose, which cannot run on the Nest Hub. The **display page** is therefore a small web version of the conversation screen. It uses the same card templates, colors, type and state names, and lives in `cards/` beside them.

## Display page

- A dashboard view with one custom HA card that fills the screen. Each display has its own view, so the page knows which pair it belongs to.
- The integration provides the view and its script. The user does not build a dashboard.
- It subscribes to its pair's session through the integration. **New content arrives over that subscription, not by casting again.**
- On load or reconnect it asks for the current state first, so nothing is missed while the cast starts.
- Card actions follow the bridge rules in `03-cards.md`.
- Layout: wide and touch-friendly, readable from about 2 metres. If touch does not work, use the distance layout.

## Session flow

1. The satellite hears its wake word. The integration sees it start listening and starts the cast at once, because casting takes time.
2. The page shows "listening", then the transcript.
3. The model answers. `show_card` goes to the pair's display and appears as soon as its data is ready.
4. The reply plays on the pair's speaker. The page shows its text.
5. The page stays for a set time after the last speech or touch (default 60 seconds), then the cast stops and the Nest Hub returns to its normal screen.

A new command during step 5 reuses the open page.

### Where the data comes from

| Data | Source |
| --- | --- |
| Listening, processing, responding, idle | State of the `assist_satellite` entity |
| Transcript | ESPHome `on_stt_end`, forwarded to HA as an event |
| Reply text | ESPHome `on_tts_start`, forwarded to HA as an event |
| Pipeline errors | ESPHome `on_error`, forwarded to HA as an event |
| Cards | The integration |

We ship an ESPHome package with these triggers. Without it, states and cards still work, but there is no transcript or reply text.

## Casting

- Start with the HA action `cast.show_lovelace_view` (`entity_id`, `dashboard_path`, `view_path`).
- HA must be reachable over HTTPS, through Home Assistant Cloud or a configured external URL. Check this during setup and explain what is missing.
- Do not interrupt music or video already playing on the display, unless the user allows it.
- If someone starts something else on the display or closes the page, do not take it back until the next command.
- Keep casting behind one small interface, so another method can replace it if the tests below fail.

## Reply audio

Default: the reply plays on the ESP's speaker. A satellite without a usable speaker can use the Nest Hub instead, if test T5 shows that audio does not close the page.

## When something fails

| Problem | Behaviour |
| --- | --- |
| Display offline or cast fails | Spoken reply only; log it, do not announce it each time |
| Page loses its connection | Show that it is reconnecting, then reload the state |
| Satellite offline | Pair unavailable; the display is left alone |
| Card sent, but no display | Speak the card's `fallback_text` if the reply does not cover it |

## Test first

Test on the real Nest Hub before building the page. Use a plain dashboard view with a light slider. Record the Nest Hub model and firmware.

| # | Question | Go if | Otherwise |
| --- | --- | --- | --- |
| T1 | How long from the cast action to a visible page? | About 3 seconds or less | Keep the page open for longer between commands |
| T2 | Do tapping, dragging a slider and scrolling work? | All three work | Distance layout, control by voice |
| T3 | Does the page stay open for 30 minutes? | It does | Accept it for short sessions; cast again when needed |
| T4 | Does a custom card receive live updates while cast? | It does | Another casting method |
| T5 | Can the Nest Hub play the reply without closing the page? | It can | Reply on the ESP speaker only |
| T6 | Does the normal screen return after the cast stops? | It does | Find another way to close it |

Do not assume T2 and T3. HA's documentation does not promise touch on a Nest Hub, and users have reported casts ending after about 10 minutes. Those reports are mostly from 2020 to 2022, so current firmware may differ.

## Acceptance criteria

- [ ] "What's the weather?" said to the ESP shows the weather card on its paired Nest Hub
- [ ] The Nest Hub shows listening, transcript, reply and card for one command
- [ ] A second command updates the open page without casting again
- [ ] If T2 passes: a light slider on the Nest Hub changes the light
- [ ] "Turn the volume down" said to the ESP changes the pair's reply speaker
- [ ] Two pairs in one home never show each other's results
- [ ] With the Nest Hub unplugged, voice commands still work
- [ ] The Nest Hub returns to its normal screen after the set time

## Later

- Other cast screens, such as a TV with Chromecast (no touch, distance layout)
- Timers and doorbell cards on the display without a voice command, see event cards in `03-cards.md`
