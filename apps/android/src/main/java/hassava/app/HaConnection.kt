package hassava.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import hassava.core.AssistState
import hassava.core.ClientInfo
import hassava.core.DeviceController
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
 * The single HA connection of the app process (spec 01: one connection, one
 * login; spec 02: one registration), shared by the main app and the assistant
 * sheet (issue #33, owner decision 2026-12-25). Both screens run their runs
 * through this one client, so a command from HA is received and executed
 * once, and the registration of spec 02 stays single.
 *
 * Reference counted: [acquire] starts the connection when the first screen
 * opens and [release] stops it when the last one closes, so backing out of
 * every screen closes the connection like before the sheet existed. A
 * settings change replaces the client through [reconfigure]; every screen
 * observes the new instance through [client] and starts a fresh thread.
 *
 * All state is confined to [scope]: production passes a Main-immediate scope
 * and the unit tests a test dispatcher, so no lock is needed. [currentClient]
 * is the synchronous reader for run admission.
 */
class HaConnection(
    private val store: SecureStore,
    private val transportFactory: () -> HaTransportFactory,
    private val clientInfoProvider: suspend () -> ClientInfo?,
    private val deviceController: DeviceController?,
    private val scope: CoroutineScope,
) {
    private var holders = 0

    @Volatile
    private var current: HaClient? = null
    private var stateJob: Job? = null

    private val _client = MutableStateFlow<HaClient?>(null)
    /** The current client; a new instance means a new connection. */
    val client: StateFlow<HaClient?> = _client.asStateFlow()

    private val _state = MutableStateFlow(AssistState())
    /** State of the current client; DISCONNECTED when there is no client. */
    val state: StateFlow<AssistState> = _state.asStateFlow()

    /** The current client for synchronous run admission, null when there is none. */
    fun currentClient(): HaClient? = current

    /**
     * Token of the run that waits for the connection, or null when no run
     * waits. One slot shared by both screens (spec 06: at most one run waits
     * at a time across the main app and the sheet), so a submission on one
     * screen is refused while the other screen's run waits. Like the rest of
     * the state it is confined to [scope]; the reservation functions are
     * called synchronously from run admission on that same thread.
     */
    private var waitingRunToken: Any? = null

    /** True while any screen's run waits for the connection. */
    fun hasWaitingRun(): Boolean = waitingRunToken != null

    /**
     * Takes the shared waiting slot for [token]. Returns false when another
     * screen's run already waits, so the submission is refused (spec 06).
     */
    fun reserveWaitingRun(token: Any): Boolean {
        if (waitingRunToken != null) return false
        waitingRunToken = token
        return true
    }

    /** Releases the shared waiting slot held by [token]; a no-op otherwise. */
    fun releaseWaitingRun(token: Any) {
        if (waitingRunToken === token) waitingRunToken = null
    }

    /** Opens the connection for one screen; the first screen starts it. */
    fun acquire() {
        scope.launch {
            holders++
            if (current == null) startClient(null)
        }
    }

    /** Closes one screen's hold; the last release stops the connection. */
    fun release() {
        scope.launch {
            holders = (holders - 1).coerceAtLeast(0)
            if (holders == 0) stopClient()
        }
    }

    /** Replaces the client after a settings change. */
    fun reconfigure(config: HaConfig) {
        scope.launch {
            stopClient()
            startClient(config)
        }
    }

    private suspend fun startClient(config: HaConfig?) {
        val cfg = config ?: loadConfig() ?: return
        val c = HaClient(
            cfg,
            transportFactory(),
            scope,
            clientInfo = clientInfoProvider(),
            deviceController = deviceController,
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

    /** The stored profile as a config, null when missing or invalid. */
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

/** The process-wide connection (issue #33): one instance for the whole app. */
object HaConnections {
    private var instance: HaConnection? = null

    @Synchronized
    fun process(context: Context, store: SecureStore): HaConnection {
        return instance ?: HaConnection(
            store = store,
            transportFactory = { OkHttpHaTransportFactory() },
            clientInfoProvider = { loadClientInfo(context, store) },
            deviceController = AndroidDeviceController(context),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        ).also { instance = it }
    }
}

/**
 * The identity this phone registers with the companion integration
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
        platform = "android",
        appVersion = version,
    )
}
