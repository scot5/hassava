"""Tests for command subscription (hassava/subscribe_commands) and disconnects."""
from __future__ import annotations

from conftest import FakeConnection, register_client, subscribe_client


def test_subscribe_without_register_errors(hass, hub):
    conn = FakeConnection()
    subscribe_client(hass, conn, msg_id=7)

    assert conn.errors == [
        (7, "not_registered", "Register this client before subscribing")
    ]
    assert conn.results == []
    assert conn.subscriptions == {}


def test_subscribe_success_stores_subscription(hass, hub):
    conn = FakeConnection()
    register_client(hass, conn, msg_id=1)
    subscribe_client(hass, conn, msg_id=2)

    assert conn.results == [(1, {"device_id": "device-1"}), (2, None)]
    # The disconnect callback was installed at register time (key 1);
    # subscribing only records the id commands are pushed on.
    assert 1 in conn.subscriptions
    assert hub.sessions["client-1"].subscription_id == 2


def test_disconnect_callback_marks_session_offline_and_entity_unavailable(
    hass, hub, number_platform
):
    conn = FakeConnection()
    register_client(hass, conn, msg_id=1)
    subscribe_client(hass, conn, msg_id=2)
    entity = number_platform.entities[0]
    assert entity._attr_available is True

    # HA runs the cancel callback installed at register time when the
    # socket closes.
    conn.subscriptions[1]()

    assert hub.sessions["client-1"].online is False
    assert entity._attr_available is False
    assert entity.state_writes >= 1


def test_disconnect_without_subscribe_marks_session_offline(
    hass, hub, number_platform
):
    """A client that registers but never subscribes still goes offline."""
    conn = FakeConnection()
    register_client(hass, conn, msg_id=1)
    entity = number_platform.entities[0]
    assert hub.sessions["client-1"].subscription_id is None

    conn.subscriptions[1]()

    assert hub.sessions["client-1"].online is False
    assert entity._attr_available is False
