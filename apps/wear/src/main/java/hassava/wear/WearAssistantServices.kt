package hassava.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * The watch device assistant entry point (issue #48). Declared in the manifest
 * with the signature-level BIND_VOICE_INTERACTION permission and the
 * android.voice_interaction meta-data, so Wear OS offers hassava under the
 * device assistant setting. The system binds here when hassava is the selected
 * assistant; the session itself comes from [WearAssistantSessionService],
 * named in res/xml/voice_interaction_service.xml.
 *
 * Mirrors [hassava.app.HassavaVoiceInteractionService] on the phone (issue #33).
 */
class WearVoiceInteractionService : VoiceInteractionService()

/**
 * Creates the watch assistant session when the user invokes the assistant
 * (issue #48). The session opens full-screen on the watch (no bottom-sheet
 * metaphor on Wear OS) and starts listening immediately.
 *
 * While the session is shown this service promotes itself to a microphone
 * foreground service ([showMicForeground]), mirroring the phone's
 * [hassava.app.HassavaSessionService]. Whether Wear OS rejects a while-in-use
 * microphone grant for a full-screen voice interaction session is untested
 * (spec 00 D5/D6); the promotion is kept so microphone access works regardless,
 * and dropped when the session hides or ends.
 */
class WearAssistantSessionService : VoiceInteractionSessionService() {

    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        WearAssistantSession(this)

    /**
     * Promotes this running, system-bound service to a microphone foreground
     * service. Promoting a service that is already running is not subject to
     * the background foreground-service start restrictions.
     */
    fun showMicForeground() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    micNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIFICATION_ID, micNotification())
            }
        } catch (e: Exception) {
            // The system can still refuse the promotion. Logged so a device
            // report shows it; the session keeps working without the
            // promotion, with the microphone limits of the while-in-use grant.
            Log.w(TAG, "microphone foreground service not started", e)
        }
    }

    /** Drops the foreground promotion; the system binding keeps the service. */
    fun hideMicForeground() {
        if (Build.VERSION.SDK_INT >= 33) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onDestroy() {
        // Safety net when the system unbinds without a session callback.
        hideMicForeground()
        super.onDestroy()
    }

    /** The ongoing notification of the microphone foreground service. */
    private fun micNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Assistant microphone",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("hassava assistant")
            .setContentText("Microphone access while the assistant is open")
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val TAG = "hassava"
        const val CHANNEL_ID = "assistant_mic"
        const val NOTIFICATION_ID = 1
    }
}
