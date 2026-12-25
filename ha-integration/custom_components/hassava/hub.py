"""Client sessions and command dispatch for the hassava integration.

Clients register over their own HA WebSocket connection and receive
commands as events on a subscription (wire protocol, spec 02).
"""
from __future__ import annotations

import asyncio
import logging
import uuid
from collections import deque
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from typing import Any

from homeassistant.core import HomeAssistant, callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import device_registry as dr

from .const import (
    CAPABILITY_VOLUME,
    COMMAND_EXPIRES_IN,
    COMMAND_LOG_SIZE,
    COMMAND_TIMEOUT,
    COMMAND_VOLUME_SET,
    DOMAIN,
    RESULT_SUCCESS,
)

_LOGGER = logging.getLogger(__name__)

# The integration is the manufacturer of every client device it creates.
MANUFACTURER = "hassava"


@dataclass
class CommandLogEntry:
    """One executed command and its result (spec 02: keep a local log).

    Only command names, arguments and results are stored, never tokens.
    """

    timestamp: datetime
    command_id: str
    command: str
    arguments: dict[str, Any]
    result: str
    error: str | None = None


@dataclass
class ClientSession:
    """One client's registration on one WebSocket connection."""

    client_id: str
    connection: Any
    device_id: str
    name: str
    platform: str
    app_version: str
    capabilities: set[str]
    subscription_id: int | None = None
    online: bool = True
    # The HA user that registered this session (spec 02).
    user_id: str | None = None
    pending: dict[str, asyncio.Future] = field(default_factory=dict)


def _expires_at() -> str:
    """ISO-8601 UTC timestamp with Z suffix, COMMAND_EXPIRES_IN from now."""
    expires = datetime.now(timezone.utc) + timedelta(seconds=COMMAND_EXPIRES_IN)
    return expires.isoformat().replace("+00:00", "Z")


class HassavaHub:
    """Tracks registered clients and dispatches commands to them."""

    def __init__(
        self,
        hass: HomeAssistant,
        entry: Any,
        command_timeout: float = COMMAND_TIMEOUT,
    ) -> None:
        self.hass = hass
        self.entry = entry
        self.command_timeout = command_timeout
        self.sessions: dict[str, ClientSession] = {}
        self._entities: dict[str, Any] = {}
        self._add_entities: Any = None
        self._command_log: deque[CommandLogEntry] = deque(maxlen=COMMAND_LOG_SIZE)

    @property
    def command_log(self) -> list[CommandLogEntry]:
        """The last executed commands with their results, oldest first."""
        return list(self._command_log)

    def set_add_entities(self, add_entities: Any) -> None:
        """Store the number platform's add callback and catch up entities.

        Clients that registered before the platform was set up still get
        their entity here.
        """
        self._add_entities = add_entities
        for client_id, session in self.sessions.items():
            if CAPABILITY_VOLUME in session.capabilities:
                self._ensure_volume_entity(client_id)

    def session_for_connection(self, connection: Any) -> ClientSession | None:
        """Return the session this connection registered, if any."""
        for session in self.sessions.values():
            if session.connection is connection:
                return session
        return None

    def register_client(
        self,
        connection: Any,
        msg_id: int,
        client_id: str,
        name: str,
        platform: str,
        app_version: str,
        capabilities: list[str],
        user_id: str | None = None,
    ) -> str:
        """Create or update the HA device and the session; return device_id.

        A re-register on a new connection (reconnect) replaces the old
        session. The disconnect callback is installed at register time and
        compares identity, so a stale callback from the old connection
        cannot mark the new session offline.

        The session belongs to the HA user that registered it (spec 02): a
        registration from a different user is rejected while the existing
        session is online, so a known client_id cannot be hijacked. A
        reconnect from the same user keeps working, and an offline session
        can be taken over by any user.
        """
        old = self.sessions.get(client_id)
        if (
            old is not None
            and old.online
            and old.user_id is not None
            and user_id is not None
            and old.user_id != user_id
        ):
            raise HomeAssistantError(
                f"Client {client_id} is registered to another user"
            )
        registry = dr.async_get(self.hass)
        device = registry.async_get_or_create(
            config_entry_id=self.entry.entry_id,
            identifiers={(DOMAIN, client_id)},
            name=name,
            manufacturer=MANUFACTURER,
            model=platform,
            sw_version=app_version,
        )
        if old is not None and old.connection is not connection:
            old.online = False
        session = ClientSession(
            client_id=client_id,
            connection=connection,
            device_id=device.id,
            name=name,
            platform=platform,
            app_version=app_version,
            capabilities=set(capabilities),
            user_id=user_id,
        )
        self.sessions[client_id] = session
        # Disconnect detection starts at register time, keyed by the
        # register message id, so a client that never subscribes still goes
        # offline when its socket closes.
        self._install_disconnect_callback(session, connection, msg_id)
        if CAPABILITY_VOLUME in session.capabilities:
            entity = self._ensure_volume_entity(client_id)
            if entity is not None:
                entity.set_available(True)
        return device.id

    def subscribe(self, session: ClientSession, subscription_id: int) -> None:
        """Record the subscription id that command events are pushed on.

        The disconnect callback already exists from register time, so
        subscribing only records where commands are sent.
        """
        session.subscription_id = subscription_id

    def _install_disconnect_callback(
        self, session: ClientSession, connection: Any, key: int
    ) -> None:
        """Mark the session offline when the socket closes.

        HA runs every callable in connection.subscriptions when the socket
        closes; that callback is how the integration learns about a
        disconnect and sets the client's entities unavailable. The callback
        compares identity, so a stale callback from a replaced session
        cannot mark the new session offline.
        """

        @callback
        def _handle_disconnect() -> None:
            if (
                self.sessions.get(session.client_id) is not session
                or session.connection is not connection
            ):
                return
            session.online = False
            entity = self._entities.get(session.client_id)
            if entity is not None:
                entity.set_available(False)

        connection.subscriptions[key] = _handle_disconnect

    def handle_command_result(self, connection: Any, msg: dict) -> None:
        """Complete the pending future for a command result.

        Unknown command ids are ignored: the client may answer late, after
        the integration already stopped waiting.
        """
        session = self.session_for_connection(connection)
        if session is None:
            return
        future = session.pending.get(msg["command_id"])
        if future is None or future.done():
            return
        future.set_result(msg)

    async def async_set_volume(self, client_id: str, value: float) -> float:
        """Send volume.set to the client and wait for its confirmed result.

        Returns the confirmed volume on success. Raises HomeAssistantError
        on failure, timeout or when the client is offline, so HA shows the
        real result and never claims success early.
        """
        session = self.sessions.get(client_id)
        if session is None or not session.online or session.subscription_id is None:
            raise HomeAssistantError(f"Client {client_id} is not connected")
        command = {
            "id": str(uuid.uuid4()),
            "command": COMMAND_VOLUME_SET,
            "arguments": {"volume": value},
            "expires_at": _expires_at(),
        }
        future = asyncio.get_running_loop().create_future()
        session.pending[command["id"]] = future
        try:
            session.connection.send_event(
                session.subscription_id, {"type": "command", "command": command}
            )
            try:
                msg = await asyncio.wait_for(future, self.command_timeout)
            except asyncio.TimeoutError:
                self._log_command(command, "timeout", "no answer within timeout")
                raise HomeAssistantError(
                    f"Client {session.name} did not confirm the volume command in time"
                )
        finally:
            session.pending.pop(command["id"], None)
        result = msg["result"]
        error = msg.get("error")
        self._log_command(command, result, error)
        if result != RESULT_SUCCESS:
            reason = error or result
            raise HomeAssistantError(
                f"Volume command on {session.name} failed: {reason}"
            )
        return value

    def _ensure_volume_entity(self, client_id: str) -> Any:
        """Create the volume number entity for a client, once."""
        if client_id in self._entities:
            return self._entities[client_id]
        if self._add_entities is None:
            return None
        # Imported here to avoid a circular import: number.py imports the hub.
        from .number import HassavaVolumeNumber

        entity = HassavaVolumeNumber(self, client_id)
        self._entities[client_id] = entity
        self._add_entities([entity])
        return entity

    def _log_command(
        self, command: dict, result: str, error: str | None = None
    ) -> None:
        self._command_log.append(
            CommandLogEntry(
                timestamp=datetime.now(timezone.utc),
                command_id=command["id"],
                command=command["command"],
                arguments=dict(command["arguments"]),
                result=result,
                error=error,
            )
        )
