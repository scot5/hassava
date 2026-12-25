"""Tests for entry setup, the WS command registration guard and the config flow."""
from __future__ import annotations

import asyncio

from custom_components.hassava import async_setup_entry, async_unload_entry
from custom_components.hassava.config_flow import HassavaConfigFlow
from custom_components.hassava.const import (
    COMMAND_REGISTER,
    COMMAND_RESULT,
    COMMAND_SUBSCRIBE,
    DATA_HUB,
    DOMAIN,
)


def test_setup_registers_ws_commands_once(hass, entry):
    asyncio.run(async_setup_entry(hass, entry))
    first_hub = hass.data[DOMAIN][DATA_HUB]
    assert set(hass.ws_commands) == {
        COMMAND_REGISTER,
        COMMAND_SUBSCRIBE,
        COMMAND_RESULT,
    }
    assert hass.config_entries.forwarded == [(entry, ["number"])]

    # A second setup (e.g. after a reload) must not duplicate the global
    # WS commands and must keep the same hub.
    asyncio.run(async_setup_entry(hass, entry))
    assert hass.data[DOMAIN][DATA_HUB] is first_hub
    assert len(hass.ws_commands) == 3


def test_unload_entry_removes_hub_but_keeps_ws_commands(hass, entry):
    asyncio.run(async_setup_entry(hass, entry))
    assert asyncio.run(async_unload_entry(hass, entry)) is True
    assert DATA_HUB not in hass.data[DOMAIN]
    assert len(hass.ws_commands) == 3  # global commands stay registered


def test_config_flow_creates_entry():
    flow = HassavaConfigFlow()
    result = asyncio.run(flow.async_step_user())
    assert result["type"] == "create_entry"
    assert result["title"] == "hassava"


def test_config_flow_aborts_when_an_entry_exists():
    flow = HassavaConfigFlow()
    flow._current_entries = [object()]
    result = asyncio.run(flow.async_step_user())
    assert result == {"type": "abort", "reason": "single_instance_allowed"}
