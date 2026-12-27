package hassava.wear

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.platform.ComposeView
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/**
 * The watch assistant session (issue #48). The system shows this window when
 * the user invokes hassava as the device assistant (long-press of the hardware
 * button, once D5/D6 confirm the mechanism on the real watch). The window is
 * full-screen — no bottom-sheet metaphor on Wear OS — and starts listening
 * immediately on invocation.
 *
 * The session hosts its own [WearAssistantViewModel], separate from the main
 * screen's [WearViewModel]; both run through the shared [WearHaConnection].
 * Hiding the session counts as closing: the session retracts its own run and
 * releases its hold on the shared connection, so a hidden session never
 * dispatches a command.
 *
 * Mirrors [hassava.app.AssistantSession] on the phone (issue #33), without the
 * partial-bottom-sheet window styling: the watch session is full-screen.
 */
class WearAssistantSession(context: Context) : VoiceInteractionSession(context) {

    private val owner = SessionOwner()
    private var viewModel: WearAssistantViewModel? = null
    /** True once [onCreate] ran; without it [onDestroy] must not send
     * ON_DESTROY (the lifecycle is still INITIALIZED and rejects the
     * transition). */
    private var created = false

    override fun onCreate() {
        super.onCreate()
        owner.attach()
        created = true
        viewModel = ViewModelProvider(owner, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                WearAssistantViewModel.create(context.applicationContext) as T
        })[WearAssistantViewModel::class.java]
        styleWindow()
    }

    override fun onPrepareShow(args: Bundle?, source: Int) {
        super.onPrepareShow(args, source)
        styleWindow()
    }

    /** Full-screen window without dim (issue #48: no bottom sheet on Wear OS). */
    private fun styleWindow() {
        window?.window?.apply {
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
        }
    }

    override fun onCreateContentView(): View {
        val vm = viewModel ?: error("onCreateContentView before onCreate")
        return ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setContent {
                WearAssistantApp(
                    viewModel = vm,
                    onOpenMainApp = { openMainApp() },
                    onDismiss = { finish() },
                )
            }
        }
    }

    override fun onShow(args: Bundle?, source: Int) {
        super.onShow(args, source)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_START)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        // Microphone access while the session is shown: the service promotes
        // itself to a microphone foreground service (mirrors the phone,
        // spec 06 § Assistant sheet). Requested before the invocation starts
        // the run, so the capability exists before recording begins.
        setMicForeground(true)
        // Start listening right away (issue #48, like the phone since #35).
        viewModel?.onInvocation()
    }

    override fun onHide() {
        owner.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        // Hiding counts as closing: retract this session's run and release
        // its hold on the shared connection.
        viewModel?.onHidden()
        setMicForeground(false)
        super.onHide()
    }

    override fun onDestroy() {
        if (created) {
            owner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        owner.viewModelStore.clear()
        setMicForeground(false)
        super.onDestroy()
    }

    /**
     * Promotes the session service to a microphone foreground service while
     * the session is shown, and drops the promotion when it hides. The session
     * context is the [WearAssistantSessionService] that created this session.
     */
    private fun setMicForeground(shown: Boolean) {
        val service = context as? WearAssistantSessionService ?: return
        if (shown) service.showMicForeground() else service.hideMicForeground()
    }

    /**
     * Opens the main app (settings, microphone permission) and ends the
     * session. The activity start goes out while the session is still active.
     */
    private fun openMainApp() {
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        finish()
    }
}

/**
 * Lifecycle, saved state and ViewModel store for the session's Compose view.
 * A VoiceInteractionSession is not an activity, so it brings its own owners;
 * the lifecycle follows the session callbacks and the ViewModel store is
 * cleared when the session is destroyed.
 */
private class SessionOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry
    override val viewModelStore: ViewModelStore = ViewModelStore()

    fun attach() {
        savedStateRegistryController.performAttach()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    fun handleLifecycleEvent(event: Lifecycle.Event) {
        lifecycleRegistry.handleLifecycleEvent(event)
    }
}
