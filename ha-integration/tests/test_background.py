"""Tests for the background agent direct route (spec 07, build order step 1)."""
from __future__ import annotations

import asyncio
import logging
from types import SimpleNamespace

import pytest
from conftest import (
    FakeConnection,
    register_client,
    send_background_ack,
    subscribe_client,
)
from homeassistant.exceptions import HomeAssistantError

import custom_components.hassava.hub as hub_module
from custom_components.hassava import async_unload_entry
from custom_components.hassava.const import (
    CONF_AGENT_NAME,
    CONF_BACKGROUND_AGENT,
    CONF_KEEP_ANSWERS_MINUTES,
    CONF_TIME_LIMIT_MINUTES,
    DOMAIN,
    EVENT_BACKGROUND_ANSWER,
    EVENT_BACKGROUND_PENDING,
    SERVICE_ASK_BACKGROUND,
)
from custom_components.hassava.hub import BackgroundRequest


def _enable_agent(hub, **overrides):
    """Configure the background agent options on the hub's entry."""
    options = {
        CONF_BACKGROUND_AGENT: "conversation.hermes",
        CONF_AGENT_NAME: "Hermes",
        CONF_TIME_LIMIT_MINUTES: 10,
        CONF_KEEP_ANSWERS_MINUTES: 60,
    }
    options.update(overrides)
    hub.entry.options = options


@pytest.fixture
def agent(monkeypatch):
    """Replace the conversation API with a controllable fake.

    behavior["mode"]: "success" (immediate), "error" (raises) or
    "wait" (blocks until behavior["event"] is set).
    """
    calls = []
    behavior = {"mode": "success", "event": None}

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
                "conversation_id": conversation_id,
                "language": language,
                "agent_id": agent_id,
                "user_id": context.user_id if context else None,
            }
        )
        if behavior["mode"] == "error":
            raise RuntimeError("agent exploded")
        if behavior["mode"] == "wait":
            await behavior["event"].wait()
        return SimpleNamespace(
            response=SimpleNamespace(
                speech={"plain": {"speech": "You have two new emails."}}
            ),
            conversation_id="new-conversation",
        )

    monkeypatch.setattr(hub_module, "async_converse", fake_async_converse)
    return SimpleNamespace(calls=calls, behavior=behavior)


def _registered(hass, user_id="user-1"):
    """Register and subscribe a client; return (connection, device_id)."""
    conn = FakeConnection(user_id=user_id)
    register_client(hass, conn, msg_id=1, user_id=user_id)
    subscribe_client(hass, conn, msg_id=2)
    device_id = conn.results[0][1]["device_id"]
    return conn, device_id


def _events_of_type(conn, event_type):
    return [event for _, event in conn.events if event["type"] == event_type]


def test_start_refused_without_agent_configured(hass, hub, agent):
    conn, device_id = _registered(hass)
    with pytest.raises(HomeAssistantError, match="No background agent"):
        hub.start_background(device_id, "Any new email?", None, "user-1")
    assert conn.events == []
    assert agent.calls == []


def test_start_refused_for_unknown_device(hass, hub, agent):
    _enable_agent(hub)
    with pytest.raises(HomeAssistantError, match="not a hassava client"):
        hub.start_background("device-999", "Any new email?", None, "user-1")
    assert agent.calls == []


def test_start_sends_pending_then_answer_on_completion(hass, hub, agent):
    _enable_agent(hub)
    conn, device_id = _registered(hass)

    async def scenario():
        request = hub.start_background(
            device_id, "Any new email?", None, "user-1"
        )
        # Returns at once, while the agent still runs.
        assert request.status == "running"

        pending = _events_of_type(conn, EVENT_BACKGROUND_PENDING)
        assert len(pending) == 1
        assert pending[0]["request_id"] == request.request_id
        assert pending[0]["query"] == "Any new email?"
        assert pending[0]["agent_name"] == "Hermes"
        assert conn.events[0][0] == 2  # pushed on the subscription id

        await asyncio.sleep(0.05)  # let the agent task finish

        answers = _events_of_type(conn, EVENT_BACKGROUND_ANSWER)
        assert len(answers) == 1
        answer = answers[0]
        assert answer["request_id"] == request.request_id
        assert answer["status"] == "success"
        assert answer["text"] == "You have two new emails."
        assert answer["age_seconds"] == 0
        assert request.status == "success"

    asyncio.run(scenario())

    # The agent got a new conversation, the configured agent, the HA
    # language (no language passed) and the asking user.
    assert agent.calls == [
        {
            "text": "Any new email?",
            "conversation_id": None,
            "language": "en",
            "agent_id": "conversation.hermes",
            "user_id": "user-1",
        }
    ]


def test_offline_answer_delivered_on_next_subscribe_once_after_ack(
    hass, hub, agent
):
    _enable_agent(hub)
    conn, device_id = _registered(hass)
    conn.subscriptions[1]()  # disconnect: the session goes offline

    async def scenario():
        request = hub.start_background(
            device_id, "Any new email?", None, "user-1"
        )
        await asyncio.sleep(0.05)  # the answer finishes while offline
        assert request.status == "success"
        assert _events_of_type(conn, EVENT_BACKGROUND_ANSWER) == []

        # The client reconnects and subscribes again.
        conn2 = FakeConnection(user_id="user-1")
        register_client(hass, conn2, msg_id=1, user_id="user-1")
        subscribe_client(hass, conn2, msg_id=2)

        # The subscribe result (msg_id=2) comes first, then the stored answer.
        # Check the specific msg_id: the registration result (msg_id=1) is
        # already in the order and must not satisfy this assertion.
        result_pos = conn2.order.index(("result", 2))
        event_pos = conn2.order.index(("event", 2))
        assert result_pos < event_pos
        answers = _events_of_type(conn2, EVENT_BACKGROUND_ANSWER)
        assert len(answers) == 1
        assert answers[0]["request_id"] == request.request_id
        assert answers[0]["status"] == "success"

        # Acknowledge: the answer is deleted and not sent again.
        send_background_ack(hass, conn2, request.request_id)
        assert conn2.results[-1] == (98, None)
        subscribe_client(hass, conn2, msg_id=5)
        assert len(_events_of_type(conn2, EVENT_BACKGROUND_ANSWER)) == 1
        assert hub.background_requests.get("client-1") is None

    asyncio.run(scenario())


def test_reregistration_during_request_does_not_lose_answer(hass, hub, agent):
    _enable_agent(hub)
    agent.behavior["mode"] = "wait"
    agent.behavior["event"] = asyncio.Event()
    conn, device_id = _registered(hass)

    async def scenario():
        request = hub.start_background(
            device_id, "Any new email?", None, "user-1"
        )
        # The client re-registers on a new connection (new session object).
        conn2 = FakeConnection(user_id="user-1")
        register_client(hass, conn2, msg_id=1, user_id="user-1")
        subscribe_client(hass, conn2, msg_id=2)
        # The store lives in the hub, keyed by client_id, so the request
        # survived the re-registration.
        assert request.request_id in hub.background_requests["client-1"]

        agent.behavior["event"].set()
        await asyncio.sleep(0.05)
        answers = _events_of_type(conn2, EVENT_BACKGROUND_ANSWER)
        assert len(answers) == 1
        assert answers[0]["request_id"] == request.request_id
        assert answers[0]["status"] == "success"

    asyncio.run(scenario())


def test_answer_never_delivered_to_a_different_user(hass, hub, agent):
    _enable_agent(hub)
    agent.behavior["mode"] = "wait"
    agent.behavior["event"] = asyncio.Event()
    conn, device_id = _registered(hass, user_id="user-1")

    async def scenario():
        request = hub.start_background(
            device_id, "Any new email?", None, "user-1"
        )
        conn.subscriptions[1]()  # user-1 goes offline

        # An offline session can be taken over by another user (spec 02).
        conn2 = FakeConnection(user_id="user-2")
        register_client(hass, conn2, msg_id=1, user_id="user-2")
        subscribe_client(hass, conn2, msg_id=2)

        agent.behavior["event"].set()
        await asyncio.sleep(0.05)
        # No pending and no answer may reach the other user's session.
        assert conn2.events == []

        # The asking user reconnects once the takeover session is offline
        # (an online session cannot be hijacked, spec 02) and gets the
        # stored answer.
        conn2.subscriptions[1]()
        conn3 = FakeConnection(user_id="user-1")
        register_client(hass, conn3, msg_id=1, user_id="user-1")
        subscribe_client(hass, conn3, msg_id=2)
        answers = _events_of_type(conn3, EVENT_BACKGROUND_ANSWER)
        assert len(answers) == 1
        assert answers[0]["request_id"] == request.request_id

    asyncio.run(scenario())


def test_agent_error_gives_failed_answer(hass, hub, agent):
    _enable_agent(hub)
    agent.behavior["mode"] = "error"
    conn, device_id = _registered(hass)

    async def scenario():
        request = hub.start_background(
            device_id, "Any new email?", None, "user-1"
        )
        await asyncio.sleep(0.05)
        assert request.status == "failed"
        answers = _events_of_type(conn, EVENT_BACKGROUND_ANSWER)
        assert len(answers) == 1
        assert answers[0]["status"] == "failed"
        # The exception class name is reported, never question or answer
        # content.
        assert answers[0]["text"] == (
            "The background agent returned an error (RuntimeError)"
        )

    asyncio.run(scenario())


def test_agent_error_response_gives_failed_answer(hass, hub, monkeypatch):
    """async_converse returns an agent's HomeAssistantError as an error
    response (with the error message as speech) instead of raising it.
    That must never be reported as a successful answer — found while
    testing against a real HA."""
    _enable_agent(hub)
    conn, device_id = _registered(hass)

    async def fake_async_converse(
        hass,
        text,
        conversation_id=None,
        context=None,
        language=None,
        agent_id=None,
        device_id=None,
    ):
        return SimpleNamespace(
            response=SimpleNamespace(
                speech={"plain": {"speech": "Sorry, something went wrong"}},
                error_code="unknown",
                response_type="error",
            ),
            conversation_id="c1",
        )

    monkeypatch.setattr(hub_module, "async_converse", fake_async_converse)

    async def scenario():
        request = hub.start_background(
            device_id, "Any new email?", None, "user-1"
        )
        await asyncio.sleep(0.05)
        assert request.status == "failed"
        answers = _events_of_type(conn, EVENT_BACKGROUND_ANSWER)
        assert len(answers) == 1
        assert answers[0]["status"] == "failed"
        assert "agent error response" in answers[0]["text"]
        # The error speech must not be delivered as a successful answer.
        assert answers[0]["text"] != "Sorry, something went wrong"

    asyncio.run(scenario())


def test_time_limit_gives_failed_answer(hass, hub, agent):
    _enable_agent(hub)
    hub._time_limit_seconds = lambda: 0.05  # do not wait the real 10 minutes
    agent.behavior["mode"] = "wait"
    agent.behavior["event"] = asyncio.Event()  # never set
    conn, device_id = _registered(hass)

    async def scenario():
        request = hub.start_background(
            device_id, "Any new email?", None, "user-1"
        )
        await asyncio.sleep(0.2)
        assert request.status == "failed"
        answers = _events_of_type(conn, EVENT_BACKGROUND_ANSWER)
        assert len(answers) == 1
        assert answers[0]["status"] == "failed"
        assert answers[0]["text"] == "The background agent did not answer in time"

    asyncio.run(scenario())


def test_max_three_running_requests_per_client(hass, hub, agent):
    _enable_agent(hub)
    agent.behavior["mode"] = "wait"
    agent.behavior["event"] = asyncio.Event()
    conn, device_id = _registered(hass)

    async def scenario():
        for _ in range(3):
            hub.start_background(device_id, "Question?", None, "user-1")
        with pytest.raises(HomeAssistantError, match="already has 3"):
            hub.start_background(device_id, "Question?", None, "user-1")
        agent.behavior["event"].set()
        await asyncio.sleep(0.05)

    asyncio.run(scenario())


def test_ack_unknown_id_ignored_and_wrong_user_cannot_delete(hass, hub, agent):
    _enable_agent(hub)
    conn, device_id = _registered(hass)

    async def scenario():
        request = hub.start_background(
            device_id, "Any new email?", None, "user-1"
        )
        await asyncio.sleep(0.05)

        # Unknown ids are ignored, and the result is still sent.
        send_background_ack(hass, conn, "no-such-request")
        assert conn.results[-1] == (98, None)
        assert request.request_id in hub.background_requests["client-1"]

        # A session of another user cannot delete the answer.
        conn.subscriptions[1]()  # user-1 offline
        conn2 = FakeConnection(user_id="user-2")
        register_client(hass, conn2, msg_id=1, user_id="user-2")
        subscribe_client(hass, conn2, msg_id=2)
        send_background_ack(hass, conn2, request.request_id)
        assert request.request_id in hub.background_requests["client-1"]

        # The asking user's ack deletes it (once the takeover session is
        # offline; an online session cannot be hijacked, spec 02).
        conn2.subscriptions[1]()
        conn3 = FakeConnection(user_id="user-1")
        register_client(hass, conn3, msg_id=1, user_id="user-1")
        subscribe_client(hass, conn3, msg_id=2)
        send_background_ack(hass, conn3, request.request_id)
        assert hub.background_requests.get("client-1") is None

    asyncio.run(scenario())


def test_running_pending_resent_on_subscribe(hass, hub, agent):
    _enable_agent(hub)
    agent.behavior["mode"] = "wait"
    agent.behavior["event"] = asyncio.Event()
    conn, device_id = _registered(hass)

    async def scenario():
        request = hub.start_background(
            device_id, "Any new email?", None, "user-1"
        )
        conn.subscriptions[1]()  # offline while the request runs

        conn2 = FakeConnection(user_id="user-1")
        register_client(hass, conn2, msg_id=1, user_id="user-1")
        subscribe_client(hass, conn2, msg_id=2)
        pendings = _events_of_type(conn2, EVENT_BACKGROUND_PENDING)
        assert len(pendings) == 1
        assert pendings[0]["request_id"] == request.request_id

        agent.behavior["event"].set()
        await asyncio.sleep(0.05)
        answers = _events_of_type(conn2, EVENT_BACKGROUND_ANSWER)
        assert len(answers) == 1
        assert answers[0]["status"] == "success"

    asyncio.run(scenario())


def test_answer_older_than_keep_answers_is_dropped(hass, hub, agent):
    _enable_agent(hub)
    hub._keep_answers_seconds = lambda: 0.05  # do not wait the real hour
    conn, device_id = _registered(hass)
    conn.subscriptions[1]()  # offline when the answer finishes

    async def scenario():
        request = hub.start_background(
            device_id, "Any new email?", None, "user-1"
        )
        await asyncio.sleep(0.05)
        assert request.status == "success"
        await asyncio.sleep(0.1)  # now older than the keep period

        conn2 = FakeConnection(user_id="user-1")
        register_client(hass, conn2, msg_id=1, user_id="user-1")
        subscribe_client(hass, conn2, msg_id=2)
        assert _events_of_type(conn2, EVENT_BACKGROUND_ANSWER) == []
        assert hub.background_requests.get("client-1") is None

    asyncio.run(scenario())


def test_ask_background_action_starts_request(hass, hub, agent):
    _enable_agent(hub)
    conn, device_id = _registered(hass)

    async def scenario():
        await hass.services.async_call(
            DOMAIN,
            SERVICE_ASK_BACKGROUND,
            {"device_id": device_id, "query": "Any new email?"},
            user_id="user-1",
        )
        pendings = _events_of_type(conn, EVENT_BACKGROUND_PENDING)
        assert len(pendings) == 1
        request = hub.background_requests["client-1"][
            pendings[0]["request_id"]
        ]
        # The request is bound to the user behind the action call.
        assert request.user_id == "user-1"
        await asyncio.sleep(0.05)
        answers = _events_of_type(conn, EVENT_BACKGROUND_ANSWER)
        assert len(answers) == 1
        assert answers[0]["status"] == "success"

    asyncio.run(scenario())
    assert agent.calls[0]["user_id"] == "user-1"


def test_ask_background_action_refused_for_unknown_device(hass, hub, agent):
    _enable_agent(hub)

    async def scenario():
        with pytest.raises(HomeAssistantError, match="not a hassava client"):
            await hass.services.async_call(
                DOMAIN,
                SERVICE_ASK_BACKGROUND,
                {"device_id": "device-999", "query": "Any new email?"},
                user_id="user-1",
            )

    asyncio.run(scenario())


def test_ask_background_action_refused_when_not_set_up(hass, entry, agent):
    from custom_components.hassava import async_setup_entry

    asyncio.run(async_setup_entry(hass, entry))
    asyncio.run(async_unload_entry(hass, entry))

    async def scenario():
        with pytest.raises(HomeAssistantError, match="not set up"):
            await hass.services.async_call(
                DOMAIN,
                SERVICE_ASK_BACKGROUND,
                {"device_id": "device-1", "query": "Any new email?"},
                user_id="user-1",
            )

    asyncio.run(scenario())


def test_unload_cancels_running_request(hass, hub, entry, agent):
    _enable_agent(hub)
    agent.behavior["mode"] = "wait"
    agent.behavior["event"] = asyncio.Event()  # never set
    conn, device_id = _registered(hass)

    async def scenario():
        hub.start_background(device_id, "Any new email?", None, "user-1")
        tasks = list(entry._background_tasks)
        assert len(tasks) == 1

        assert await async_unload_entry(hass, entry) is True
        await asyncio.sleep(0.05)
        assert all(task.done() for task in tasks)
        assert any(task.cancelled() for task in tasks)
        # No answer was delivered for the cancelled request.
        assert _events_of_type(conn, EVENT_BACKGROUND_ANSWER) == []

    asyncio.run(scenario())


def test_questions_and_answers_are_not_logged(hass, hub, agent, caplog):
    _enable_agent(hub)
    conn, device_id = _registered(hass)

    async def scenario():
        with caplog.at_level(logging.DEBUG):
            hub.start_background(device_id, "Any new email?", None, "user-1")
            await asyncio.sleep(0.05)

    asyncio.run(scenario())

    assert hub.command_log == []
    assert "Any new email?" not in caplog.text
    assert "You have two new emails." not in caplog.text


def test_ask_agent_starts_new_conversation_and_extracts_plain_speech(
    hass, monkeypatch
):
    """The HA conversation API call shape and text extraction (spec 07)."""
    captured = {}

    async def fake_async_converse(
        hass,
        text,
        conversation_id=None,
        context=None,
        language=None,
        agent_id=None,
        device_id=None,
    ):
        captured.update(
            text=text,
            conversation_id=conversation_id,
            language=language,
            agent_id=agent_id,
            user_id=context.user_id,
        )
        return SimpleNamespace(
            response=SimpleNamespace(
                speech={"plain": {"speech": "You have two new emails."}}
            )
        )

    monkeypatch.setattr(hub_module, "async_converse", fake_async_converse)
    request = BackgroundRequest(
        request_id="r1",
        client_id="client-1",
        device_id="device-1",
        query="Any new email?",
        language="nl",
        user_id="user-1",
        agent_id="conversation.hermes",
        agent_name="Hermes",
        time_limit_seconds=60,
    )
    text = asyncio.run(hub_module._async_ask_agent(hass, request))

    assert text == "You have two new emails."
    assert captured == {
        "text": "Any new email?",
        "conversation_id": None,  # a new conversation per request
        "language": "nl",
        "agent_id": "conversation.hermes",
        "user_id": "user-1",
    }
