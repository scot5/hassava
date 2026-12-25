package hassava.app

import android.Manifest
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive

/**
 * Microphone input: 16 kHz, 16-bit, mono PCM chunks (spec 01). [start] emits
 * chunks until [stop] is called; completing the flow marks the end of speech.
 * The blocking AudioRecord loop runs on the IO dispatcher.
 */
class AndroidAudioInput(private val context: Context) : AudioInput {

    private val lock = Any()
    private var session: Session? = null
    private var pendingStops = 0

    private class Session {
        var stopped = false
    }

    override fun start(): Flow<ByteArray> = channelFlow {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw HaException(HaError.MicPermissionMissing)
        }
        val s = Session()
        synchronized(lock) {
            // The button was released before recording could start: complete
            // immediately so the run still sends its end-of-speech byte.
            if (pendingStops > 0) {
                pendingStops--
                return@channelFlow
            }
            session = s
        }
        val minBuffer = AudioRecord.getMinBufferSize(RATE, CHANNEL, ENCODING)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            RATE,
            CHANNEL,
            ENCODING,
            maxOf(minBuffer, CHUNK_BYTES * 2),
        )
        try {
            recorder.startRecording()
            val buffer = ByteArray(CHUNK_BYTES)
            while (isActive && !s.stopped) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) send(buffer.copyOf(read))
            }
        } finally {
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
    }.flowOn(Dispatchers.IO)

    override fun stop() {
        synchronized(lock) {
            val s = session
            if (s != null) {
                s.stopped = true
            } else {
                // No recording yet; the next start() ends speech immediately.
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
