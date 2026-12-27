package hassava.wear

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import hassava.core.AssistState
import hassava.core.ClientInfo
import hassava.core.HaClient
import hassava.core.HaConfig
import hassava.core.HaTransportFactory
import hassava.core.OkHttpHaTransportFactory
import hassava.core.SecureStore
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Keys of the stored HA profile (spec 01: one committed profile). */
internal object ProfileKeys {
    const val URL = "ha_url"
    const val TOKEN = "ha_token"
    const val CLIENT_ID = "client_id"
}

/**
 * The single HA connection of the watch app process (spec 01: one connection,
 * one login). Connects on demand while the app is visible (issue #46,
 * owner decision 2026-12-27): no permanent connection yet, since the E4
 * battery drain of an open socket is untested.
 *
 * Reference counted: [acquire] starts the connection when the app opens and
 * [release] stops it when the app closes. A settings change (config pushed
 * from the phone) replaces the client through [reconfigure].
 *
 * DeviceController is null for now: watch volume control is untested
 * (spec 00 C1).
 */
class WearHaConnection(
    private val store: SecureStore,
    private val transportFactory: () -> HaTransportFactory,
    private val clientInfoProvider: suspend () -> ClientInfo?,
    private val scope: CoroutineScope,
) {
    private var holders = 0

    @Volatile
    private var current: HaClient? = null
    private var stateJob: Job? = null

    private val _client = MutableStateFlow<HaClient?>(null)
    val client: StateFlow<HaClient?> = _client.asStateFlow()

    private val _state = MutableStateFlow(AssistState())
    val state: StateFlow<AssistState> = _state.asStateFlow()

    fun currentClient(): HaClient? = current

    fun acquire() {
        scope.launch {
            holders++
            if (current == null) startClient(null)
        }
    }

    fun release() {
        scope.launch {
            holders = (holders - 1).coerceAtLeast(0)
            if (holders == 0) stopClient()
        }
    }

    fun reconfigure(config: HaConfig) {
        scope.launch {
            stopClient()
            // Only start the replacement client when a screen holds the
            // connection open (spec 01 § Connection: connect on demand while
            // the app is visible). With no holder, the next acquire() loads
            // the stored profile (CodeRabbit review, PR #51).
            if (holders > 0) startClient(config)
        }
    }

    private suspend fun startClient(config: HaConfig?) {
        val cfg = config ?: loadConfig() ?: return
        val c = HaClient(
            cfg,
            transportFactory(),
            scope,
            clientInfo = clientInfoProvider(),
            deviceController = null,
        )
        current = c
        _client.value = c
        stateJob = scope.launch { c.state.collect { _state.value = it } }
        c.start()
    }

    private fun stopClient() {
        stateJob?.cancel()
        stateJob = null
        current?.stop()
        current = null
        _client.value = null
        _state.value = AssistState()
    }

    private suspend fun loadConfig(): HaConfig? {
        val url = store.get(ProfileKeys.URL)
        val token = store.get(ProfileKeys.TOKEN)
        if (url.isNullOrBlank() || token.isNullOrBlank()) return null
        return try {
            HaConfig(url, token)
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}

/** The process-wide connection: one instance for the whole watch app. */
object WearHaConnections {
    private var instance: WearHaConnection? = null

    @Synchronized
    fun process(context: Context, store: SecureStore): WearHaConnection {
        return instance ?: WearHaConnection(
            store = store,
            transportFactory = { OkHttpHaTransportFactory() },
            clientInfoProvider = { loadClientInfo(context, store) },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        ).also { instance = it }
    }
}

/**
 * The identity this watch registers with the companion integration
 * (spec 02). The client id is generated once and kept in the secure
 * storage, so HA sees the same device across reinstalls of the connection.
 */
private suspend fun loadClientInfo(context: Context, store: SecureStore): ClientInfo {
    val id = store.get(ProfileKeys.CLIENT_ID)
        ?: UUID.randomUUID().toString().also { store.put(ProfileKeys.CLIENT_ID, it) }
    val version = try {
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0),
            ).versionName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }
    } catch (e: Exception) {
        null
    } ?: "unknown"
    return ClientInfo(
        clientId = id,
        name = Build.MODEL,
        platform = "wear",
        appVersion = version,
    )
}
