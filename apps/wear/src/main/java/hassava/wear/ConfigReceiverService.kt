package hassava.wear

import android.content.Context
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.WearableListenerService
import hassava.core.HaConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Receives the HA URL and long-lived token pushed from the phone app over
 * the Wear OS data layer (issue #46, owner decision 2026-12-27). The phone
 * sends only to the paired watch; the token is never logged. The watch
 * keeps both in its secure storage as one committed profile.
 *
 * Path: /hassava/config — keys "ha_url" and "ha_token".
 */
class ConfigReceiverService : WearableListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        for (event in dataEvents) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val path = event.dataItem.uri.path ?: continue
            if (path != CONFIG_PATH) continue
            val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
            val url = dataMap.getString(KEY_URL)
            val token = dataMap.getString(KEY_TOKEN)
            if (url.isNullOrBlank() || token.isNullOrBlank()) continue
            scope.launch { storeConfig(applicationContext, url, token) }
        }
    }

    private suspend fun storeConfig(context: Context, url: String, token: String) {
        val config = try {
            HaConfig(url, token)
        } catch (e: IllegalArgumentException) {
            return
        }
        val store = WearSecureStore(context)
        // One committed profile: the endpoint and its credential are stored
        // together, never as two separate writes (spec 01).
        store.putAll(mapOf(ProfileKeys.URL to url, ProfileKeys.TOKEN to token))
        // Reconfigure the shared connection if it is running.
        WearHaConnections.process(context, store).reconfigure(config)
    }

    private companion object {
        const val CONFIG_PATH = "/hassava/config"
        const val KEY_URL = "ha_url"
        const val KEY_TOKEN = "ha_token"
    }
}
