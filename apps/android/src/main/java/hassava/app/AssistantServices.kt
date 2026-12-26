package hassava.app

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
 * The device assistant entry point (issue #33, spec 06 § Assistant sheet).
 * Declared in the manifest with the signature-level BIND_VOICE_INTERACTION
 * permission and the android.voice_interaction meta-data, so Android offers
 * hassava under Settings → Default apps → Device assistance app. The system
 * binds here when hassava is the selected assistant; the session itself
 * comes from [HassavaSessionService], named in res/xml/voice_interaction_service.xml.
 */
class HassavaVoiceInteractionService : VoiceInteractionService()

/**
 * Creates the assistant sheet session when the user invokes the assistant.
 *
 * While the sheet is shown this service promotes itself to a microphone
 * foreground service ([showMicForeground], spec 06 § Assistant sheet). The
 * sheet floats over other apps, where Android no longer counts hassava as
 * in-use: a while-in-use microphone grant is then rejected and the recorder
 * receives silence, which the VAD reports as "No speech detected" (found on
 * device 2026-12-26, Galaxy Tab SM-X620, Android 17 — the main app recorded
 * fine, the sheet did not). A foreground service with the microphone type
 * permits microphone access from the background. [hideMicForeground] drops
 * the promotion when the sheet hides or the session ends, so the microphone
 * capability exists only while the sheet is visible.
 */
class HassavaSessionService : VoiceInteractionSessionService() {

    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistantSession(this)

    /**
     * Promotes this running, system-bound service to a microphone foreground
     * service. Promoting a service that is already running is not subject to
     * the background foreground-service start restrictions; starting a new
     * service from [AssistantSession] would be.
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
            // Android can still refuse the promotion (foreground-service
            // start restrictions, while-in-use rules). Logged so a device
            // report shows it; the sheet keeps working without the
            // promotion, with the microphone limits of the while-in-use
            // grant.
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
        // minSdk 26: notification channels always exist.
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
            .setContentText("Microphone access while the assistant sheet is open")
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val TAG = "hassava"
        const val CHANNEL_ID = "assistant_mic"
        const val NOTIFICATION_ID = 1
    }
}
