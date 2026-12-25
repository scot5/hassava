"""Config flow for the hassava integration: a single entry, no credentials."""
from __future__ import annotations

from homeassistant import config_entries

from .const import DOMAIN


class HassavaConfigFlow(config_entries.ConfigFlow, domain=DOMAIN):
    """Handle the config flow. One entry per HA instance."""

    VERSION = 1

    async def async_step_user(self, user_input=None):
        """Create the single entry; abort if one already exists."""
        if self._async_current_entries():
            return self.async_abort(reason="single_instance_allowed")
        return self.async_create_entry(title="hassava", data={})
