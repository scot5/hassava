package hassava.core

import kotlinx.serialization.json.JsonObject
import kotlin.time.Instant

/** What a client can do; reported to HA at registration (spec 02). */
enum class Capability {
    VOLUME,
}

/** The identity a client registers with the companion integration (spec 02). */
data class ClientInfo(
    val clientId: String,
    val name: String,
    val platform: String,
    val appVersion: String,
)

/**
 * A command from HA, parsed defensively from a subscription event (spec 02).
 * [expiresAt] is always present: a command without a trustworthy expiry is
 * dropped before it reaches the controller, so a shutdown cannot fire hours
 * late.
 */
data class DeviceCommand(
    val id: String,
    val name: String,
    val arguments: JsonObject,
    val expiresAt: Instant,
)

/**
 * The real outcome of a command (spec 02). The assistant must report it and
 * never claim success early.
 */
sealed interface CommandResult {
    data object Success : CommandResult
    data object NeedsUserAction : CommandResult
    data object Unsupported : CommandResult
    data class Failed(val reason: String) : CommandResult
}

/**
 * Platform device control, behind an interface so the core makes no direct
 * platform calls (spec 01). [capabilities] is reported at registration;
 * [execute] runs one command from the fixed list — never an arbitrary
 * command from the language model — and returns the real result.
 */
interface DeviceController {
    fun capabilities(): Set<Capability>
    suspend fun execute(command: DeviceCommand): CommandResult
}
