package hassava.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import hassava.core.AudioInput
import hassava.core.HaError
import hassava.core.HaException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive

/**
 * Microphone input: 16 kHz, 16-bit, mono PCM chunks (spec 01). [start] emits
 * chunks until [stop] is called; completing the flow marks the end of speech.
 * The blocking AudioRecord loop runs on the IO dispatcher. A [stop] that
 * arrived before the session was registered makes [start]'s flow complete
 * with [StopBeforeStartSignal] instead of recording, so [VadAudioInput] can
 * tell a stop before recording from a release during capture (issue #67,
 * PR #68 review); consumers other than [VadAudioInput] must handle it.
 */
class AndroidAudioInput(private val context: Context) : AudioInput {

    private val lock = Any()
    private var session: Session? = null
    private var pendingStops = 0

    private class Session {
        // Written by stop() on the main thread, read by recordLoop() on the IO
        // dispatcher: volatile so the recording thread observes the stop.
        @Volatile var stopped = false
    }

    override fun start(): Flow<ByteArray> = channelFlow {
        requirePermission()
        // The button was released before recording could start: signal it
        // with StopBeforeStartSignal so the wrapper completes silently
        // instead of surfacing NoSpeechDetected (issue #67, PR #68 review).
        val s = beginSession() ?: throw StopBeforeStartSignal()
        val recorder = openRecorder()
        try {
            recorder.startRecording()
            recordLoop(recorder, s)
        } finally {
            endSession(s, recorder)
        }
    }.flowOn(Dispatchers.IO)

    /** Throws when the microphone permission is missing (spec 01 error). */
    private fun requirePermission() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw HaException(HaError.MicPermissionMissing)
        }
    }

    /** Registers a new session, or returns null when a stop arrived first. */
    private fun beginSession(): Session? = synchronized(lock) {
        if (pendingStops > 0) {
            pendingStops--
            null
        } else {
            Session().also { session = it }
        }
    }

    /**
     * Opens the recorder. Callers must have passed [requirePermission]
     * first; the annotation keeps lint's permission dataflow happy now that
     * the check and the constructor live in separate functions.
     */
    @SuppressLint("MissingPermission")
    private fun openRecorder(): AudioRecord {
        val minBuffer = AudioRecord.getMinBufferSize(RATE, CHANNEL, ENCODING)
        return AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            RATE,
            CHANNEL,
            ENCODING,
            maxOf(minBuffer, CHUNK_BYTES * 2),
        )
    }

    /** Reads PCM chunks until the session is stopped or the flow is cancelled. */
    private suspend fun ProducerScope<ByteArray>.recordLoop(recorder: AudioRecord, s: Session) {
        val buffer = ByteArray(CHUNK_BYTES)
        while (isActive && !s.stopped) {
            val read = recorder.read(buffer, 0, buffer.size)
            // ERROR_DEAD_OBJECT and friends: the recorder is unusable. check
            // throws so the run reports an audio-input failure and the finally
            // block releases the recorder.
            check(read >= 0) { "AudioRecord.read failed: $read" }
            if (read > 0) send(buffer.copyOf(read))
        }
    }

    private fun endSession(s: Session, recorder: AudioRecord) {
        synchronized(lock) {
            if (session === s) session = null
        }
        try {
            recorder.stop()
        } catch (_: Exception) {
            // Already stopped; nothing left to release but the recorder.
        }
        recorder.release()
    }

    override fun stop() {
        synchronized(lock) {
            val s = session
            if (s != null) {
                s.stopped = true
            } else {
                // No recording yet; the next start() signals it with
                // StopBeforeStartSignal instead of recording.
                pendingStops++
            }
        }
    }

    /**
     * Forgets stops recorded before any recording started. Called when a new
     * run begins, so a stop left over from a run that ended before its audio
     * started cannot cut the next run's audio short.
     */
    fun clearPendingStops() {
        synchronized(lock) {
            pendingStops = 0
        }
    }

    private companion object {
        const val RATE = 16000
        val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        const val CHUNK_BYTES = 3200 // 100 ms at 16 kHz, 16-bit, mono
    }
}
