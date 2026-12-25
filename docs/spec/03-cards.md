# Cards

A card is a visual answer that appears next to the spoken reply. Cards are small web pages, so one design works in the apps and on a cast screen.

## Principles

- The model picks a card type and parameters. **It never writes HTML.**
- The integration fills in the data from HA, so figures do not come from the model.
- The spoken reply stays short; the card carries the detail.
- Unknown card types fall back to the text card.

## Format

```json
{
  "id": "uuid",
  "type": "weather",
  "version": 1,
  "title": "Weather at home",
  "data": {},
  "fallback_text": "Cloudy, 6 degrees, rain tomorrow."
}
```

Define a JSON Schema per type in `cards/`. Validate in the integration before sending.

## Card types

| Type | Version | Content |
| --- | --- | --- |
| `text` | First | Title and text |
| `list` | First | Rows with an optional icon and value |
| `weather` | First | See below |
| `entity` | First | One device with controls, see follow-up cards |
| `confirm` | First | Countdown with cancel, for PC shutdown and restart |
| `timer` | Later | Live countdown with cancel and add time |
| `room` | Later | All lights and devices in a room |
| `camera` | Later | Live view, see event cards |
| `media` | Later | Now playing and controls |

### Follow-up cards

After a voice command changes something, show a card to fine-tune it by touch.

- "Turn on the living room lights" shows an `entity` card with a brightness slider, plus color if the light supports it.
- Controls call the HA service directly, without going through the language model.
- The card follows the live state, so changes made elsewhere show up too.
- Limit slider updates while dragging, and always send the final value.
- The card closes by itself after a short time without touch.

### Countdown cards

- `timer` and `confirm` receive an end time and count down locally, so they stay correct if the connection drops.
- Cancelling on any client cancels it everywhere.
- A PC shutdown shows its `confirm` card on the PC and on the device that gave the command.

### Event cards

Cards can also arrive without a voice command, triggered by an HA automation.

- Example: the doorbell rings and a `camera` card opens.
- The integration offers an HA action to send a card to chosen devices.
- On Android this arrives as a notification that opens the card; apps cannot freely open themselves from the background.
- Each device can turn event cards off or set quiet hours.
- The camera card needs a still image as fallback when live video is unavailable.

### Weather card

- **Collapsed:** current condition, temperature, today's high and low.
- **Expanded:** hourly strip that scrolls sideways, daily forecast that scrolls down. Tap a day for detail.
- Data: an HA weather entity and its `weather.get_forecasts` action, daily and hourly.
- Show only what the weather provider supplies. Use HA's configured units and language.

## Rendering

| Target | How |
| --- | --- |
| Phone, tablet | Web view inside the Compose UI |
| Windows, Linux | Embedded browser component; try this early, it is the riskiest part |
| Wear OS | Native: no web view, so build a compact version from the same data |
| Nest Hub | Same templates inside the display page, see `04-satellite-display.md` |

- Templates ship with the app and load locally. No remote scripts.
- Card to app messages go through one small bridge: `expand`, `dismiss`, `action`.
- Actions are limited to ones declared in the card data.
- Support light and dark mode, large text and screen readers.
- Layouts: narrow (phone), wide (tablet, PC, Nest Hub with touch), distance (large type, no scrolling, for cast screens without touch).

## Behaviour

- Show the card as soon as its data arrives; do not wait for speech to finish.
- Keep recent cards in the conversation history.
- Route a card to the device that asked. If that device has no screen, use its paired display.

## ESP microphone and Nest Hub

See `04-satellite-display.md`. It covers pairing, the display page, casting and what to test first.

## Acceptance criteria

- [ ] "What's the weather?" shows the weather card on phone and PC
- [ ] The card expands and scrolls through the coming days
- [ ] Values match the HA weather entity
- [ ] Turning on a light by voice shows a slider that changes its brightness
- [ ] A PC shutdown can be cancelled from the PC and from the phone
- [ ] An HA automation can send a card to a chosen device
- [ ] An unknown card type shows its fallback text
- [ ] The same template renders in the distance layout in a browser
