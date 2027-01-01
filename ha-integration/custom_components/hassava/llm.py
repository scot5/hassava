"""The background agent as an LLM tool (spec 07, build order step 5).

HA's `llm` integration imports this platform for every integration that is
loaded and calls `async_get_tools` each time it builds an API instance for a
conversation agent. The tool hands a question to the configured background
agent; the answer arrives later as a separate message on the asking client.

The LLM API surface pinned here is HA 2026.12.3's: the `llm` platform
(`LLMTools`, `async_get_tools`) plus `homeassistant.helpers.llm` (`Tool`,
`ToolInput`, `ToolResult`, `LLMContext`).
"""
from __future__ import annotations

try:
    import probatio as vol  # HA 2026.9+ validation engine
except ImportError:  # older HA versions
    import voluptuous as vol

from homeassistant.components.homeassistant import async_should_expose
from homeassistant.components.llm import LLMTools
from homeassistant.core import HomeAssistant, callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.llm import (
    LLM_API_ASSIST,
    LLMContext,
    Tool,
    ToolAnnotations,
    ToolInput,
    ToolResult,
)

from .const import DOMAIN
from .hub import HassavaHub, current_hub

# HA reports a tool that is not prefixed with the domain of the integration
# providing it, and enforces the prefix from HA 2027.3.
TOOL_ASK_BACKGROUND = f"{DOMAIN}__ask_background"

ERR_NOT_SET_UP = "hassava is not set up"

ASK_BACKGROUND_PARAMETERS = vol.Schema({vol.Required("query"): str})


def _error(message: str) -> ToolResult:
    """Return an error the model must report instead of a started request."""
    return ToolResult(data={"error": message}, error=True)


def _description(hub: HassavaHub) -> str:
    """The tool description, from the agent name and the routing options.

    The shape is the text suggested in spec 07 § Integration; the parts that
    say what to hand over and what to keep are the user's options, so the
    model routes as the user wants.
    """
    name = hub.background_agent_name
    return (
        f"Hand a question to {name}, a slower but more capable assistant. "
        f"Use it for {hub.background_forward_for}. Do not use it for "
        f"{hub.background_do_not_forward_for}. The answer arrives later as a "
        "separate message. Afterwards, only tell the user briefly that you "
        f"are asking {name}."
    )


def _offered(hass: HomeAssistant, hub: HassavaHub, llm_context: LLMContext) -> bool:
    """Whether this assistant and agent may be offered the tool (spec 07).

    Three gates, in the order the user sets them: the switch is on, the
    agent is one of the allowed agents (when the list is set), and the
    switch is exposed to the assistant handling the request.
    """
    if not hub.background_enabled:
        return False
    allowed = hub.background_allowed_agents
    if allowed and llm_context.agent_id not in allowed:
        return False
    entity_id = hub.background_switch_entity_id
    if entity_id is None:
        # The switch platform is not up yet. Do not hide the feature on a
        # race: the switch is exposed by default once it exists.
        return True
    return async_should_expose(hass, llm_context.assistant, entity_id)


class AskBackgroundTool(Tool):
    """Hand a question to the background agent, for the asking client."""

    name = TOOL_ASK_BACKGROUND
    title = "Ask the background agent"
    # The question leaves Home Assistant for the background agent, so this
    # reaches outside HA and is not a read-only call on HA's own state.
    annotations = ToolAnnotations(destructive=False, open_world=True)
    integration = DOMAIN
    parameters = ASK_BACKGROUND_PARAMETERS

    def __init__(self, hub: HassavaHub) -> None:
        """Describe the agent and the routing the user configured."""
        self.description = _description(hub)

    async def async_call(
        self, hass: HomeAssistant, tool_input: ToolInput, llm_context: LLMContext
    ) -> ToolResult:
        """Start a background request for the client that asked (spec 07).

        Refusals come back as a `ToolResult` with `error=True`, so the model
        has to report them and can never claim the request started.
        """
        data = self.parameters(tool_input.tool_args)
        hub = current_hub(hass)
        if hub is None:
            return _error(ERR_NOT_SET_UP)
        # A call from the background agent itself would make it ask itself in
        # a loop (spec 07 § Rules).
        agent_id = hub.background_agent_id
        if agent_id is not None and llm_context.agent_id == agent_id:
            return _error(
                f"{hub.background_agent_name} cannot hand a question to itself"
            )
        # The answer goes back to the device that asked, so there must be one.
        device_id = llm_context.device_id
        if device_id is None:
            return _error(
                "The question did not come from a hassava client, so there is "
                "no device to send the answer to"
            )
        # A conversation call always carries a context with its HA user; the
        # hub binds the request to it, so only that user's session gets the
        # answer (spec 07).
        context = llm_context.context
        user_id = context.user_id if context is not None else None
        try:
            # Every refusal in the hub (no agent set, unknown device, already
            # 3 requests running, no owning user) reaches the model here.
            hub.start_background(
                device_id, data["query"], llm_context.language, user_id
            )
        except HomeAssistantError as err:
            return _error(str(err))
        return ToolResult(data={"status": "started"})


@callback
def async_get_tools(
    hass: HomeAssistant, llm_context: LLMContext, api_id: str
) -> LLMTools | None:
    """Return the hassava tools for the Assist API, or None for other APIs.

    The tool is offered whenever the switch is on and exposed to this
    assistant, also with no background agent configured: the call then
    refuses with a clear error, rather than the model silently losing the
    tool when the option is empty (spec 07 § Rules).
    """
    if api_id != LLM_API_ASSIST:
        return None
    hub = current_hub(hass)
    if hub is None or not _offered(hass, hub, llm_context):
        return None
    return LLMTools(tools=[AskBackgroundTool(hub)])
