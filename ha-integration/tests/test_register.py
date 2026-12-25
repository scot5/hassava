"""Tests for client registration (hassava/register)."""
from __future__ import annotations

from conftest import FakeConnection, register_client, subscribe_client


def test_register_creates_session_and_returns_device_id(hass, hub):
    conn = FakeConnection()
    register_client(hass, conn)

    assert conn.results == [(1, {"device_id": "device-1"})]
    session = hub.sessions["client-1"]
    assert session.device_id == "device-1"
    assert session.connection is conn
    assert session.online is True
    assert session.capabilities == {"volume"}

    device = hass.device_registry.devices[frozenset({("hassava", "client-1")})]
    assert device.id == "device-1"
    assert device.name == "Phone"
    assert device.manufacturer == "hassava"
    assert device.model == "android"
    assert device.sw_version == "0.1.0"


def test_register_with_volume_capability_adds_number_entity(
    hass, hub, number_platform
):
    conn = FakeConnection()
    register_client(hass, conn)

    assert len(number_platform.entities) == 1
    entity = number_platform.entities[0]
    assert entity._attr_unique_id == "client-1_volume"
    assert entity._attr_device_info["identifiers"] == {("hassava", "client-1")}
    assert entity._attr_name == "Volume"
    assert entity._attr_native_min_value == 0.0
    assert entity._attr_native_max_value == 1.0
    assert entity._attr_native_step == 0.01
    assert entity._attr_available is True
    assert entity.native_value is None


def test_register_without_volume_capability_adds_no_entity(
    hass, hub, number_platform
):
    conn = FakeConnection()
    register_client(hass, conn, capabilities=())

    assert number_platform.entities == []
    assert "client-1" in hub.sessions


def test_reregister_replaces_session_and_stale_disconnect_is_ignored(
    hass, hub, number_platform
):
    conn1 = FakeConnection()
    register_client(hass, conn1, msg_id=1)
    subscribe_client(hass, conn1, msg_id=2)
    entity = number_platform.entities[0]

    # Reconnect: the same client registers on a new connection.
    conn2 = FakeConnection()
    register_client(hass, conn2, msg_id=1)
    subscribe_client(hass, conn2, msg_id=2)

    session = hub.sessions["client-1"]
    assert session.connection is conn2
    assert session.online is True
    # Same HA device, not a duplicate.
    assert conn2.results[0] == (1, {"device_id": "device-1"})
    assert len(hass.device_registry.devices) == 1

    # A stale disconnect callback from the old connection must not mark
    # the new session offline.
    conn1.subscriptions[1]()
    assert hub.sessions["client-1"].online is True
    assert entity._attr_available is True

    # The new connection's own disconnect callback still works.
    conn2.subscriptions[1]()
    assert hub.sessions["client-1"].online is False
    assert entity._attr_available is False
