"""Tests for the ask_background LLM tool (spec 07, build order step 5)."""
from __future__ import annotations

import asyncio
from types import SimpleNamespace

import pytest
from conftest import FakeConnection, register_client, subscribe_client
from homeassistant.core import Context
from homeassistant.helpers.llm import (
    LLM_API_ASSIST,
    LLM_API_HOME_ASSISTANT,
    LLMContext,
    ToolInput,
)

import custom_components.hassava.hub as hub_module
from custom_components.hassava.const import (
    CONF_AGENT_NAME,
    CONF_BACKGROUND_AGENT,
    EVENT_BACKGROUND_ANSWER,
    EVENT_BACKGROUND_PENDING,
)
from custom_components.hassava.llm import TOOL_ASK_BACKGROUND, async_get_tools


def _enable_agent(hub, **overrides):
    """Configure the background agent options on the hub's entry."""
    options = {CONF_BACKGROUND_AGENT: "conversation.hermes", CONF_AGENT_NAME: "Hermes"}
    options.update(overrides)
    hub.entry.options = options


def _registered(hass, user_id="user-1"):
    """Register and subscribe a client; return (connection, device_id)."""
    conn = FakeConnection(user_id=user_id)
    register_client(hass, conn, msg_id=1, user_id=user_id)
    subscribe_client(hass, conn, msg_id=2)
    device_id = conn.results[0][1]["device_id"]
    return conn, device_id


def _tools(hass, api_id=LLM_API_ASSIST):
    """The tools the integration offers to a conversation agent."""
    llm_context = LLMContext(
        context=Context(user_id="user-1"),
        language="en",
        device_id="device-1",
        agent_id="conversation.mistral",
    )
    return async_get_tools(hass, llm_context, api_id)


def _context(device_id, **overrides):
    """An LLM context for one tool call, as HA passes it to a tool."""
    kwargs = {
        "platform": "conversation",
        "context": Context(user_id="user-1"),
        "language": "en",
        "assistant": "conversation",
        "device_id": device_id,
        "agent_id": "conversation.mistral",
    }
    kwargs.update(overrides)
    return LLMContext(**kwargs)


def _call(hass, tool, query, device_id, **context_overrides):
    """Call the tool as a conversation agent does, then let the task finish."""

    async def scenario():
        result = await tool.async_call(
            hass,
            ToolInput(tool.name, {"query": query}),
            _context(device_id, **context_overrides),
        )
        # Drain the entry's background task, as HA's running loop would.
        for _ in range(3):
            await asyncio.sleep(0)
        return result

    return asyncio.run(scenario())


@pytest.fixture
def agent(monkeypatch):
    """Replace the conversation API with a recorder that answers at once."""
    calls = []

    async def fake_async_converse(
        hass,
        text,
        conversation_id=None,
        context=None,
        language=None,
        agent_id=None,
        device_id=None,
    ):
        calls.append(
            {
                "text": text,
                "language": language,
                "agent_id": agent_id,
                "user_id": context.user_id if context else None,
            }
        )
        return SimpleNamespace(
            response=SimpleNamespace(
                speech={"plain": {"speech": "You have two new emails."}}
            ),
            conversation_id="new-conversation",
        )

    monkeypatch.setattr(hub_module, "async_converse", fake_async_converse)
    return calls


def test_tool_is_offered_to_the_assist_api(hass, hub):
    """The tool is registered with HA's LLM API under the domain prefix."""
    _enable_agent(hub)
    tools = _tools(hass)
    assert tools is not None
    assert [tool.name for tool in tools.tools] == ["hassava__ask_background"]
    assert tools.tools[0].integration == "hassava"
    assert TOOL_ASK_BACKGROUND == "hassava__ask_background"


def test_tool_description_names_the_configured_agent(hass, hub):
    """The spoken name from the options is what the model and user hear."""
    _enable_agent(hub, **{CONF_AGENT_NAME: "Ada"})
    tool = _tools(hass).tools[0]
    assert "Ada" in tool.description
    assert "Hermes" not in tool.description
    # Spec 07: tell it not to use the tool for the calendar or device control.
    assert "calendar" in tool.description
    assert "control devices" in tool.description


def test_description_defaults_to_hermes(hass, hub):
    """Without options the suggested spoken name is still used."""
    assert "Hermes" in _tools(hass).tools[0].description


def test_tool_is_not_offered_for_other_apis(hass, hub):
    """This is a device feature, so HA's admin API does not get it."""
    _enable_agent(hub)
    assert _tools(hass, api_id=LLM_API_HOME_ASSISTANT) is None


def test_tool_is_not_offered_without_a_set_up_integration(hass):
    """An entry that is not set up has no hub to ask."""
    assert _tools(hass) is None


def test_tool_takes_one_required_query(hass, hub):
    """The parameter schema declares one required string, as in spec 07."""
    _enable_agent(hub)
    tool = _tools(hass).tools[0]
    assert tool.parameters({"query": "Any new email?"}) == {
        "query": "Any new email?"
    }
    with pytest.raises(ValueError):
        tool.parameters({})


def test_call_starts_a_request_and_returns_started(hass, hub, agent):
    """A call with a client's device id starts the request and says so."""
    _enable_agent(hub)
    conn, device_id = _registered(hass)
    tool = _tools(hass).tools[0]

    result = _call(hass, tool, "Any new email?", device_id)

    assert result.error is False
    assert result.data == {"status": "started"}
    pending = [e for _, e in conn.events if e["type"] == EVENT_BACKGROUND_PENDING]
    assert len(pending) == 1
    assert pending[0]["query"] == "Any new email?"
    assert pending[0]["agent_name"] == "Hermes"
    answers = [e for _, e in conn.events if e["type"] == EVENT_BACKGROUND_ANSWER]
    assert len(answers) == 1
    assert answers[0]["text"] == "You have two new emails."
    # The question and the language reach the configured agent, as a new
    # conversation each time.
    assert agent == [
        {
            "text": "Any new email?",
            "language": "en",
            "agent_id": "conversation.hermes",
            "user_id": "user-1",
        }
    ]


def test_call_binds_the_request_to_the_context_user(hass, hub, agent):
    """The HA user behind the conversation owns the request (spec 07)."""
    _enable_agent(hub)
    _, device_id = _registered(hass, user_id="user-2")
    tool = _tools(hass).tools[0]
    result = _call(
        hass,
        tool,
        "Any new email?",
        device_id,
        context=Context(user_id="user-2"),
    )
    assert result.data == {"status": "started"}
    assert agent[0]["user_id"] == "user-2"


def test_call_from_the_background_agent_itself_is_refused(hass, hub, agent):
    """Hermes cannot ask itself, so it cannot loop (spec 07 § Rules)."""
    _enable_agent(hub)
    _, device_id = _registered(hass)
    tool = _tools(hass).tools[0]

    result = _call(
        hass, tool, "Any new email?", device_id, agent_id="conversation.hermes"
    )

    assert result.error is True
    assert result.data == {"error": "Hermes cannot hand a question to itself"}
    assert hub.background_requests == {}
    assert agent == []


def test_refusal_without_a_configured_agent_reaches_the_model(hass, hub, agent):
    """The hub's refusal comes back as an error, never as started."""
    _, device_id = _registered(hass)
    tool = _tools(hass).tools[0]
    result = _call(hass, tool, "Any new email?", device_id)
    assert result.error is True
    assert result.data == {"error": "No background agent is configured"}
    assert agent == []


def test_refusal_for_a_device_that_is_not_a_client(hass, hub, agent):
    """A tool call from a device that never registered is refused."""
    _enable_agent(hub)
    tool = _tools(hass).tools[0]
    result = _call(hass, tool, "Any new email?", "device-999")
    assert result.error is True
    assert result.data == {"error": "Device device-999 is not a hassava client"}
    assert agent == []


def test_refusal_without_a_device_id(hass, hub, agent):
    """With no hassava device there is nowhere to send the answer."""
    _enable_agent(hub)
    tool = _tools(hass).tools[0]
    result = _call(hass, tool, "Any new email?", None)
    assert result.error is True
    assert "no device to send the answer to" in result.data["error"]
    assert agent == []


def test_refusal_when_three_requests_are_running(hass, hub, agent):
    """The fourth question of one client is refused with the real reason."""
    _enable_agent(hub)
    _, device_id = _registered(hass)
    tool = _tools(hass).tools[0]

    async def scenario():
        # Three starts in one step: no await, so all three still run.
        for _ in range(3):
            hub.start_background(device_id, "Any new email?", None, "user-1")
        return await tool.async_call(
            hass,
            ToolInput(tool.name, {"query": "Any new email?"}),
            _context(device_id),
        )

    result = asyncio.run(scenario())
    assert result.error is True
    assert "3 background requests running" in result.data["error"]


def test_questions_never_reach_the_log(hass, hub, agent, caplog):
    """Neither a started request nor a refusal logs the question."""
    caplog.set_level("DEBUG")
    _enable_agent(hub)
    _, device_id = _registered(hass)
    tool = _tools(hass).tools[0]

    _call(hass, tool, "What is in the email about the tax return?", device_id)
    _call(hass, tool, "What is in the email about the tax return?", None)

    assert "tax return" not in caplog.text
