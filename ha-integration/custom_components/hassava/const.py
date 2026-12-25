"""Constants for the hassava integration."""

DOMAIN = "hassava"

# Keys in hass.data[DOMAIN].
DATA_HUB = "hub"
DATA_WS_REGISTERED = "ws_commands_registered"

PLATFORMS = ["number"]

# WebSocket command types (wire protocol, spec 02).
COMMAND_REGISTER = "hassava/register"
COMMAND_SUBSCRIBE = "hassava/subscribe_commands"
COMMAND_RESULT = "hassava/command_result"

CAPABILITY_VOLUME = "volume"
COMMAND_VOLUME_SET = "volume.set"

RESULT_SUCCESS = "success"
RESULT_NEEDS_USER_ACTION = "needs_user_action"
RESULT_UNSUPPORTED = "unsupported"
RESULT_FAILED = "failed"
RESULT_VALUES = [
    RESULT_SUCCESS,
    RESULT_NEEDS_USER_ACTION,
    RESULT_UNSUPPORTED,
    RESULT_FAILED,
]

COMMAND_TIMEOUT = 10  # seconds to wait for the client's result
COMMAND_EXPIRES_IN = 30  # seconds until the client drops the command
COMMAND_LOG_SIZE = 50  # executed commands kept in the local log
