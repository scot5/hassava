"""Tests for entry setup, the WS command registration guard and the config flow."""
from __future__ import annotations

import asyncio

from custom_components.hassava import async_setup_entry, async_unload_entry
from custom_components.hassava.config_flow import (
    HassavaConfigFlow,
    HassavaOptionsFlow,
)
from custom_components.hassava.const import (
    COMMAND_BACKGROUND_ACK,
    COMMAND_REGISTER,
    COMMAND_RESULT,
    COMMAND_SUBSCRIBE,
    CONF_AGENT_NAME,
    CONF_ALLOWED_AGENTS,
    CONF_BACKGROUND_AGENT,
    CONF_DO_NOT_FORWARD_FOR,
    CONF_ENABLED,
    CONF_FORWARD_FOR,
    CONF_KEEP_ANSWERS_MINUTES,
    CONF_TIME_LIMIT_MINUTES,
    DATA_HUB,
    DEFAULT_DO_NOT_FORWARD_FOR,
    DEFAULT_FORWARD_FOR,
    DOMAIN,
    SERVICE_ASK_BACKGROUND,
)


def test_setup_registers_ws_commands_once(hass, entry):
    asyncio.run(async_setup_entry(hass, entry))
    first_hub = hass.data[DOMAIN][DATA_HUB]
    assert set(hass.ws_commands) == {
        COMMAND_REGISTER,
        COMMAND_SUBSCRIBE,
        COMMAND_RESULT,
        COMMAND_BACKGROUND_ACK,
    }
    assert hass.config_entries.forwarded == [(entry, ["number", "switch"])]
    assert (DOMAIN, SERVICE_ASK_BACKGROUND) in hass.services.services

    # A second setup (e.g. after a reload) must not duplicate the global
    # WS commands and must keep the same hub.
    asyncio.run(async_setup_entry(hass, entry))
    assert hass.data[DOMAIN][DATA_HUB] is first_hub
    assert len(hass.ws_commands) == 4
    assert len(hass.services.services) == 1


def test_unload_entry_removes_hub_but_keeps_ws_commands(hass, entry):
    asyncio.run(async_setup_entry(hass, entry))
    assert asyncio.run(async_unload_entry(hass, entry)) is True
    assert DATA_HUB not in hass.data[DOMAIN]
    assert len(hass.ws_commands) == 4  # global commands stay registered
    # The action stays registered too; its handler refuses when the
    # integration is not set up.
    assert (DOMAIN, SERVICE_ASK_BACKGROUND) in hass.services.services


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


def test_options_flow_shows_form_with_defaults():
    flow = HassavaOptionsFlow()
    result = asyncio.run(flow.async_step_init())
    assert result["type"] == "form"
    assert result["step_id"] == "init"
    # The fake schema applies marker defaults like real voluptuous.
    data = result["data_schema"]({})
    assert data[CONF_FORWARD_FOR] == DEFAULT_FORWARD_FOR
    assert data[CONF_DO_NOT_FORWARD_FOR] == DEFAULT_DO_NOT_FORWARD_FOR
    assert data[CONF_ALLOWED_AGENTS] == []
    # Empty name: the chosen agent entity's own name is used (spec 07).
    assert data[CONF_AGENT_NAME] == ""
    assert data[CONF_TIME_LIMIT_MINUTES] == 10
    assert data[CONF_KEEP_ANSWERS_MINUTES] == 60
    assert CONF_BACKGROUND_AGENT not in data  # optional, no default


def test_options_flow_saves_submitted_options():
    flow = HassavaOptionsFlow()
    submitted = {
        CONF_BACKGROUND_AGENT: "conversation.hermes",
        CONF_AGENT_NAME: "",
        CONF_FORWARD_FOR: "email and web lookups",
        CONF_DO_NOT_FORWARD_FOR: "lights",
        CONF_ALLOWED_AGENTS: ["conversation.mistral"],
        CONF_TIME_LIMIT_MINUTES: 5,
        CONF_KEEP_ANSWERS_MINUTES: 30,
    }
    result = asyncio.run(flow.async_step_init(submitted))
    assert result == {
        "type": "create_entry",
        "title": "",
        "data": submitted,
    }


def test_options_flow_saved_values_shown_and_agent_clearable(entry):
    """Saved options pre-fill the form; clearing the agent removes it."""
    entry.options = {
        CONF_BACKGROUND_AGENT: "conversation.hermes",
        CONF_AGENT_NAME: "Custom",
        CONF_TIME_LIMIT_MINUTES: 5,
        CONF_KEEP_ANSWERS_MINUTES: 30,
    }
    flow = HassavaOptionsFlow()
    flow.config_entry = entry

    # The form shows saved values as defaults/suggestions.
    result = asyncio.run(flow.async_step_init())
    assert result["type"] == "form"
    schema = result["data_schema"]

    # The agent field carries the saved value as suggested_value (not default),
    # so the frontend shows it but the user can still clear it.
    agent_marker = next(
        k for k in schema.schema if getattr(k, "key", None) == CONF_BACKGROUND_AGENT
    )
    assert agent_marker.description.get("suggested_value") == "conversation.hermes"
    # No default that would prevent clearing: the schema must not auto-fill it.
    assert agent_marker.default != "conversation.hermes"

    # Schema validation: saved defaults are applied for name/limits, but the
    # agent is NOT auto-filled (suggested_value is frontend-only).
    data = schema({})
    assert data[CONF_AGENT_NAME] == "Custom"
    assert data[CONF_TIME_LIMIT_MINUTES] == 5
    assert data[CONF_KEEP_ANSWERS_MINUTES] == 30
    assert CONF_BACKGROUND_AGENT not in data

    # Clearing the agent: submit without it, validated through the schema.
    submitted = {
        CONF_AGENT_NAME: "Custom",
        CONF_TIME_LIMIT_MINUTES: 5,
        CONF_KEEP_ANSWERS_MINUTES: 30,
    }
    validated = schema(submitted)
    assert CONF_BACKGROUND_AGENT not in validated

    result = asyncio.run(flow.async_step_init(validated))
    assert result["type"] == "create_entry"
    assert CONF_BACKGROUND_AGENT not in result["data"]
    assert result["data"][CONF_AGENT_NAME] == "Custom"


def test_options_flow_allowed_agents_is_a_multiple_entity_selector():
    """HA's conversation-agent selector holds one agent, so pick entities.

    Building the form with an option a selector does not declare is what
    broke the options flow on a real instance (400 Bad Request): the fake
    selectors reject undeclared options like HA does (spec 07).
    """
    flow = HassavaOptionsFlow()
    result = asyncio.run(flow.async_step_init())
    schema = result["data_schema"]
    marker = next(
        key for key in schema.schema if getattr(key, "key", None) == CONF_ALLOWED_AGENTS
    )
    field = schema.schema[marker]
    assert type(field).__name__ == "EntitySelector"
    assert field.config.domain == "conversation"
    assert field.config.multiple is True


def test_options_flow_routing_fields_are_multiline_text():
    """The two routing texts are free text, so they get a text area."""
    flow = HassavaOptionsFlow()
    result = asyncio.run(flow.async_step_init())
    schema = result["data_schema"]
    for key_name in (CONF_FORWARD_FOR, CONF_DO_NOT_FORWARD_FOR):
        marker = next(
            key for key in schema.schema if getattr(key, "key", None) == key_name
        )
        field = schema.schema[marker]
        assert type(field).__name__ == "TextSelector"
        assert field.config.multiline is True


def test_options_save_keeps_the_switch_state(entry):
    """Saving the form must not switch the feature back on (spec 07)."""
    entry.options = {CONF_ENABLED: False, CONF_AGENT_NAME: "Custom"}
    flow = HassavaOptionsFlow()
    flow.config_entry = entry

    result = asyncio.run(flow.async_step_init({CONF_AGENT_NAME: "Custom"}))

    assert result["data"][CONF_ENABLED] is False
    assert result["data"][CONF_AGENT_NAME] == "Custom"


def test_config_flow_offers_options_flow(entry):
    flow = HassavaConfigFlow.async_get_options_flow(entry)
    assert isinstance(flow, HassavaOptionsFlow)
