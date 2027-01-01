"""The switch that turns the background agent on and off (spec 07).

It is also the exposure point for the LLM tool: the tool is offered to an
assistant only when this switch is on and exposed to that assistant, so the
Expose screen decides which assistants may hand a question over.
"""
from __future__ import annotations

from homeassistant.components.switch import SwitchEntity
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.entity import DeviceInfo

from .const import DATA_HUB, DOMAIN, HUB_DEVICE_NAME, SWITCH_BACKGROUND_AGENT
from .hub import MANUFACTURER, HassavaHub


async def async_setup_entry(  # NOSONAR - HA awaits this hook, so it must be async
    hass: HomeAssistant, entry: ConfigEntry, async_add_entities
) -> None:
    """Add the background agent switch for the entry.

    The switch is named for the feature, not for the agent: any capable
    conversation agent can fill the role.
    """
    hub: HassavaHub = hass.data[DOMAIN][DATA_HUB]
    entity = HassavaBackgroundSwitch(hub, entry)
    hub.set_background_switch(entity)
    async_add_entities([entity])


class HassavaBackgroundSwitch(SwitchEntity):
    """Whether questions may be handed to the background agent."""

    _attr_has_entity_name = True
    _attr_name = SWITCH_BACKGROUND_AGENT

    def __init__(self, hub: HassavaHub, entry: ConfigEntry) -> None:
        self._hub = hub
        self._entry = entry
        self._attr_unique_id = f"{entry.entry_id}_background_agent"
        self._attr_device_info = DeviceInfo(
            identifiers={(DOMAIN, f"hub_{entry.entry_id}")},
            name=HUB_DEVICE_NAME,
            manufacturer=MANUFACTURER,
        )

    @property
    def is_on(self) -> bool:
        """Whether the feature is on; on until the user turns it off."""
        return self._hub.background_enabled

    async def async_turn_on(self, **kwargs) -> None:
        """Turn the feature on."""
        self._set_enabled(True)

    async def async_turn_off(self, **kwargs) -> None:
        """Turn the feature off, for both routes into it."""
        self._set_enabled(False)

    @callback
    def _set_enabled(self, enabled: bool) -> None:
        """Store the choice in the entry's options and show it."""
        self._hub.set_background_enabled(enabled)
        self.async_write_ha_state()
