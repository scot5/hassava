package hassava.app

import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/**
 * The device assistant entry point (issue #33, spec 06 § Assistant sheet).
 * Declared in the manifest with the signature-level BIND_VOICE_INTERACTION
 * permission and the android.voice_interaction meta-data, so Android offers
 * hassava under Settings → Default apps → Device assistance app. The system
 * binds here when hassava is the selected assistant; the session itself
 * comes from [HassavaSessionService], named in res/xml/voice_interaction_service.xml.
 */
class HassavaVoiceInteractionService : VoiceInteractionService()

/** Creates the assistant sheet session when the user invokes the assistant. */
class HassavaSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistantSession(this)
}
