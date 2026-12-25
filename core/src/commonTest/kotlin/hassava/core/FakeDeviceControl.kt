package hassava.core

import kotlin.time.Clock
import kotlin.time.Instant

/** Records the commands it executed and answers with a fixed result. */
internal class FakeDeviceController(
    private val caps: Set<Capability> = setOf(Capability.VOLUME),
    private val result: CommandResult = CommandResult.Success,
) : DeviceController {
    val executed = mutableListOf<DeviceCommand>()

    override fun capabilities(): Set<Capability> = caps

    override suspend fun execute(command: DeviceCommand): CommandResult {
        executed.add(command)
        return result
    }
}

/** A clock fixed at one instant, so expiry tests are deterministic. */
internal class FakeClock(private val fixed: Instant) : Clock {
    override fun now(): Instant = fixed
}
