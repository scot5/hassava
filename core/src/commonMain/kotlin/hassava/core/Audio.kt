package hassava.core

import kotlinx.coroutines.flow.Flow

/**
 * Platform microphone, behind an interface so the core makes no direct
 * platform calls (spec 01). [start] emits PCM chunks (16 kHz, 16-bit, mono)
 * until [stop] is called, then completes; completing the flow marks the end
 * of speech. Implementations throw [HaException] with
 * [HaError.MicPermissionMissing] when the microphone permission is missing.
 * Use a fresh instance per run: starting a run retires the previous run's
 * endpoints, and sharing one instance between runs would let that retirement
 * stop the new run's recording.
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

    /**
     * Stores several keys as one committed profile (for example the HA URL
     * together with its token), so a partial write cannot pair a new endpoint
     * with an old credential. The default stores them one by one; platforms
     * with atomic multi-key writes override this.
     */
    suspend fun putAll(values: Map<String, String>) {
        for ((key, value) in values) {
            put(key, value)
        }
    }
}
