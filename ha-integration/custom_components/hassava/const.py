"""Constants for the hassava integration."""

DOMAIN = "hassava"

# Keys in hass.data[DOMAIN].
DATA_HUB = "hub"
DATA_WS_REGISTERED = "ws_commands_registered"
DATA_SERVICE_REGISTERED = "service_registered"

PLATFORMS = ["number", "switch"]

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

# Background agent (spec 07, direct route).
COMMAND_BACKGROUND_ACK = "hassava/background_ack"
SERVICE_ASK_BACKGROUND = "ask_background"

EVENT_BACKGROUND_PENDING = "background_pending"
EVENT_BACKGROUND_ANSWER = "background_answer"

BACKGROUND_STATUS_RUNNING = "running"
BACKGROUND_STATUS_SUCCESS = "success"
BACKGROUND_STATUS_FAILED = "failed"

# Options flow keys and defaults (spec 07 § Settings).
CONF_BACKGROUND_AGENT = "background_agent"
CONF_AGENT_NAME = "agent_name"
CONF_FORWARD_FOR = "forward_for"
CONF_DO_NOT_FORWARD_FOR = "do_not_forward_for"
CONF_ALLOWED_AGENTS = "allowed_agents"
CONF_ENABLED = "background_enabled"
CONF_TIME_LIMIT_MINUTES = "time_limit_minutes"
CONF_KEEP_ANSWERS_MINUTES = "keep_answers_minutes"

DEFAULT_AGENT_NAME = "Hermes"
DEFAULT_FORWARD_FOR = "email, web lookups and longer tasks"
DEFAULT_DO_NOT_FORWARD_FOR = "the calendar or controlling devices"
DEFAULT_TIME_LIMIT_MINUTES = 10
DEFAULT_KEEP_ANSWERS_MINUTES = 60

# The switch that turns the feature on and, by being exposed to an assistant,
# decides which assistants may hand a question over (spec 07).
SWITCH_BACKGROUND_AGENT = "Background agent"
HUB_DEVICE_NAME = "hassava"

MAX_RUNNING_BACKGROUND_PER_CLIENT = 3
