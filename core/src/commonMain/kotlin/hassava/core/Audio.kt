package hassava.core

import kotlinx.coroutines.flow.Flow

/**
 * Platform microphone, behind an interface so the core makes no direct
 * platform calls (spec 01). [start] emits PCM chunks (16 kHz, 16-bit, mono)
 * until [stop] is called, then completes; completing the flow marks the end
 * of speech. Implementations throw [HaException] with
 * [HaError.MicPermissionMissing] when the microphone permission is missing.
 */
interface AudioInput {
    fun start(): Flow<ByteArray>
    fun stop()
}

/**
 * Platform speaker, behind an interface (spec 01). [play] streams the audio
 * at [url] and returns when playback finishes or [stop] is called.
 */
interface AudioOutput {
    suspend fun play(url: String)
    fun stop()
}

/**
 * Platform secure storage for tokens (spec 01: tokens go in the platform's
 * secure storage, never in plain files or logs).
 */
interface SecureStore {
    suspend fun get(key: String): String?
    suspend fun put(key: String, value: String)
    suspend fun delete(key: String)
}
