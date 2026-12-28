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
from .hub import current_hub

# HA reports a tool that is not prefixed with the domain of the integration
# providing it, and enforces the prefix from HA 2027.3.
TOOL_ASK_BACKGROUND = f"{DOMAIN}__ask_background"

ERR_NOT_SET_UP = "hassava is not set up"

ASK_BACKGROUND_PARAMETERS = vol.Schema({vol.Required("query"): str})


def _error(message: str) -> ToolResult:
    """Return an error the model must report instead of a started request."""
    return ToolResult(data={"error": message}, error=True)


def _description(agent_name: str) -> str:
    """The tool description suggested in spec 07 § Integration."""
    return (
        f"Hand a question to {agent_name}, a slower but more capable "
        "assistant. Use it for email, web lookups and longer tasks. Do not "
        "use it for the calendar or to control devices. The answer arrives "
        "later as a separate message. Afterwards, only tell the user "
        f"briefly that you are asking {agent_name}."
    )


class AskBackgroundTool(Tool):
    """Hand a question to the background agent, for the asking client."""

    name = TOOL_ASK_BACKGROUND
    title = "Ask the background agent"
    # The question leaves Home Assistant for the background agent, so this
    # reaches outside HA and is not a read-only call on HA's own state.
    annotations = ToolAnnotations(destructive=False, open_world=True)
    integration = DOMAIN
    parameters = ASK_BACKGROUND_PARAMETERS

    def __init__(self, agent_name: str) -> None:
        """Name the agent in the description, as spec 07 asks."""
        self.description = _description(agent_name)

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

    The tool is offered even with no background agent configured: the call
    then refuses with a clear error, rather than the model silently losing
    the tool when the option is empty (spec 07 § Rules).
    """
    if api_id != LLM_API_ASSIST:
        return None
    hub = current_hub(hass)
    if hub is None:
        return None
    return LLMTools(tools=[AskBackgroundTool(hub.background_agent_name)])
