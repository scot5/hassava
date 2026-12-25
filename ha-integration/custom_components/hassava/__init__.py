"""The hassava companion integration.

A client registers over its own HA WebSocket connection, appears as an HA
device with entities, and receives commands as events on a subscription
(wire protocol, spec 02).
"""
from __future__ import annotations

import logging

try:
    import probatio as vol  # HA 2026.9+ validation engine
except ImportError:  # older HA versions
    import voluptuous as vol

from homeassistant.components import websocket_api
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import config_validation as cv

from .const import (
    COMMAND_REGISTER,
    COMMAND_RESULT,
    COMMAND_SUBSCRIBE,
    DATA_HUB,
    DATA_WS_REGISTERED,
    DOMAIN,
    PLATFORMS,
    RESULT_VALUES,
)
from .hub import HassavaHub

_LOGGER = logging.getLogger(__name__)

# Each schema declares its own "type" literal: on HA 2026.12 (probatio)
# undeclared keys are rejected, so a schema without "type" refuses every
# message ("not a valid option at 'type'"). Found against a real HA.
REGISTER_SCHEMA = websocket_api.BASE_COMMAND_MESSAGE_SCHEMA.extend(
    {
        vol.Required("type"): COMMAND_REGISTER,
        vol.Required("client_id"): cv.string,
        vol.Required("name"): cv.string,
        vol.Required("platform"): cv.string,
        vol.Required("app_version"): cv.string,
        vol.Required("capabilities"): [cv.string],
    }
)

SUBSCRIBE_SCHEMA = websocket_api.BASE_COMMAND_MESSAGE_SCHEMA.extend(
    {vol.Required("type"): COMMAND_SUBSCRIBE}
)

COMMAND_RESULT_SCHEMA = websocket_api.BASE_COMMAND_MESSAGE_SCHEMA.extend(
    {
        vol.Required("type"): COMMAND_RESULT,
        vol.Required("command_id"): cv.string,
        vol.Required("result"): vol.In(RESULT_VALUES),
        vol.Optional("error"): cv.string,
    }
)


def _get_hub(hass: HomeAssistant) -> HassavaHub | None:
    """Return the hub, or None when the config entry is not set up."""
    data = hass.data.get(DOMAIN) or {}
    return data.get(DATA_HUB)


@callback
def _handle_register(hass: HomeAssistant, connection, msg: dict) -> None:
    """Register a client: create or update its HA device and session."""
    hub = _get_hub(hass)
    if hub is None:
        connection.send_error(msg["id"], "not_loaded", "hassava is not set up")
        return
    # The session belongs to the HA user behind this connection (spec 02).
    user = getattr(connection, "user", None)
    try:
        device_id = hub.register_client(
            connection,
            msg["id"],
            msg["client_id"],
            msg["name"],
            msg["platform"],
            msg["app_version"],
            msg["capabilities"],
            user_id=user.id if user is not None else None,
        )
    except HomeAssistantError as error:
        connection.send_error(msg["id"], "unauthorized", str(error))
        return
    connection.send_result(msg["id"], {"device_id": device_id})


@callback
def _handle_subscribe(hass: HomeAssistant, connection, msg: dict) -> None:
    """Subscribe a registered client to commands pushed as events."""
    hub = _get_hub(hass)
    if hub is None:
        connection.send_error(msg["id"], "not_loaded", "hassava is not set up")
        return
    session = hub.session_for_connection(connection)
    if session is None:
        connection.send_error(
            msg["id"], "not_registered", "Register this client before subscribing"
        )
        return
    hub.subscribe(session, msg["id"])
    connection.send_result(msg["id"])


@callback
def _handle_command_result(hass: HomeAssistant, connection, msg: dict) -> None:
    """Complete the pending command with the client's result."""
    hub = _get_hub(hass)
    if hub is not None:
        # Unknown command ids are ignored inside the hub.
        hub.handle_command_result(connection, msg)
    connection.send_result(msg["id"])


async def async_setup_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    """Set up the hub and register the WebSocket commands once.

    WS commands are global to the HA instance, not per config entry, so
    they are registered behind a flag in hass.data.
    """
    data = hass.data.setdefault(DOMAIN, {})
    if DATA_HUB not in data:
        data[DATA_HUB] = HassavaHub(hass, entry)
    if not data.get(DATA_WS_REGISTERED):
        websocket_api.async_register_command(
            hass, COMMAND_REGISTER, _handle_register, REGISTER_SCHEMA
        )
        websocket_api.async_register_command(
            hass, COMMAND_SUBSCRIBE, _handle_subscribe, SUBSCRIBE_SCHEMA
        )
        websocket_api.async_register_command(
            hass, COMMAND_RESULT, _handle_command_result, COMMAND_RESULT_SCHEMA
        )
        data[DATA_WS_REGISTERED] = True
    await hass.config_entries.async_forward_entry_setups(entry, PLATFORMS)
    return True


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    """Unload the entry.

    The WS commands stay registered: they are global and their handlers
    look the hub up in hass.data at call time.
    """
    unload_ok = await hass.config_entries.async_unload_platforms(entry, PLATFORMS)
    if unload_ok:
        hass.data[DOMAIN].pop(DATA_HUB, None)
    return unload_ok
