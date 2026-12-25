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


def test_reregister_from_another_user_is_rejected_while_online(hass, hub):
    """Spec 02: a session belongs to the HA user that registered it."""
    conn1 = FakeConnection(user_id="user-1")
    register_client(hass, conn1, user_id="user-1")
    assert hub.sessions["client-1"].online is True

    # Another authenticated user knows the client_id and tries to take over.
    conn2 = FakeConnection(user_id="user-2")
    register_client(hass, conn2, user_id="user-2", msg_id=7)

    assert conn2.errors == [
        (7, "unauthorized", "Client client-1 is registered to another user")
    ]
    assert conn2.results == []
    # The original session is untouched.
    session = hub.sessions["client-1"]
    assert session.connection is conn1
    assert session.online is True
    assert session.user_id == "user-1"


def test_reregister_from_same_user_reconnects(hass, hub):
    conn1 = FakeConnection(user_id="user-1")
    register_client(hass, conn1, user_id="user-1")

    conn2 = FakeConnection(user_id="user-1")
    register_client(hass, conn2, user_id="user-1", msg_id=3)

    assert conn2.results == [(3, {"device_id": "device-1"})]
    assert hub.sessions["client-1"].connection is conn2
    assert hub.sessions["client-1"].user_id == "user-1"


def test_reregister_from_another_user_after_disconnect_is_allowed(hass, hub):
    """An offline session can be taken over: the old client is gone."""
    conn1 = FakeConnection(user_id="user-1")
    register_client(hass, conn1, user_id="user-1")
    conn1.subscriptions[1]()  # disconnect: the session goes offline
    assert hub.sessions["client-1"].online is False

    conn2 = FakeConnection(user_id="user-2")
    register_client(hass, conn2, user_id="user-2", msg_id=5)

    assert conn2.results == [(5, {"device_id": "device-1"})]
    assert hub.sessions["client-1"].connection is conn2
    assert hub.sessions["client-1"].online is True


def test_catch_up_entity_starts_unavailable_for_offline_session(hass, hub, entry):
    """A client that disconnected before platform setup gets an unavailable
    entity from the catch-up, not an available one."""
    import asyncio

    from custom_components.hassava import number as number_platform_module
    from conftest import FakeAddEntities

    conn = FakeConnection()
    register_client(hass, conn)
    conn.subscriptions[1]()  # disconnect before the number platform exists
    assert hub.sessions["client-1"].online is False

    add_entities = FakeAddEntities(hass)
    asyncio.run(number_platform_module.async_setup_entry(hass, entry, add_entities))

    assert len(add_entities.entities) == 1
    assert add_entities.entities[0]._attr_available is False
