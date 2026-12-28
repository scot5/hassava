"""Test fakes for the Home Assistant APIs the integration uses.

The real HA package is too heavy for these unit tests, so this conftest
injects minimal stand-ins into sys.modules before the integration is
imported. The fakes mimic only what the integration touches.
"""
from __future__ import annotations

import asyncio
import sys
import types
from pathlib import Path
from types import SimpleNamespace

import pytest

# Make the integration importable as custom_components.hassava.
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))


def _install_fake_homeassistant() -> None:
    # --- voluptuous: the integration falls back to it when probatio is absent ---
    vol = types.ModuleType("voluptuous")

    _UNDEFINED = object()

    class _Marker:
        def __init__(self, key, required=True, default=_UNDEFINED, description=None):
            self.key = key
            self.required = required
            self.default = default
            self.description = description or {}

        def __hash__(self):
            return hash((self.key, self.required))

        def __eq__(self, other):
            return (
                isinstance(other, _Marker)
                and (self.key, self.required) == (other.key, other.required)
            )

    def Required(key, default=_UNDEFINED, description=None):
        return _Marker(key, True, default, description)

    def Optional(key, default=_UNDEFINED, description=None):
        return _Marker(key, False, default, description)

    def In(container):
        def validator(value):
            if value not in container:
                raise ValueError(f"value {value!r} not in {container!r}")
            return value

        return validator

    class Schema:
        def __init__(self, schema):
            self.schema = dict(schema)

        def extend(self, other):
            merged = dict(self.schema)
            merged.update(other)
            return Schema(merged)

        def __call__(self, data):
            data = dict(data)
            for key in self.schema:
                if (
                    isinstance(key, _Marker)
                    and key.required
                    and key.key not in data
                ):
                    raise ValueError(f"required key not provided: {key.key}")
            # Apply marker defaults, like real voluptuous does.
            for key in self.schema:
                if (
                    isinstance(key, _Marker)
                    and key.default is not _UNDEFINED
                    and key.key not in data
                ):
                    data[key.key] = key.default
            return data

    vol.Schema = Schema
    vol.Required = Required
    vol.Optional = Optional
    vol.In = In
    sys.modules["voluptuous"] = vol

    # --- homeassistant package tree ---
    ha = types.ModuleType("homeassistant")
    ha.__path__ = []
    sys.modules["homeassistant"] = ha

    core = types.ModuleType("homeassistant.core")

    def callback(func):
        return func

    class HomeAssistant:
        pass

    class Context:
        def __init__(self, user_id=None, **kwargs):
            self.user_id = user_id

    core.callback = callback
    core.HomeAssistant = HomeAssistant
    core.Context = Context
    sys.modules["homeassistant.core"] = core

    exceptions = types.ModuleType("homeassistant.exceptions")

    class HomeAssistantError(Exception):
        pass

    exceptions.HomeAssistantError = HomeAssistantError
    sys.modules["homeassistant.exceptions"] = exceptions

    components = types.ModuleType("homeassistant.components")
    components.__path__ = []
    sys.modules["homeassistant.components"] = components

    websocket_api = types.ModuleType("homeassistant.components.websocket_api")
    websocket_api.BASE_COMMAND_MESSAGE_SCHEMA = Schema(
        {Required("type"): str, Required("id"): int}
    )

    def async_register_command(hass, cmd_type, handler, schema):
        hass.ws_commands[cmd_type] = {"handler": handler, "schema": schema}

    class ActiveConnection:
        pass

    websocket_api.async_register_command = async_register_command
    websocket_api.ActiveConnection = ActiveConnection
    sys.modules["homeassistant.components.websocket_api"] = websocket_api
    components.websocket_api = websocket_api

    number = types.ModuleType("homeassistant.components.number")

    class NumberMode:
        SLIDER = "slider"
        BOX = "box"

    class NumberEntity:
        hass = None
        state_writes = 0

        def async_write_ha_state(self):
            self.state_writes += 1

    number.NumberMode = NumberMode
    number.NumberEntity = NumberEntity
    sys.modules["homeassistant.components.number"] = number
    components.number = number

    switch = types.ModuleType("homeassistant.components.switch")

    class SwitchEntity:
        hass = None
        entity_id = None
        state_writes = 0
        _attr_name = None
        _attr_unique_id = None

        @property
        def name(self):
            return self._attr_name

        @property
        def unique_id(self):
            return self._attr_unique_id

        def async_write_ha_state(self):
            self.state_writes += 1

    switch.SwitchEntity = SwitchEntity
    sys.modules["homeassistant.components.switch"] = switch
    components.switch = switch

    # --- homeassistant: entity exposure per assistant (spec 07) ---
    homeassistant = types.ModuleType("homeassistant.components.homeassistant")

    def async_should_expose(hass, assistant, entity_id):
        """Exposure as HA stores it: per assistant, exposed by default."""
        return hass.exposed.get((assistant, entity_id), True)

    homeassistant.async_should_expose = async_should_expose
    sys.modules["homeassistant.components.homeassistant"] = homeassistant
    components.homeassistant = homeassistant

    # --- conversation: the background agent API (spec 07) ---
    conversation = types.ModuleType("homeassistant.components.conversation")

    async def _default_async_converse(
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
                response_type="query_answer",
                speech={"plain": {"speech": f"answer to: {text}"}},
            ),
            conversation_id="new-conversation",
        )

    conversation.async_converse = _default_async_converse
    sys.modules["homeassistant.components.conversation"] = conversation
    components.conversation = conversation

    config_entries = types.ModuleType("homeassistant.config_entries")

    class ConfigEntry:
        def __init__(self, entry_id="test-entry", domain="hassava", options=None):
            self.entry_id = entry_id
            self.domain = domain
            self.options = dict(options or {})
            self._background_tasks = set()

        def async_create_background_task(
            self, hass, target, name, eager_start=True
        ):
            """Mimic HA: a task owned by the entry, cancelled on unload."""
            task = asyncio.get_running_loop().create_task(target)
            self._background_tasks.add(task)
            task.add_done_callback(self._background_tasks.discard)
            return task

    class ConfigFlow:
        def __init_subclass__(cls, domain=None, **kwargs):
            super().__init_subclass__(**kwargs)
            cls.domain = domain

        def _async_current_entries(self):
            return getattr(self, "_current_entries", [])

        def async_create_entry(self, *, title, data):
            return {"type": "create_entry", "title": title, "data": data}

        def async_abort(self, *, reason):
            return {"type": "abort", "reason": reason}

    class OptionsFlow:
        def async_show_form(self, *, step_id, data_schema):
            return {
                "type": "form",
                "step_id": step_id,
                "data_schema": data_schema,
            }

        def async_create_entry(self, *, title, data):
            return {"type": "create_entry", "title": title, "data": data}

    class ConfigEntriesManager:
        def __init__(self):
            self.forwarded = []
            self.unloaded = []

        async def async_forward_entry_setups(self, entry, platforms):
            self.forwarded.append((entry, list(platforms)))

        def async_update_entry(self, entry, *, options=None, **kwargs):
            """Mimic HA: update the entry in place and fire listeners."""
            if options is not None:
                entry.options = dict(options)
            return True

        async def async_unload_platforms(self, entry, platforms):
            self.unloaded.append((entry, list(platforms)))
            # Real HA cancels the entry's background tasks when the entry
            # unloads (config_entries._async_process_on_unload).
            for task in list(getattr(entry, "_background_tasks", ())):
                task.cancel()
            return True

    config_entries.ConfigEntry = ConfigEntry
    config_entries.ConfigFlow = ConfigFlow
    config_entries.OptionsFlow = OptionsFlow
    config_entries.ConfigEntriesManager = ConfigEntriesManager
    sys.modules["homeassistant.config_entries"] = config_entries
    ha.config_entries = config_entries

    helpers = types.ModuleType("homeassistant.helpers")
    helpers.__path__ = []
    sys.modules["homeassistant.helpers"] = helpers

    cv = types.ModuleType("homeassistant.helpers.config_validation")

    def string(value):
        if not isinstance(value, str):
            raise ValueError("string expected")
        return value

    def positive_int(value):
        if not isinstance(value, int) or isinstance(value, bool) or value < 0:
            raise ValueError("positive int expected")
        return value

    cv.string = string
    cv.positive_int = positive_int
    sys.modules["homeassistant.helpers.config_validation"] = cv
    helpers.config_validation = cv

    selector = types.ModuleType("homeassistant.helpers.selector")

    class _SelectorConfig:
        """A selector config, which rejects options the selector does not declare.

        Real HA validates a selector's config against a probatio schema that
        rejects undeclared keys, so an option a selector does not have fails
        while the form is built ("not a valid option at '<key>'"). Mirroring
        that here is what stops an options flow from only breaking on a real
        instance.
        """

        DECLARED = frozenset()
        DEFAULTS = {}

        def __init__(self, **kwargs):
            unknown = sorted(set(kwargs) - self.DECLARED)
            if unknown:
                raise ValueError(f"not a valid option at '{unknown[0]}'")
            for key, value in {**self.DEFAULTS, **kwargs}.items():
                setattr(self, key, value)

    class EntityFilterSelectorConfig:
        DECLARED = frozenset(
            {"integration", "domain", "device_class", "supported_features"}
        )
        DEFAULTS = {}

        def __init__(self, **kwargs):
            unknown = sorted(set(kwargs) - self.DECLARED)
            if unknown:
                raise ValueError(f"not a valid option at '{unknown[0]}'")
            for key, value in {**self.DEFAULTS, **kwargs}.items():
                setattr(self, key, value)

    class EntitySelectorConfig(_SelectorConfig):
        DECLARED = EntityFilterSelectorConfig.DECLARED | frozenset(
            {"exclude_entities", "include_entities", "multiple", "reorder"}
        )
        DEFAULTS = {"multiple": False}

    class TextSelectorConfig(_SelectorConfig):
        DECLARED = frozenset(
            {"multiline", "prefix", "suffix", "type", "autocomplete", "multiple"}
        )
        DEFAULTS = {"multiline": False, "multiple": False}

    class ConversationAgentSelectorConfig(_SelectorConfig):
        # HA 2026.12: the only config key is the language, and the selector
        # holds one agent, so there is no multiple agents option.
        DECLARED = frozenset({"language"})
        DEFAULTS = {}

    class _Selector:
        def __init__(self, config=None):
            self.config = config

    class EntitySelector(_Selector):
        def __call__(self, value):
            if getattr(self.config, "multiple", False):
                if not isinstance(value, list) or not all(
                    isinstance(item, str) for item in value
                ):
                    raise ValueError("list of entity ids expected")
                return value
            if not isinstance(value, str):
                raise ValueError("entity id expected")
            return value

    class TextSelector(_Selector):
        def __call__(self, value):
            if not isinstance(value, str):
                raise ValueError("string expected")
            return value

    class ConversationAgentSelector(_Selector):
        def __call__(self, value):
            if not isinstance(value, str):
                raise ValueError("one conversation agent expected")
            return value

    selector.EntityFilterSelectorConfig = EntityFilterSelectorConfig
    selector.EntitySelector = EntitySelector
    selector.EntitySelectorConfig = EntitySelectorConfig
    selector.TextSelector = TextSelector
    selector.TextSelectorConfig = TextSelectorConfig
    selector.ConversationAgentSelector = ConversationAgentSelector
    selector.ConversationAgentSelectorConfig = ConversationAgentSelectorConfig
    sys.modules["homeassistant.helpers.selector"] = selector
    helpers.selector = selector

    entity = types.ModuleType("homeassistant.helpers.entity")

    class DeviceInfo(dict):
        pass

    entity.DeviceInfo = DeviceInfo
    sys.modules["homeassistant.helpers.entity"] = entity
    helpers.entity = entity

    device_registry = types.ModuleType("homeassistant.helpers.device_registry")

    class DeviceRegistry:
        def __init__(self):
            self.devices = {}
            self._next_id = 0

        def async_get_or_create(
            self, *, config_entry_id, identifiers, **kwargs
        ):
            key = frozenset(identifiers)
            device = self.devices.get(key)
            if device is None:
                self._next_id += 1
                device = SimpleNamespace(
                    id=f"device-{self._next_id}", identifiers=set(identifiers)
                )
                self.devices[key] = device
            for field_name, value in kwargs.items():
                setattr(device, field_name, value)
            return device

    def async_get(hass):
        return hass.device_registry

    device_registry.DeviceRegistry = DeviceRegistry
    device_registry.async_get = async_get
    sys.modules["homeassistant.helpers.device_registry"] = device_registry
    helpers.device_registry = device_registry

    # --- llm: the API a conversation agent gets its tools from (spec 07) ---
    llm_component = types.ModuleType("homeassistant.components.llm")

    class LLMTools:
        def __init__(self, tools, prompt=None):
            self.tools = tools
            self.prompt = prompt

    llm_component.LLMTools = LLMTools
    sys.modules["homeassistant.components.llm"] = llm_component
    components.llm = llm_component

    llm_helpers = types.ModuleType("homeassistant.helpers.llm")

    LLM_API_ASSIST = "assist"
    LLM_API_HOME_ASSISTANT = "homeassistant"

    class LLMContext:
        def __init__(
            self,
            platform="conversation",
            context=None,
            language=None,
            assistant="conversation",
            device_id=None,
            agent_id=None,
        ):
            self.platform = platform
            self.context = context
            self.language = language
            self.assistant = assistant
            self.device_id = device_id
            self.agent_id = agent_id

    class ToolInput:
        def __init__(self, tool_name, tool_args, id="tool-call-1", external=False):
            self.tool_name = tool_name
            self.tool_args = tool_args
            self.id = id
            self.external = external

    class ToolResult:
        def __init__(self, data, error=False):
            self.data = data
            self.error = error

    class ToolAnnotations:
        def __init__(
            self,
            read_only=False,
            destructive=True,
            idempotent=False,
            open_world=True,
        ):
            self.read_only = read_only
            self.destructive = destructive
            self.idempotent = idempotent
            self.open_world = open_world

    class Tool:
        name = None
        title = None
        description = None
        parameters = Schema({})
        annotations = ToolAnnotations()
        integration = None

        async def async_call(self, hass, tool_input, llm_context):
            raise NotImplementedError

    llm_helpers.LLM_API_ASSIST = LLM_API_ASSIST
    llm_helpers.LLM_API_HOME_ASSISTANT = LLM_API_HOME_ASSISTANT
    llm_helpers.LLMContext = LLMContext
    llm_helpers.Tool = Tool
    llm_helpers.ToolAnnotations = ToolAnnotations
    llm_helpers.ToolInput = ToolInput
    llm_helpers.ToolResult = ToolResult
    sys.modules["homeassistant.helpers.llm"] = llm_helpers
    helpers.llm = llm_helpers


_install_fake_homeassistant()

from homeassistant.config_entries import ConfigEntriesManager, ConfigEntry  # noqa: E402
from homeassistant.helpers.device_registry import DeviceRegistry  # noqa: E402


class FakeConnection:
    """Stand-in for websocket_api.ActiveConnection."""

    def __init__(self, user_id="user-1"):
        self.subscriptions = {}
        self.results = []  # (msg_id, result)
        self.events = []  # (msg_id, event)
        self.errors = []  # (msg_id, code, message)
        self.order = []  # ("result"|"event"|"error", msg_id) in send order
        # websocket_api.ActiveConnection.user is the authenticated User.
        self.user = SimpleNamespace(id=user_id) if user_id is not None else None

    def send_result(self, msg_id, result=None):
        self.results.append((msg_id, result))
        self.order.append(("result", msg_id))

    def send_event(self, msg_id, event):
        self.events.append((msg_id, event))
        self.order.append(("event", msg_id))

    def send_error(self, msg_id, code, message):
        self.errors.append((msg_id, code, message))
        self.order.append(("error", msg_id))


class ServiceRegistry:
    """Stand-in for hass.services: registered actions and calls."""

    def __init__(self):
        self.services = {}  # (domain, service) -> {"handler", "schema"}

    def async_register(self, domain, service, handler, schema=None):
        self.services[(domain, service)] = {
            "handler": handler,
            "schema": schema,
        }

    def async_remove(self, domain, service):
        self.services.pop((domain, service), None)

    async def async_call(self, domain, service, data, user_id="user-1"):
        handler = self.services[(domain, service)]["handler"]
        call = SimpleNamespace(
            data=dict(data), context=SimpleNamespace(user_id=user_id)
        )
        result = handler(call)
        if asyncio.iscoroutine(result):
            return await result
        return result


class FakeStates:
    """Stand-in for hass.states: entity id -> a state with a name."""

    def __init__(self):
        self._states = {}

    def set(self, entity_id, name):
        """Record an entity state with the name HA would report."""
        self._states[entity_id] = SimpleNamespace(entity_id=entity_id, name=name)

    def remove(self, entity_id):
        """Forget an entity."""
        self._states.pop(entity_id, None)

    def get(self, entity_id):
        """The state of an entity, or None."""
        return self._states.get(entity_id)


class FakeHass:
    """Stand-in for HomeAssistant: data, WS command registry, registries."""

    def __init__(self):
        self.data = {}
        self.ws_commands = {}
        self.device_registry = DeviceRegistry()
        self.config_entries = ConfigEntriesManager()
        self.services = ServiceRegistry()
        self.config = SimpleNamespace(language="en")
        self.states = FakeStates()
        # (assistant, entity_id) -> exposed; anything unset counts as exposed,
        # like HA's default once a new switch is exposed.
        self.exposed = {}


def _fake_entity_id(entity):
    """An entity id in the shape HA would assign to the entity."""
    domain = "switch" if type(entity).__module__.endswith("switch") else "number"
    name = getattr(entity, "_attr_name", None) or domain
    return f"{domain}.{name.lower().replace(' ', '_')}"


class FakeAddEntities:
    """Stand-in for a platform's async_add_entities callback."""

    def __init__(self, hass):
        self.hass = hass
        self.entities = []

    def __call__(self, entities):
        for entity in entities:
            entity.hass = self.hass
            if getattr(entity, "entity_id", None) is None:
                entity.entity_id = _fake_entity_id(entity)
            self.entities.append(entity)


@pytest.fixture
def hass():
    return FakeHass()


@pytest.fixture
def entry():
    return ConfigEntry()


@pytest.fixture
def add_entities(hass):
    return FakeAddEntities(hass)


@pytest.fixture
def number_platform(hass, entry, hub, add_entities):
    """Set up the number platform so the hub can add volume entities."""
    import asyncio

    from custom_components.hassava import number as number_platform_module

    asyncio.run(number_platform_module.async_setup_entry(hass, entry, add_entities))
    return add_entities


@pytest.fixture
def switch_platform(hass, entry, hub, add_entities):
    """Set up the switch platform, which holds the background agent switch."""
    import asyncio

    from custom_components.hassava import switch as switch_platform_module

    asyncio.run(switch_platform_module.async_setup_entry(hass, entry, add_entities))
    return add_entities.entities[0]


@pytest.fixture
def hub(hass, entry):
    """A set-up integration: entry set up, WS commands registered, hub ready."""
    import asyncio

    from custom_components.hassava import async_setup_entry
    from custom_components.hassava.const import DATA_HUB, DOMAIN

    asyncio.run(async_setup_entry(hass, entry))
    return hass.data[DOMAIN][DATA_HUB]


def register_client(hass, connection, client_id="client-1", name="Phone",
                    capabilities=("volume",), msg_id=1, user_id="user-1"):
    """Send a hassava/register message through the registered WS handler."""
    from custom_components.hassava.const import COMMAND_REGISTER

    connection.user = SimpleNamespace(id=user_id) if user_id is not None else None
    handler = hass.ws_commands[COMMAND_REGISTER]["handler"]
    handler(
        hass,
        connection,
        {
            "id": msg_id,
            "type": COMMAND_REGISTER,
            "client_id": client_id,
            "name": name,
            "platform": "android",
            "app_version": "0.1.0",
            "capabilities": list(capabilities),
        },
    )


def subscribe_client(hass, connection, msg_id=2):
    """Send a hassava/subscribe_commands message through the WS handler."""
    from custom_components.hassava.const import COMMAND_SUBSCRIBE

    handler = hass.ws_commands[COMMAND_SUBSCRIBE]["handler"]
    handler(hass, connection, {"id": msg_id, "type": COMMAND_SUBSCRIBE})


def send_command_result(hass, connection, command_id, result, error=None, msg_id=99):
    """Send a hassava/command_result message through the WS handler."""
    from custom_components.hassava.const import COMMAND_RESULT

    handler = hass.ws_commands[COMMAND_RESULT]["handler"]
    msg = {
        "id": msg_id,
        "type": COMMAND_RESULT,
        "command_id": command_id,
        "result": result,
    }
    if error is not None:
        msg["error"] = error
    handler(hass, connection, msg)


def send_background_ack(hass, connection, request_id, msg_id=98):
    """Send a hassava/background_ack message through the WS handler."""
    from custom_components.hassava.const import COMMAND_BACKGROUND_ACK

    handler = hass.ws_commands[COMMAND_BACKGROUND_ACK]["handler"]
    handler(
        hass,
        connection,
        {"id": msg_id, "type": COMMAND_BACKGROUND_ACK, "request_id": request_id},
    )
