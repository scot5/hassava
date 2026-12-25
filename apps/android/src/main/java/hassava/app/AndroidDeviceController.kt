package hassava.app

import android.content.Context
import android.media.AudioManager
import hassava.core.Capability
import hassava.core.CommandResult
import hassava.core.DeviceCommand
import hassava.core.DeviceController
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.roundToInt

/**
 * Volume control through Android's AudioManager (spec 02). The volume
 * command sets the music stream, the stream the app plays its replies on;
 * the wire value is a fraction from 0.0 to 1.0 of the stream maximum.
 */
class AndroidDeviceController(context: Context) : DeviceController {

    private val audioManager = context.getSystemService(AudioManager::class.java)

    override fun capabilities(): Set<Capability> = setOf(Capability.VOLUME)

    override suspend fun execute(command: DeviceCommand): CommandResult {
        if (command.name != "volume.set") return CommandResult.Unsupported
        val volume = (command.arguments["volume"] as? JsonPrimitive)
            ?.contentOrNull
            ?.toFloatOrNull()
            ?: return CommandResult.Failed("volume.set needs a numeric volume argument")
        if (volume < 0f || volume > 1f) {
            return CommandResult.Failed("volume $volume is outside 0.0 to 1.0")
        }
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val index = (volume * max).roundToInt().coerceIn(0, max)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
        // Report the real result (spec 02): read the volume back rather than
        // claiming success on the call alone.
        return if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == index) {
            CommandResult.Success
        } else {
            CommandResult.Failed("the volume did not change to $index of $max")
        }
    }
}
