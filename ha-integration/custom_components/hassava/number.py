"""Volume number entity for a hassava client.

The entity state only changes when the client confirms the command, so HA
never shows a volume the client did not actually set.
"""
from __future__ import annotations

from homeassistant.components.number import NumberEntity, NumberMode
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.entity import DeviceInfo

from .const import DATA_HUB, DOMAIN
from .hub import HassavaHub


async def async_setup_entry(
    hass: HomeAssistant, entry: ConfigEntry, async_add_entities
) -> None:
    """Store the add callback so the hub can add an entity per client.

    Clients register after HA has started, so no entity exists yet at
    setup time; the hub adds one when a client registers with the volume
    capability.
    """
    hub: HassavaHub = hass.data[DOMAIN][DATA_HUB]
    hub.set_add_entities(async_add_entities)


class HassavaVolumeNumber(NumberEntity):
    """Volume slider (0 to 1 of the stream maximum) on a client's device."""

    _attr_native_min_value = 0.0
    _attr_native_max_value = 1.0
    _attr_native_step = 0.01
    _attr_mode = NumberMode.SLIDER
    _attr_has_entity_name = True
    _attr_name = "Volume"

    def __init__(self, hub: HassavaHub, client_id: str) -> None:
        self._hub = hub
        self._client_id = client_id
        self._attr_unique_id = f"{client_id}_volume"
        self._attr_device_info = DeviceInfo(identifiers={(DOMAIN, client_id)})
        # A client that registered and disconnected before the platform was
        # set up gets its entity in the catch-up: it must start unavailable,
        # not available (spec 02: entities follow the client's connection).
        session = hub.sessions.get(client_id)
        self._attr_available = session.online if session is not None else False
        self._attr_native_value: float | None = None

    @property
    def native_value(self) -> float | None:
        """The last volume the client confirmed; None until the first success."""
        return self._attr_native_value

    @callback
    def set_available(self, available: bool) -> None:
        """Mark the entity (un)available and push the state to HA."""
        self._attr_available = available
        if getattr(self, "hass", None) is not None:
            self.async_write_ha_state()

    async def async_set_native_value(self, value: float) -> None:
        """Send volume.set to the client and follow its confirmed result."""
        confirmed = await self._hub.async_set_volume(self._client_id, value)
        self._attr_native_value = confirmed
        self.async_write_ha_state()
