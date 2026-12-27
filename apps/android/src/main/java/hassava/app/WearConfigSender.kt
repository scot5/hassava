package hassava.app

import android.content.Context
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.tasks.await

/**
 * Sends the stored HA profile (URL + long-lived token) to the paired watch
 * over the Wear OS data layer (issue #46, owner decision 2026-12-27).
 * Sent only to the paired watch; the token is never logged. The watch keeps
 * both in its secure storage.
 *
 * Path: /hassava/config — keys "ha_url" and "ha_token".
 */
class WearConfigSender(private val context: Context) {

    /**
     * Pushes the current profile to the paired watch. Returns true when the
     * data item was written; the data layer delivers it when the watch is in
     * range. Throws when no profile is stored or the play-services call
     * fails.
     */
    suspend fun sendConfig(url: String, token: String): Boolean {
        val request = PutDataMapRequest.create(CONFIG_PATH).apply {
            dataMap.putString(KEY_URL, url)
            dataMap.putString(KEY_TOKEN, token)
            // A changing timestamp forces delivery even when the payload is
            // identical to the previous send.
            dataMap.putLong(KEY_TIMESTAMP, System.currentTimeMillis())
        }.asPutDataRequest().setUrgent()
        Wearable.getDataClient(context).putDataItem(request).await()
        return true
    }

    private companion object {
        const val CONFIG_PATH = "/hassava/config"
        const val KEY_URL = "ha_url"
        const val KEY_TOKEN = "ha_token"
        const val KEY_TIMESTAMP = "timestamp"
    }
}
