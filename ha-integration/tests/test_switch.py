"""Tests for the background agent switch (spec 07)."""
from __future__ import annotations

import asyncio

import pytest
from conftest import FakeConnection, register_client, subscribe_client
from homeassistant.exceptions import HomeAssistantError

from custom_components.hassava.const import (
    CONF_BACKGROUND_AGENT,
    CONF_ENABLED,
    SWITCH_BACKGROUND_AGENT,
)


def _enable_agent(hub, **overrides):
    options = {CONF_BACKGROUND_AGENT: "conversation.hermes"}
    options.update(overrides)
    hub.entry.options = options


def test_switch_is_on_by_default(hass, entry, hub, switch_platform):
    """An install that never touched the switch keeps working."""
    assert switch_platform.is_on is True
    assert hub.background_enabled is True
    assert len(entry.options) == 0


def test_switch_is_named_for_the_feature_not_the_agent(hass, hub, switch_platform):
    """Any capable agent can fill the role, so the name is the feature's."""
    assert switch_platform.name == SWITCH_BACKGROUND_AGENT
    assert switch_platform.unique_id == "test-entry_background_agent"
    assert switch_platform.entity_id == "switch.background_agent"


def test_turning_the_switch_off_is_stored_in_the_options(hass, entry, hub,
                                                        switch_platform):
    """The choice survives a restart: it lives in the entry's options."""
    _enable_agent(hub)

    asyncio.run(switch_platform.async_turn_off())

    assert switch_platform.is_on is False
    assert hub.background_enabled is False
    assert entry.options[CONF_ENABLED] is False
    # The rest of the options are kept.
    assert entry.options[CONF_BACKGROUND_AGENT] == "conversation.hermes"
    assert switch_platform.state_writes == 1

    asyncio.run(switch_platform.async_turn_on())
    assert switch_platform.is_on is True
    assert entry.options[CONF_ENABLED] is True
    assert switch_platform.state_writes == 2


def test_the_feature_refuses_while_switched_off(hass, hub, switch_platform):
    """Both routes are off, not only the LLM tool (spec 07 § Rules)."""
    _enable_agent(hub)
    conn = FakeConnection()
    register_client(hass, conn, msg_id=1)
    subscribe_client(hass, conn, msg_id=2)
    device_id = conn.results[0][1]["device_id"]

    asyncio.run(switch_platform.async_turn_off())

    with pytest.raises(HomeAssistantError, match="switched off"):
        hub.start_background(device_id, "Any new email?", None, "user-1")
    assert conn.events == []
