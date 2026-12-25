"""Test fakes for the Home Assistant APIs the integration uses.

The real HA package is too heavy for these unit tests, so this conftest
injects minimal stand-ins into sys.modules before the integration is
imported. The fakes mimic only what the integration touches.
"""
from __future__ import annotations

import sys
import types
from pathlib import Path
from types import SimpleNamespace

import pytest

# Make the integration importable as custom_components.hassava.
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))


def _install_fake_homeassistant() -> None:
    # --- voluptuous: the integration falls back to it when probatio is absent ---
    vol = types.ModuleType("voluptuous")

    class _Marker:
        def __init__(self, key, required=True):
            self.key = key
            self.required = required

        def __hash__(self):
            return hash((self.key, self.required))

        def __eq__(self, other):
            return (
                isinstance(other, _Marker)
                and (self.key, self.required) == (other.key, other.required)
            )

    def Required(key):
        return _Marker(key, True)

    def Optional(key):
        return _Marker(key, False)

    def In(container):
        def validator(value):
            if value not in container:
                raise ValueError(f"value {value!r} not in {container!r}")
            return value

        return validator

    class Schema:
        def __init__(self, schema):
            self.schema = dict(schema)

        def extend(self, other):
            merged = dict(self.schema)
            merged.update(other)
            return Schema(merged)

        def __call__(self, data):
            for key in self.schema:
                if (
                    isinstance(key, _Marker)
                    and key.required
                    and key.key not in data
                ):
                    raise ValueError(f"required key not provided: {key.key}")
            return data

    vol.Schema = Schema
    vol.Required = Required
    vol.Optional = Optional
    vol.In = In
    sys.modules["voluptuous"] = vol

    # --- homeassistant package tree ---
    ha = types.ModuleType("homeassistant")
    ha.__path__ = []
    sys.modules["homeassistant"] = ha

    core = types.ModuleType("homeassistant.core")

    def callback(func):
        return func

    class HomeAssistant:
        pass

    core.callback = callback
    core.HomeAssistant = HomeAssistant
    sys.modules["homeassistant.core"] = core

    exceptions = types.ModuleType("homeassistant.exceptions")

    class HomeAssistantError(Exception):
        pass

    exceptions.HomeAssistantError = HomeAssistantError
    sys.modules["homeassistant.exceptions"] = exceptions

    components = types.ModuleType("homeassistant.components")
    components.__path__ = []
    sys.modules["homeassistant.components"] = components

    websocket_api = types.ModuleType("homeassistant.components.websocket_api")
    websocket_api.BASE_COMMAND_MESSAGE_SCHEMA = Schema(
        {Required("type"): str, Required("id"): int}
    )

    def async_register_command(hass, cmd_type, handler, schema):
        hass.ws_commands[cmd_type] = {"handler": handler, "schema": schema}

    class ActiveConnection:
        pass

    websocket_api.async_register_command = async_register_command
    websocket_api.ActiveConnection = ActiveConnection
    sys.modules["homeassistant.components.websocket_api"] = websocket_api
    components.websocket_api = websocket_api

    number = types.ModuleType("homeassistant.components.number")

    class NumberMode:
        SLIDER = "slider"
        BOX = "box"

    class NumberEntity:
        hass = None
        state_writes = 0

        def async_write_ha_state(self):
            self.state_writes += 1

    number.NumberMode = NumberMode
    number.NumberEntity = NumberEntity
    sys.modules["homeassistant.components.number"] = number
    components.number = number

    config_entries = types.ModuleType("homeassistant.config_entries")

    class ConfigEntry:
        def __init__(self, entry_id="test-entry", domain="hassava"):
            self.entry_id = entry_id
            self.domain = domain

    class ConfigFlow:
        def __init_subclass__(cls, domain=None, **kwargs):
            super().__init_subclass__(**kwargs)
            cls.domain = domain

        def _async_current_entries(self):
            return getattr(self, "_current_entries", [])

        def async_create_entry(self, *, title, data):
            return {"type": "create_entry", "title": title, "data": data}

        def async_abort(self, *, reason):
            return {"type": "abort", "reason": reason}

    class ConfigEntriesManager:
        def __init__(self):
            self.forwarded = []
            self.unloaded = []

        async def async_forward_entry_setups(self, entry, platforms):
            self.forwarded.append((entry, list(platforms)))

        async def async_unload_platforms(self, entry, platforms):
            self.unloaded.append((entry, list(platforms)))
            return True

    config_entries.ConfigEntry = ConfigEntry
    config_entries.ConfigFlow = ConfigFlow
    config_entries.ConfigEntriesManager = ConfigEntriesManager
    sys.modules["homeassistant.config_entries"] = config_entries
    ha.config_entries = config_entries

    helpers = types.ModuleType("homeassistant.helpers")
    helpers.__path__ = []
    sys.modules["homeassistant.helpers"] = helpers

    cv = types.ModuleType("homeassistant.helpers.config_validation")

    def string(value):
        if not isinstance(value, str):
            raise ValueError("string expected")
        return value

    def positive_int(value):
        if not isinstance(value, int) or isinstance(value, bool) or value < 0:
            raise ValueError("positive int expected")
        return value

    cv.string = string
    cv.positive_int = positive_int
    sys.modules["homeassistant.helpers.config_validation"] = cv
    helpers.config_validation = cv

    entity = types.ModuleType("homeassistant.helpers.entity")

    class DeviceInfo(dict):
        pass

    entity.DeviceInfo = DeviceInfo
    sys.modules["homeassistant.helpers.entity"] = entity
    helpers.entity = entity

    device_registry = types.ModuleType("homeassistant.helpers.device_registry")

    class DeviceRegistry:
        def __init__(self):
            self.devices = {}
            self._next_id = 0

        def async_get_or_create(
            self, *, config_entry_id, identifiers, **kwargs
        ):
            key = frozenset(identifiers)
            device = self.devices.get(key)
            if device is None:
                self._next_id += 1
                device = SimpleNamespace(
                    id=f"device-{self._next_id}", identifiers=set(identifiers)
                )
                self.devices[key] = device
            for field_name, value in kwargs.items():
                setattr(device, field_name, value)
            return device

    def async_get(hass):
        return hass.device_registry

    device_registry.DeviceRegistry = DeviceRegistry
    device_registry.async_get = async_get
    sys.modules["homeassistant.helpers.device_registry"] = device_registry
    helpers.device_registry = device_registry


_install_fake_homeassistant()

from homeassistant.config_entries import ConfigEntriesManager, ConfigEntry  # noqa: E402
from homeassistant.helpers.device_registry import DeviceRegistry  # noqa: E402


class FakeConnection:
    """Stand-in for websocket_api.ActiveConnection."""

    def __init__(self, user_id="user-1"):
        self.subscriptions = {}
        self.results = []  # (msg_id, result)
        self.events = []  # (msg_id, event)
        self.errors = []  # (msg_id, code, message)
        # websocket_api.ActiveConnection.user is the authenticated User.
        self.user = SimpleNamespace(id=user_id) if user_id is not None else None

    def send_result(self, msg_id, result=None):
        self.results.append((msg_id, result))

    def send_event(self, msg_id, event):
        self.events.append((msg_id, event))

    def send_error(self, msg_id, code, message):
        self.errors.append((msg_id, code, message))


class FakeHass:
    """Stand-in for HomeAssistant: data, WS command registry, registries."""

    def __init__(self):
        self.data = {}
        self.ws_commands = {}
        self.device_registry = DeviceRegistry()
        self.config_entries = ConfigEntriesManager()


class FakeAddEntities:
    """Stand-in for the number platform's async_add_entities callback."""

    def __init__(self, hass):
        self.hass = hass
        self.entities = []

    def __call__(self, entities):
        for entity in entities:
            entity.hass = self.hass
            self.entities.append(entity)


@pytest.fixture
def hass():
    return FakeHass()


@pytest.fixture
def entry():
    return ConfigEntry()


@pytest.fixture
def add_entities(hass):
    return FakeAddEntities(hass)


@pytest.fixture
def number_platform(hass, entry, hub, add_entities):
    """Set up the number platform so the hub can add volume entities."""
    import asyncio

    from custom_components.hassava import number as number_platform_module

    asyncio.run(number_platform_module.async_setup_entry(hass, entry, add_entities))
    return add_entities


@pytest.fixture
def hub(hass, entry):
    """A set-up integration: entry set up, WS commands registered, hub ready."""
    import asyncio

    from custom_components.hassava import async_setup_entry
    from custom_components.hassava.const import DATA_HUB, DOMAIN

    asyncio.run(async_setup_entry(hass, entry))
    return hass.data[DOMAIN][DATA_HUB]


def register_client(hass, connection, client_id="client-1", name="Phone",
                    capabilities=("volume",), msg_id=1, user_id="user-1"):
    """Send a hassava/register message through the registered WS handler."""
    from custom_components.hassava.const import COMMAND_REGISTER

    connection.user = SimpleNamespace(id=user_id) if user_id is not None else None
    handler = hass.ws_commands[COMMAND_REGISTER]["handler"]
    handler(
        hass,
        connection,
        {
            "id": msg_id,
            "type": COMMAND_REGISTER,
            "client_id": client_id,
            "name": name,
            "platform": "android",
            "app_version": "0.1.0",
            "capabilities": list(capabilities),
        },
    )


def subscribe_client(hass, connection, msg_id=2):
    """Send a hassava/subscribe_commands message through the WS handler."""
    from custom_components.hassava.const import COMMAND_SUBSCRIBE

    handler = hass.ws_commands[COMMAND_SUBSCRIBE]["handler"]
    handler(hass, connection, {"id": msg_id, "type": COMMAND_SUBSCRIBE})


def send_command_result(hass, connection, command_id, result, error=None, msg_id=99):
    """Send a hassava/command_result message through the WS handler."""
    from custom_components.hassava.const import COMMAND_RESULT

    handler = hass.ws_commands[COMMAND_RESULT]["handler"]
    msg = {
        "id": msg_id,
        "type": COMMAND_RESULT,
        "command_id": command_id,
        "result": result,
    }
    if error is not None:
        msg["error"] = error
    handler(hass, connection, msg)
