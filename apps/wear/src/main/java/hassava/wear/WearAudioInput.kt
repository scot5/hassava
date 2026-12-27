package hassava.wear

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
 * The blocking AudioRecord loop runs on the IO dispatcher.
 *
 * Mirrors [hassava.app.AndroidAudioInput] on the phone; Wear OS uses the same
 * AudioRecord API.
 */
class WearAudioInput(private val context: Context) : AudioInput {

    private val lock = Any()
    private var session: Session? = null
    private var pendingStops = 0

    private class Session {
        @Volatile var stopped = false
    }

    override fun start(): Flow<ByteArray> = channelFlow {
        requirePermission()
        val s = beginSession() ?: return@channelFlow
        val recorder = openRecorder()
        try {
            recorder.startRecording()
            recordLoop(recorder, s)
        } finally {
            endSession(s, recorder)
        }
    }.flowOn(Dispatchers.IO)

    private fun requirePermission() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw HaException(HaError.MicPermissionMissing)
        }
    }

    private fun beginSession(): Session? = synchronized(lock) {
        if (pendingStops > 0) {
            pendingStops--
            null
        } else {
            Session().also { session = it }
        }
    }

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

    private suspend fun ProducerScope<ByteArray>.recordLoop(recorder: AudioRecord, s: Session) {
        val buffer = ByteArray(CHUNK_BYTES)
        while (isActive && !s.stopped) {
            val read = recorder.read(buffer, 0, buffer.size)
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
                pendingStops++
            }
        }
    }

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
