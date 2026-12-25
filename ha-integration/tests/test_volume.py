"""Tests for the volume command flow (volume.set and hassava/command_result)."""
from __future__ import annotations

import asyncio
from datetime import datetime, timezone

import pytest
from conftest import (
    FakeConnection,
    register_client,
    send_command_result,
    subscribe_client,
)
from homeassistant.exceptions import HomeAssistantError


def _registered_entity(hass, number_platform):
    """Register and subscribe a client; return (connection, entity)."""
    conn = FakeConnection()
    register_client(hass, conn, msg_id=1)
    subscribe_client(hass, conn, msg_id=2)
    return conn, number_platform.entities[0]


def test_volume_set_sends_command_and_resolves_on_matching_result(
    hass, hub, number_platform
):
    conn, entity = _registered_entity(hass, number_platform)

    async def scenario():
        task = asyncio.create_task(entity.async_set_native_value(0.3))
        await asyncio.sleep(0.01)  # let the command be sent

        assert len(conn.events) == 1
        subscription_id, event = conn.events[0]
        assert subscription_id == 2  # pushed on the subscription id
        assert event["type"] == "command"
        command = event["command"]
        assert command["command"] == "volume.set"
        assert command["arguments"] == {"volume": 0.3}
        assert command["id"]  # a uuid
        expires = datetime.fromisoformat(command["expires_at"])
        assert command["expires_at"].endswith("Z")
        remaining = (expires - datetime.now(timezone.utc)).total_seconds()
        assert 0 < remaining <= 30

        send_command_result(hass, conn, command["id"], "success")
        await task

    asyncio.run(scenario())

    # The entity state follows the client's confirmed result.
    assert entity.native_value == 0.3
    assert entity.state_writes >= 1
    log = hub.command_log
    assert len(log) == 1
    assert log[0].command == "volume.set"
    assert log[0].arguments == {"volume": 0.3}
    assert log[0].result == "success"


def test_volume_set_failed_result_raises_with_client_reason(
    hass, hub, number_platform
):
    conn, entity = _registered_entity(hass, number_platform)

    async def scenario():
        task = asyncio.create_task(entity.async_set_native_value(0.4))
        await asyncio.sleep(0.01)
        command = conn.events[0][1]["command"]
        send_command_result(
            hass, conn, command["id"], "failed", error="stream busy"
        )
        with pytest.raises(HomeAssistantError, match="stream busy"):
            await task

    asyncio.run(scenario())

    # No success was confirmed, so the state must not change.
    assert entity.native_value is None
    assert hub.command_log[0].result == "failed"
    assert hub.command_log[0].error == "stream busy"


def test_volume_set_unsupported_result_raises(hass, hub, number_platform):
    conn, entity = _registered_entity(hass, number_platform)

    async def scenario():
        task = asyncio.create_task(entity.async_set_native_value(0.4))
        await asyncio.sleep(0.01)
        command = conn.events[0][1]["command"]
        send_command_result(hass, conn, command["id"], "unsupported")
        with pytest.raises(HomeAssistantError, match="unsupported"):
            await task

    asyncio.run(scenario())
    assert entity.native_value is None


def test_volume_set_timeout_raises(hass, hub, number_platform):
    conn, entity = _registered_entity(hass, number_platform)
    hub.command_timeout = 0.05  # do not wait the real 10 seconds

    async def scenario():
        with pytest.raises(HomeAssistantError, match="did not confirm"):
            await entity.async_set_native_value(0.5)

    asyncio.run(scenario())

    assert entity.native_value is None
    assert hub.command_log[0].result == "timeout"
    # The pending command was cleaned up.
    assert hub.sessions["client-1"].pending == {}

    # A late result for the timed-out command is ignored, not an error.
    command_id = conn.events[0][1]["command"]["id"]
    send_command_result(hass, conn, command_id, "success")
    assert conn.results[-1] == (99, None)


def test_volume_set_offline_client_raises(hass, hub, number_platform):
    conn, entity = _registered_entity(hass, number_platform)
    conn.subscriptions[1]()  # disconnect (callback installed at register)

    async def scenario():
        with pytest.raises(HomeAssistantError, match="not connected"):
            await entity.async_set_native_value(0.5)

    asyncio.run(scenario())
    assert conn.events == []


def test_volume_set_unknown_client_raises(hass, hub, number_platform):
    entity = number_platform.entities  # no client registered at all
    assert entity == []

    async def scenario():
        with pytest.raises(HomeAssistantError, match="not connected"):
            await hub.async_set_volume("client-1", 0.5)

    asyncio.run(scenario())


def test_unknown_command_id_result_is_ignored(hass, hub):
    conn = FakeConnection()
    register_client(hass, conn, msg_id=1)
    subscribe_client(hass, conn, msg_id=2)

    # No command is pending; the result must be acknowledged and ignored.
    send_command_result(hass, conn, "no-such-command", "success")

    assert conn.results[-1] == (99, None)
    assert conn.errors == []
    assert hub.sessions["client-1"].pending == {}
    assert hub.command_log == []
