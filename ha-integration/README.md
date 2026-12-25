# hassava Home Assistant integration

Custom component that lets hassava clients register over their own HA
WebSocket connection, appear as HA devices with entities (milestone 3: a
volume number entity), and receive commands from HA. See
`docs/spec/02-device-control.md` for the wire protocol.

## Install

1. Copy `custom_components/hassava` into HA's `config/custom_components/`
   so the path reads `config/custom_components/hassava/manifest.json`.
2. Restart Home Assistant.
3. Add the integration under **Settings → Devices & services → Add
   integration → hassava**. It is a single instance and needs no
   credentials.

Developed against HA 2026.12.3 (validation engine `probatio`, with a
fallback to `voluptuous` on older versions).

## Tests

```
python -m pip install -r requirements_test.txt
python -m pytest
```

Run from this directory. The tests use fakes for the HA APIs, so a real
Home Assistant install is not needed.
