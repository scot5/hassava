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
    CONF_BACKGROUND_AGENT,
    CONF_KEEP_ANSWERS_MINUTES,
    CONF_TIME_LIMIT_MINUTES,
    DEFAULT_AGENT_NAME,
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

    The feature is off while no background agent is set.
    """

    async def async_step_init(self, user_input=None):
        """Show the options form, or save the submitted options."""
        if user_input is not None:
            return self.async_create_entry(title="", data=user_input)
        return self.async_show_form(
            step_id="init",
            data_schema=vol.Schema(
                {
                    vol.Optional(CONF_BACKGROUND_AGENT): selector.EntitySelector(
                        selector.EntitySelectorConfig(domain="conversation")
                    ),
                    vol.Optional(
                        CONF_AGENT_NAME, default=DEFAULT_AGENT_NAME
                    ): cv.string,
                    vol.Optional(
                        CONF_TIME_LIMIT_MINUTES, default=DEFAULT_TIME_LIMIT_MINUTES
                    ): cv.positive_int,
                    vol.Optional(
                        CONF_KEEP_ANSWERS_MINUTES,
                        default=DEFAULT_KEEP_ANSWERS_MINUTES,
                    ): cv.positive_int,
                }
            ),
        )
