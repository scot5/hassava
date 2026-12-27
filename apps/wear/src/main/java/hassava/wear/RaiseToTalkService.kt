package hassava.wear

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import hassava.core.AssistStatus
import hassava.core.AudioInput
import hassava.core.HaException
import hassava.vad.SileroVadDetector
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * App-side control of raise to talk (issue #49): the stored setting plus
 * starting and stopping [RaiseToTalkService].
 */
class AndroidRaiseToTalkControl(context: Context) : RaiseToTalkControl {

    private val appContext = context.applicationContext
    private val settings = RaiseToTalkSettings(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override val enabled: StateFlow<Boolean> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == RaiseToTalkSettings.KEY_ENABLED) trySend(settings.isEnabled())
        }
        settings.prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(settings.isEnabled())
        awaitClose { settings.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.stateIn(scope, SharingStarted.Eagerly, settings.isEnabled())

    override fun setEnabled(on: Boolean) {
        settings.setEnabled(on)
        val intent = Intent(appContext, RaiseToTalkService::class.java)
        if (on) {
            // Called from the app UI, which is visible: a foreground
            // service may start (spec 01 § Later: raise to talk).
            ContextCompat.startForegroundService(appContext, intent)
        } else {
            appContext.stopService(intent)
        }
    }
}

/**
 * The raise-to-talk foreground service (issue #49). Runs while the feature
 * is on, with the screen off and the app closed (spec 00 A2 to A4: a
 * microphone foreground service records in the background, reopens the
 * microphone after 1, 10 and 60 minutes idle and survives a night).
 *
 * Raise detection uses the wake-up tilt sensor (the hidden
 * TYPE_WRIST_TILT_GESTURE, type 26) with the watch setting Tilt to wake
 * turned OFF — with it on, the low-power chip holds the sensor events back
 * (spec 00 B1). Screen-on events never fire on a raise, so the service
 * lights the screen itself on a raise signal. Accelerometer detection is
 * not used (spec 00 E3: the CPU never slept, about 5.5% an hour).
 *
 * The session logic lives in [RaiseSessionController]; this class is the
 * Android wiring: sensors, wake lock, vibrator, microphone, the shared HA
 * connection and the Assist run.
 */
class RaiseToTalkService : Service(), RaiseSessionActions {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val captureScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var settings: RaiseToTalkSettings
    private lateinit var connection: WearHaConnection
    private lateinit var controller: RaiseSessionController

    private var started = false
    private var sensorManager: SensorManager? = null
    private var tiltListener: SensorEventListener? = null
    private var offBodyListener: SensorEventListener? = null
    private var batteryReceiver: BroadcastReceiver? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var vibrator: Vibrator? = null
    private var detector: SileroVadDetector? = null
    private var modeListener: AudioManager.OnModeChangedListener? = null

    /** Off-body sensor state; true (fail-open) until the sensor says
     * otherwise or when the sensor is absent (spec 00 B6 unverified,
     * issue #50). */
    @Volatile
    private var onWrist = true

    private var currentInput: RaiseAudioInput? = null
    private var runJob: Job? = null
    private val raiseOwner = Any()

    /** Logcat diagnostics for the raise path (device debugging only). */
    private fun log(message: String) {
        Log.d(LOG_TAG, message)
    }

    override fun onCreate() {
        super.onCreate()
        log("service create")
        settings = RaiseToTalkSettings(this)
        connection = WearHaConnections.process(this, WearSecureStore(this))
        vibrator = systemVibrator()
        createNotificationChannel()
        controller = RaiseSessionController(
            gateState = { currentGateState().also { log("gates: $it") } },
            actions = this,
            vadFactory = { RaiseVad(detector()) },
            onStateChange = { state ->
                // Publish the session activity so the app shows Cancel and
                // routes the stop tap while a raise session is active.
                ActiveRaiseSession.setActive(state != RaiseSessionController.State.IDLE)
            },
        )
        ActiveRaiseSession.controller = controller
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        log("startCommand: enabled=${settings.isEnabled()}")
        if (!settings.isEnabled()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!started) {
            started = true
            // The VAD model must load before the first raise; without it
            // the feature cannot tell speech from silence.
            val model = runCatching { SileroVadDetector(this) }.getOrNull()
            if (model == null) {
                log("VAD model failed to load; switching off")
                settings.setEnabled(false)
                stopSelf()
                return START_NOT_STICKY
            }
            detector = model
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
            log("foreground service started")
            registerTiltSensor()
            registerOffBodySensor()
            registerBatteryReceiver()
            registerCallStateListener()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        log("service destroy")
        ActiveRaiseSession.controller = null
        controller.cancelSession()
        tiltListener?.let { sensorManager?.unregisterListener(it) }
        offBodyListener?.let { sensorManager?.unregisterListener(it) }
        batteryReceiver?.let { runCatching { unregisterReceiver(it) } }
        modeListener?.let { listener ->
            if (Build.VERSION.SDK_INT >= 31) {
                getSystemService(AudioManager::class.java)?.removeOnModeChangedListener(listener)
            }
        }
        runJob?.cancel()
        scope.cancel()
        captureScope.cancel()
        detector?.close()
        releaseScreen()
        super.onDestroy()
    }

    // --- Gate state, read live at raise time ---

    private fun currentGateState(): RaiseGateState {
        val (batteryPercent, charging) = batteryState()
        val status = connection.state.value.status
        return RaiseGateState(
            enabled = settings.isEnabled(),
            charging = charging,
            inCall = isInCall(),
            onWrist = onWrist,
            runActive = status == AssistStatus.LISTENING ||
                status == AssistStatus.PROCESSING ||
                status == AssistStatus.SPEAKING,
            micPermissionGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED,
            batteryPercent = batteryPercent,
            batteryCutoffPercent = settings.batteryCutoffPercent(),
        )
    }

    /** Battery level percent (-1 when unknown) and whether charging. */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun batteryState(): Pair<Int, Boolean> {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return -1 to false
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        return percent to (plugged != 0)
    }

    private fun isInCall(): Boolean {
        val mode = getSystemService(AudioManager::class.java)?.mode ?: return false
        return mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION
    }

    /** A call starting mid-session stops the listening (owner decision
     * 2026-12-27, CodeRabbit review PR #56). The mode-change listener
     * needs API 31; below that the in-call gate is only checked at raise
     * time. */
    private fun registerCallStateListener() {
        if (Build.VERSION.SDK_INT < 31) return
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        val listener = AudioManager.OnModeChangedListener {
            log("audio mode changed")
            if (isInCall()) controller.onGateViolated()
        }
        modeListener = listener
        audioManager.addOnModeChangedListener(ContextCompat.getMainExecutor(this), listener)
    }

    // --- Sensors ---

    private fun registerTiltSensor() {
        val sm = getSystemService(SensorManager::class.java) ?: return
        sensorManager = sm
        // Type 26 is the hidden TYPE_WRIST_TILT_GESTURE; the wake-up
        // variant (wakeUp = true) can wake the CPU. With the watch setting
        // Tilt to wake OFF its events reach the app (spec 00 B1).
        val sensor = sm.getDefaultSensor(TILT_SENSOR_TYPE, true)
        if (sensor == null) {
            // No wake-up tilt sensor: raise to talk cannot work here.
            log("no wake-up tilt sensor; switching off")
            settings.setEnabled(false)
            stopSelf()
            return
        }
        log("tilt sensor registered: ${sensor.name}")
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                // Observed on the Pixel Watch 5 (spec 00 B1): values[0] == 1
                // is the raise; any other value is the wrist going down.
                log("tilt event: value=${event.values[0]}")
                if (event.values[0] == 1f) controller.onRaise() else controller.onWristDrop()
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // No-op: accuracy changes need no action for these sensors.
            }
        }
        tiltListener = listener
        sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, 0)
    }

    private fun registerOffBodySensor() {
        val sm = sensorManager ?: return
        // Absent sensor: fail open (onWrist stays true). The value mapping
        // (1.0 on-body, 0.0 off-body) is documented but unverified on this
        // watch — spec 00 B6, tracked in issue #50.
        val sensor = sm.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT) ?: return
        log("off-body sensor registered")
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                onWrist = event.values[0] == 1f
                log("off-body event: onWrist=$onWrist")
                // Off the wrist mid-session: stop listening (owner decision
                // 2026-12-27, CodeRabbit review PR #56). The value mapping
                // is unverified (spec 00 B6, issue #50); an absent sensor
                // fails open and never reports off-wrist.
                if (!onWrist) controller.onGateViolated()
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // No-op: accuracy changes need no action for these sensors.
            }
        }
        offBodyListener = listener
        sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
    }

    private fun registerBatteryReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                log("battery changed")
                // Charging mid-session: stop listening (owner decision
                // 2026-12-27, CodeRabbit review PR #56).
                if (batteryState().second) controller.onGateViolated()
                controller.onBatteryChanged()
            }
        }
        batteryReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    // --- RaiseSessionActions ---

    @Suppress("DEPRECATION")
    override fun lightScreen() {
        log("lightScreen")
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        // Spec 00 B1: with Tilt to wake off the app lights the screen
        // itself; this wake lock worked 5 of 5 raises, 0.11 to 0.17 s after
        // the signal. Held until releaseScreen at the end of the session;
        // the timeout is a backstop only — a session is bounded by the
        // connect and session timeouts in startRun, far below this.
        wakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "hassava:raise",
        ).also { it.acquire(WAKELOCK_TIMEOUT_MS) }
    }

    override fun releaseScreen() {
        log("releaseScreen")
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun vibrate() {
        log("vibrate (speech started)")
        vibrator?.vibrate(
            VibrationEffect.createOneShot(VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE),
        )
    }

    override fun openMic(onChunk: (ByteArray) -> Unit): AudioInput {
        log("openMic")
        val input = RaiseAudioInput(
            WearAudioInput(this),
            captureScope,
            onChunk,
            onError = { e ->
                log("capture failed: ${e.javaClass.simpleName}: ${e.message}")
                controller.onMicError()
            },
        )
        input.open()
        currentInput = input
        return input
    }

    override fun closeMic(input: AudioInput) {
        log("closeMic")
        input.stop()
        if (currentInput === input) currentInput = null
    }

    override fun acquireConnection() {
        log("acquireConnection")
        connection.acquire()
    }

    override fun releaseConnection() {
        log("releaseConnection")
        connection.release()
    }

    override fun startRun(input: AudioInput, onFinished: () -> Unit) {
        log("startRun: waiting for client")
        runJob?.cancel()
        runJob = scope.launch {
            try {
                // Connect on raise (owner decision 2026-12-27): wait for the
                // shared connection's client. Without a valid profile it
                // never appears and the session ends; the audio captured so
                // far stays buffered in the input.
                val client = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                    connection.client.first { it != null }
                }
                if (client == null) {
                    log("startRun: no client within timeout")
                    return@launch
                }
                log("startRun: client ready, running")
                // A session bounded in time: an unreachable HA must not
                // keep the raise session open forever.
                try {
                    withTimeoutOrNull(SESSION_TIMEOUT_MS) {
                        client.runVoice(input, WearAudioOutput(), owner = raiseOwner).collect { }
                    }
                } catch (e: HaException) {
                    // A rejected token (LoginExpired) throws from
                    // awaitConnected before the run's own error handling;
                    // end the session instead of crashing the process
                    // (CodeRabbit review, PR #56). CancellationException is
                    // not an HaException, so cancellation still propagates.
                    log("startRun: run failed: ${e.error}")
                }
                log("startRun: run collection ended")
                client.cancelActiveRun(raiseOwner)
            } finally {
                onFinished()
            }
        }
    }

    override fun cancelRun() {
        log("cancelRun")
        runJob?.cancel()
        runJob = null
        connection.currentClient()?.cancelActiveRun(raiseOwner)
    }

    override fun switchItselfOff() {
        log("switchItselfOff (battery cutoff)")
        settings.setEnabled(false)
        stopSelf()
    }

    // --- Notification and vibrator wiring ---

    private fun detector(): SileroVadDetector =
        detector ?: SileroVadDetector(this).also { detector = it }

    private fun systemVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Vibrator::class.java)
        }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Raise to talk",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("hassava")
            .setContentText("Raise to talk is on — raise your wrist and speak")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
    }

    private companion object {
        /** Logcat tag for the raise-path diagnostics. */
        const val LOG_TAG = "hassava-raise"
        /** The hidden TYPE_WRIST_TILT_GESTURE (spec 00 B1). */
        const val TILT_SENSOR_TYPE = 26
        const val NOTIFICATION_ID = 49
        const val CHANNEL_ID = "raise_to_talk"
        const val VIBRATE_MS = 60L
        val CONNECT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(15)
        val SESSION_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(2)
        val WAKELOCK_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(5)
    }
}
