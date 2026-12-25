# One-off automations by voice

Status: designed with the owner on 2026-12-25. Deliberately not part of
milestone 4; scheduled after it. Tracked in issue #23.

The assistant can create a temporary, one-off automation in HA — "close the
curtains at ten tonight", "turn off the lights when I leave". HA stays the
brain: the automation lives in HA, not on a client, so it fires even when
every client is off.

## Design

- **Creation.** Through the companion integration's LLM tool
  `schedule_one_off(trigger, action)`, offered through HA's LLM API like
  `control_client` (spec 02). The assistant confirms the time or trigger and
  the action with the user before creating anything.
- **Triggers.** Two kinds: a time (at a clock time or after a delay) or a
  simple state trigger (an entity reaching a state, such as a person leaving
  home).
- **Actions.** Restricted to an owner-configured allowlist of HA service
  domains; a one-off whose action falls outside the allowlist is refused.
  This sits next to the rule that clients never run arbitrary commands from
  the language model (spec 02 § Safety): the allowlist is the bound here.
- **Cleanup.** Each one-off deletes itself after it fires, or at a maximum
  horizon when it never fires.
- **Visibility.** Pending one-offs appear in HA as entities, so they can be
  seen and cancelled from the dashboard or an automation.

## Acceptance criteria

- [ ] "Close the curtains at ten tonight", said to the phone, creates a one-off that fires and deletes itself
- [ ] A state-trigger one-off ("turn off the lights when I leave") fires on the trigger
- [ ] An action outside the allowlist is refused
- [ ] A pending one-off is visible in HA and can be cancelled there
