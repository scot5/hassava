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

from homeassistant.components.conversation import async_converse
from homeassistant.core import Context, HomeAssistant, callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import device_registry as dr

from .const import (
    BACKGROUND_STATUS_FAILED,
    BACKGROUND_STATUS_RUNNING,
    BACKGROUND_STATUS_SUCCESS,
    CAPABILITY_VOLUME,
    COMMAND_EXPIRES_IN,
    COMMAND_LOG_SIZE,
    COMMAND_TIMEOUT,
    COMMAND_VOLUME_SET,
    CONF_AGENT_NAME,
    CONF_ALLOWED_AGENTS,
    CONF_BACKGROUND_AGENT,
    CONF_DO_NOT_FORWARD_FOR,
    CONF_ENABLED,
    CONF_FORWARD_FOR,
    CONF_KEEP_ANSWERS_MINUTES,
    CONF_TIME_LIMIT_MINUTES,
    DATA_HUB,
    DEFAULT_AGENT_NAME,
    DEFAULT_DO_NOT_FORWARD_FOR,
    DEFAULT_FORWARD_FOR,
    DEFAULT_KEEP_ANSWERS_MINUTES,
    DEFAULT_TIME_LIMIT_MINUTES,
    DOMAIN,
    EVENT_BACKGROUND_ANSWER,
    EVENT_BACKGROUND_PENDING,
    MAX_RUNNING_BACKGROUND_PER_CLIENT,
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


@dataclass
class BackgroundRequest:
    """One background agent request (spec 07).

    Stored in the hub per client_id, not in ClientSession: a client
    re-registers every 5 minutes and each registration creates a new
    session object, so anything kept there would be lost. In memory only.
    """

    request_id: str
    client_id: str
    device_id: str
    query: str
    language: str | None
    user_id: str | None
    agent_id: str
    agent_name: str
    time_limit_seconds: float
    status: str = BACKGROUND_STATUS_RUNNING
    text: str | None = None
    finished_at: datetime | None = None


class BackgroundAgentError(HomeAssistantError):
    """The background agent failed; the message holds no question or answer content."""


async def _async_ask_agent(hass: HomeAssistant, request: BackgroundRequest) -> str:
    """Run one background agent request and return the answer text.

    Every request starts a new conversation (spec 07). Written against the
    HA 2026.12 conversation API (async_converse); the answer text is the
    plain speech of the intent response. Raises BackgroundAgentError when
    the agent returns an error response.
    """
    result = await async_converse(
        hass,
        request.query,
        conversation_id=None,  # a new conversation per request
        context=Context(user_id=request.user_id),
        language=request.language,
        agent_id=request.agent_id,
    )
    # async_converse converts an agent's HomeAssistantError into an error
    # response (with the error message as speech) instead of raising it.
    # Never report that as a successful answer. IntentResponseType is a
    # StrEnum; "error" matches IntentResponseType.ERROR.
    if getattr(result.response, "response_type", None) == "error":
        raise BackgroundAgentError("agent error response")
    speech = result.response.speech.get("plain") or {}
    return (speech.get("speech") or "").strip()


def _expires_at() -> str:
    """ISO-8601 UTC timestamp with Z suffix, COMMAND_EXPIRES_IN from now."""
    expires = datetime.now(timezone.utc) + timedelta(seconds=COMMAND_EXPIRES_IN)
    return expires.isoformat().replace("+00:00", "Z")


def current_hub(hass: HomeAssistant) -> HassavaHub | None:
    """Return the hub, or None when the config entry is not set up.

    The WS command handlers, the HA action and the LLM tool (spec 07) all
    look the hub up at call time, so they keep working across a reload.
    """
    data = hass.data.get(DOMAIN) or {}
    return data.get(DATA_HUB)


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
        self._background_switch: Any = None
        self._command_log: deque[CommandLogEntry] = deque(maxlen=COMMAND_LOG_SIZE)
        # Background requests per client_id, then request_id (spec 07).
        self.background_requests: dict[str, dict[str, BackgroundRequest]] = {}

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

    # --- Background agent (spec 07, direct route) ---

    def _options(self) -> dict:
        """The config entry's options; empty when none are set."""
        return getattr(self.entry, "options", None) or {}

    def _time_limit_seconds(self) -> float:
        minutes = self._options().get(
            CONF_TIME_LIMIT_MINUTES, DEFAULT_TIME_LIMIT_MINUTES
        )
        return float(minutes) * 60

    def _keep_answers_seconds(self) -> float:
        minutes = self._options().get(
            CONF_KEEP_ANSWERS_MINUTES, DEFAULT_KEEP_ANSWERS_MINUTES
        )
        return float(minutes) * 60

    @property
    def background_agent_id(self) -> str | None:
        """The configured background agent entity id, or None (spec 07).

        None means the feature is off. The LLM tool compares this with the
        agent handling a tool call, so the background agent cannot hand a
        question to itself.
        """
        return self._options().get(CONF_BACKGROUND_AGENT) or None

    @property
    def background_agent_name(self) -> str:
        """The name used in the tool text and the spoken confirmation.

        The spoken-name option wins when it is set. Otherwise the chosen
        agent entity's name is used, so renaming the agent in HA renames it
        everywhere; the spec's default is the last resort (spec 07).
        """
        configured = self._options().get(CONF_AGENT_NAME)
        if configured:
            return str(configured)
        agent_id = self.background_agent_id
        if agent_id is not None:
            state = self.hass.states.get(agent_id)
            if state is not None and state.name:
                return state.name
        return DEFAULT_AGENT_NAME

    @property
    def background_forward_for(self) -> str:
        """What the model should hand over, as the user configured it."""
        return (
            self._options().get(CONF_FORWARD_FOR) or DEFAULT_FORWARD_FOR
        )

    @property
    def background_do_not_forward_for(self) -> str:
        """What the model must keep to itself, as the user configured it."""
        return (
            self._options().get(CONF_DO_NOT_FORWARD_FOR) or DEFAULT_DO_NOT_FORWARD_FOR
        )

    @property
    def background_allowed_agents(self) -> list[str]:
        """The conversation agents that may hand a question over.

        Empty means any agent except the background agent itself.
        """
        return list(self._options().get(CONF_ALLOWED_AGENTS) or [])

    @property
    def background_enabled(self) -> bool:
        """Whether the feature is switched on; on unless turned off."""
        return bool(self._options().get(CONF_ENABLED, True))

    @callback
    def set_background_enabled(self, enabled: bool) -> None:
        """Turn the feature on or off, stored in the entry's options.

        The switch entity calls this; the hub reads the value live, so both
        routes refuse while it is off (spec 07).
        """
        options = dict(self._options())
        options[CONF_ENABLED] = enabled
        self.hass.config_entries.async_update_entry(self.entry, options=options)

    def set_background_switch(self, entity: Any) -> None:
        """Keep the switch entity, which is the exposure point for the tool."""
        self._background_switch = entity

    @property
    def background_switch_entity_id(self) -> str | None:
        """The switch's entity id, or None before the platform is set up."""
        entity = self._background_switch
        return getattr(entity, "entity_id", None) if entity is not None else None

    def start_background(
        self,
        device_id: str,
        query: str,
        language: str | None,
        user_id: str | None,
    ) -> BackgroundRequest:
        """Start a background agent request; returns at once (spec 07).

        Must be called from the event loop. Raises HomeAssistantError with
        a clear reason when the request is refused. Questions and answers
        are never written to the command log or HA's log.
        """
        agent_id = self.background_agent_id
        if agent_id is None:
            raise HomeAssistantError("No background agent is configured")
        if not self.background_enabled:
            raise HomeAssistantError("The background agent is switched off")
        session = next(
            (s for s in self.sessions.values() if s.device_id == device_id), None
        )
        if session is None:
            raise HomeAssistantError(f"Device {device_id} is not a hassava client")
        # Automation-called actions have no context user; bind the request
        # to the session's registered user so delivery checks pass (spec 07).
        if user_id is None:
            user_id = session.user_id
        if user_id is None:
            raise HomeAssistantError(
                f"Device {device_id} has no registered user to own the request"
            )
        running = [
            r
            for r in self.background_requests.get(session.client_id, {}).values()
            if r.status == BACKGROUND_STATUS_RUNNING
        ]
        if len(running) >= MAX_RUNNING_BACKGROUND_PER_CLIENT:
            raise HomeAssistantError(
                f"Client {session.name} already has "
                f"{MAX_RUNNING_BACKGROUND_PER_CLIENT} background requests running"
            )
        self._drop_expired(session.client_id)
        request = BackgroundRequest(
            request_id=str(uuid.uuid4()),
            client_id=session.client_id,
            device_id=device_id,
            query=query,
            language=language or self.hass.config.language,
            user_id=user_id,
            agent_id=agent_id,
            agent_name=self.background_agent_name,
            time_limit_seconds=self._time_limit_seconds(),
        )
        self.background_requests.setdefault(session.client_id, {})[
            request.request_id
        ] = request
        self._send_pending(session, request)
        # A background task owned by the config entry: unloading the
        # integration cancels it (spec 07).
        self.entry.async_create_background_task(
            self.hass,
            self._run_background(request),
            f"hassava.background.{request.request_id}",
        )
        return request

    async def _run_background(self, request: BackgroundRequest) -> None:
        """Ask the agent, record the outcome and deliver the answer.

        An agent error or the time limit produces a `failed` answer; success
        is never reported for it. Cancellation (entry unload) propagates.
        """
        try:
            text = await asyncio.wait_for(
                _async_ask_agent(self.hass, request),
                timeout=request.time_limit_seconds,
            )
        except asyncio.TimeoutError:
            request.status = BACKGROUND_STATUS_FAILED
            request.text = "The background agent did not answer in time"
        except Exception as err:  # noqa: BLE001 - any agent error becomes `failed`
            request.status = BACKGROUND_STATUS_FAILED
            if isinstance(err, BackgroundAgentError):
                request.text = f"The background agent returned an error: {err}"
            else:
                # Only the exception class name reaches the client and the
                # log — never question or answer content (spec 07).
                request.text = (
                    "The background agent returned an error "
                    f"({type(err).__name__})"
                )
            _LOGGER.debug(
                "Background agent request %s failed with %s",
                request.request_id,
                type(err).__name__,
            )
        else:
            request.status = BACKGROUND_STATUS_SUCCESS
            request.text = text
        request.finished_at = datetime.now(timezone.utc)
        self._deliver_answer(request)

    def _session_for_delivery(
        self, request: BackgroundRequest
    ) -> ClientSession | None:
        """The session an event may be sent to, or None.

        Only an online, subscribed session of the same HA user that asked
        may receive the request's events (spec 07: answers can hold email
        content, so never deliver to a different user).
        """
        session = self.sessions.get(request.client_id)
        if (
            session is None
            or not session.online
            or session.subscription_id is None
            or session.user_id != request.user_id
        ):
            return None
        return session

    def _send_pending(
        self, session: ClientSession, request: BackgroundRequest
    ) -> None:
        """Send background_pending, if this session may receive it."""
        if (
            not session.online
            or session.subscription_id is None
            or session.user_id != request.user_id
        ):
            return
        session.connection.send_event(
            session.subscription_id,
            {
                "type": EVENT_BACKGROUND_PENDING,
                "request_id": request.request_id,
                "query": request.query,
                "agent_name": request.agent_name,
            },
        )

    def _answer_event(self, request: BackgroundRequest) -> dict:
        age_seconds = 0
        if request.finished_at is not None:
            age_seconds = max(
                0,
                int(
                    (
                        datetime.now(timezone.utc) - request.finished_at
                    ).total_seconds()
                ),
            )
        return {
            "type": EVENT_BACKGROUND_ANSWER,
            "request_id": request.request_id,
            "query": request.query,
            "agent_name": request.agent_name,
            "status": request.status,
            "text": request.text,
            "age_seconds": age_seconds,
        }

    def _deliver_answer(self, request: BackgroundRequest) -> None:
        """Send the answer now if the client is online; else it waits.

        The answer stays stored until acknowledged, so it is sent again on
        each subscribe (spec 07).
        """
        session = self._session_for_delivery(request)
        if session is None:
            return
        session.connection.send_event(
            session.subscription_id, self._answer_event(request)
        )

    def deliver_stored_background(self, session: ClientSession) -> None:
        """Send stored answers and running pendings after a subscribe.

        Called after the subscribe result message: subscribeWithRetry
        treats an event before the result as a lost acknowledgement
        (spec 07).
        """
        self._drop_expired(session.client_id)
        for request in self.background_requests.get(session.client_id, {}).values():
            if request.status == BACKGROUND_STATUS_RUNNING:
                self._send_pending(session, request)
            else:
                if self._session_for_delivery(request) is session:
                    session.connection.send_event(
                        session.subscription_id, self._answer_event(request)
                    )

    def acknowledge_background(
        self, session: ClientSession, request_id: str
    ) -> None:
        """Delete a delivered answer; unknown IDs are ignored (spec 07)."""
        requests = self.background_requests.get(session.client_id)
        if not requests:
            return
        request = requests.get(request_id)
        if request is None or request.user_id != session.user_id:
            return
        del requests[request_id]
        if not requests:
            self.background_requests.pop(session.client_id, None)

    def _drop_expired(self, client_id: str) -> None:
        """Drop answers kept longer than the 'keep answers for' option."""
        requests = self.background_requests.get(client_id)
        if not requests:
            return
        keep_seconds = self._keep_answers_seconds()
        now = datetime.now(timezone.utc)
        expired = [
            request_id
            for request_id, request in requests.items()
            if request.status != BACKGROUND_STATUS_RUNNING
            and request.finished_at is not None
            and (now - request.finished_at).total_seconds() > keep_seconds
        ]
        for request_id in expired:
            del requests[request_id]
        if not requests:
            self.background_requests.pop(client_id, None)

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
