"""Config flow for the hassava integration: a single entry, no credentials."""
from __future__ import annotations

try:
    import probatio as vol  # HA 2026.9+ validation engine
except ImportError:  # older HA versions
    import voluptuous as vol

from homeassistant import config_entries
from homeassistant.helpers import config_validation as cv, selector

from .const import (
    CONF_AGENT_NAME,
    CONF_ALLOWED_AGENTS,
    CONF_BACKGROUND_AGENT,
    CONF_DO_NOT_FORWARD_FOR,
    CONF_FORWARD_FOR,
    CONF_KEEP_ANSWERS_MINUTES,
    CONF_TIME_LIMIT_MINUTES,
    DEFAULT_DO_NOT_FORWARD_FOR,
    DEFAULT_FORWARD_FOR,
    DEFAULT_KEEP_ANSWERS_MINUTES,
    DEFAULT_TIME_LIMIT_MINUTES,
    DOMAIN,
)


class HassavaConfigFlow(config_entries.ConfigFlow, domain=DOMAIN):
    """Handle the config flow. One entry per HA instance."""

    VERSION = 1

    async def async_step_user(self, user_input=None):
        """Create the single entry; abort if one already exists."""
        if self._async_current_entries():
            return self.async_abort(reason="single_instance_allowed")
        return self.async_create_entry(title="hassava", data={})

    @staticmethod
    def async_get_options_flow(config_entry):
        """Return the options flow (background agent settings, spec 07)."""
        return HassavaOptionsFlow()


class HassavaOptionsFlow(config_entries.OptionsFlow):
    """Options for the background agent (spec 07 § Settings).

    These decide what the model hands over and which agents may ask; the
    switch decides whether the feature is on and, by its exposure, which
    assistants get the tool.
    """

    async def async_step_init(self, user_input=None):
        """Show the options form, or save the submitted options."""
        entry = getattr(self, "config_entry", None)
        options = entry.options if entry is not None else {}
        if user_input is not None:
            # Keep what this form does not show (the switch's own state), but
            # an agent field left empty still clears the agent.
            merged = {**options, **user_input}
            if CONF_BACKGROUND_AGENT not in user_input:
                merged.pop(CONF_BACKGROUND_AGENT, None)
            return self.async_create_entry(title="", data=merged)
        schema_dict = {
            # The routing text the model sees. Both parts are the user's
            # choice, so the model hands over the questions they want
            # (spec 07 § Settings).
            vol.Optional(
                CONF_FORWARD_FOR,
                default=options.get(CONF_FORWARD_FOR, DEFAULT_FORWARD_FOR),
            ): selector.TextSelector(selector.TextSelectorConfig(multiline=True)),
            vol.Optional(
                CONF_DO_NOT_FORWARD_FOR,
                default=options.get(
                    CONF_DO_NOT_FORWARD_FOR, DEFAULT_DO_NOT_FORWARD_FOR
                ),
            ): selector.TextSelector(selector.TextSelectorConfig(multiline=True)),
            # Empty means every agent except the background agent itself.
            # A conversation-agent selector holds one agent only (HA 2026.12),
            # so the agents are picked as conversation entities.
            vol.Optional(
                CONF_ALLOWED_AGENTS,
                default=options.get(CONF_ALLOWED_AGENTS, []),
            ): selector.EntitySelector(
                selector.EntitySelectorConfig(domain="conversation", multiple=True)
            ),
            # Empty means the chosen agent entity's own name is used.
            vol.Optional(
                CONF_AGENT_NAME,
                default=options.get(CONF_AGENT_NAME, ""),
            ): cv.string,
            vol.Optional(
                CONF_TIME_LIMIT_MINUTES,
                default=options.get(
                    CONF_TIME_LIMIT_MINUTES, DEFAULT_TIME_LIMIT_MINUTES
                ),
            ): cv.positive_int,
            vol.Optional(
                CONF_KEEP_ANSWERS_MINUTES,
                default=options.get(
                    CONF_KEEP_ANSWERS_MINUTES, DEFAULT_KEEP_ANSWERS_MINUTES
                ),
            ): cv.positive_int,
        }
        # Use suggested_value (not default) for the agent so the saved value
        # is shown as a suggestion but the user can still clear the field.
        # A default would prevent clearing; no default hides the saved value.
        saved_agent = options.get(CONF_BACKGROUND_AGENT)
        agent_key = vol.Optional(
            CONF_BACKGROUND_AGENT,
            description=(
                {"suggested_value": saved_agent} if saved_agent is not None else {}
            ),
        )
        schema_dict[agent_key] = selector.EntitySelector(
            selector.EntitySelectorConfig(domain="conversation")
        )
        return self.async_show_form(
            step_id="init",
            data_schema=vol.Schema(schema_dict),
        )
