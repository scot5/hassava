package hassava.app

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
 * The assistant sheet session (issue #33, spec 06 § Assistant sheet). The
 * system shows this window when the user invokes hassava as the device
 * assistant (Settings → Default apps → Device assistance app). The window
 * stays fullscreen and transparent; [onComputeInsets] makes only the bottom
 * sheet area touchable, so the current app stays visible and usable above
 * the sheet.
 *
 * The session hosts its own [AssistantViewModel], whose thread is separate
 * from the main app's thread; both run through the shared [HaConnection].
 * Hiding the sheet (Back, Home) counts as closing (spec 06, owner decision
 * 2026-12-25): the session retracts its own run, deletes its thread and
 * releases its hold on the shared connection, so a hidden session never
 * dispatches a command.
 */
class AssistantSession(context: Context) : VoiceInteractionSession(context) {

    private val owner = SessionOwner()
    private var viewModel: AssistantViewModel? = null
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
                AssistantViewModel.create(context.applicationContext) as T
        })[AssistantViewModel::class.java]
        styleWindow()
    }

    override fun onPrepareShow(args: Bundle?, source: Int) {
        super.onPrepareShow(args, source)
        // The window exists for sure by now; styling is idempotent.
        styleWindow()
    }

    /** Transparent window without dim: the sheet floats over the current
     * app instead of covering it (issue #33). */
    private fun styleWindow() {
        window?.window?.apply {
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
    }

    override fun onCreateContentView(): View {
        val vm = viewModel ?: error("onCreateContentView before onCreate")
        return ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setContent {
                HassavaTheme {
                    AssistantSheet(
                        viewModel = vm,
                        onOpenMainApp = { openMainApp() },
                        onDismiss = { finish() },
                    )
                }
            }
        }
    }

    override fun onShow(args: Bundle?, source: Int) {
        super.onShow(args, source)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_START)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        // Microphone access while the sheet floats over another app
        // (spec 06 § Assistant sheet): a while-in-use grant is rejected
        // there, so the session service promotes itself to a microphone
        // foreground service for as long as the sheet is visible. Requested
        // before the invocation starts the run, so the capability exists
        // before recording begins (CodeRabbit review of PR #44); a refusal
        // is still only logged — the sheet keeps working with the
        // while-in-use limits (deliberate, spec 06).
        setMicForeground(true)
        // Re-showing after a hide holds the connection again (spec 06:
        // hiding counts as closing) and starts listening right away
        // (issue #35: the gesture invocation begins a voice run).
        viewModel?.onInvocation()
    }

    override fun onHide() {
        owner.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        // Hiding counts as closing (spec 06, owner decision 2026-12-25):
        // retract this session's run, delete its thread and release its
        // hold on the shared connection.
        viewModel?.onHidden()
        setMicForeground(false)
        super.onHide()
    }

    override fun onDestroy() {
        // Only when onCreate ran: a session destroyed before attachment is
        // still INITIALIZED, and LifecycleRegistry rejects ON_DESTROY from
        // there. Store cleanup and the superclass call always run.
        if (created) {
            owner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        // Clears the ViewModel, which retracts the session's own run and
        // releases its hold on the shared connection (issue #33).
        owner.viewModelStore.clear()
        setMicForeground(false)
        super.onDestroy()
    }

    /**
     * Promotes the session service to a microphone foreground service while
     * the sheet is shown, and drops the promotion when it hides (spec 06 §
     * Assistant sheet). The session context is the [HassavaSessionService]
     * that created this session.
     */
    private fun setMicForeground(shown: Boolean) {
        val service = context as? HassavaSessionService ?: return
        if (shown) service.showMicForeground() else service.hideMicForeground()
    }

    override fun onComputeInsets(outInsets: Insets?) {
        super.onComputeInsets(outInsets)
        outInsets?.apply {
            // Only the bottom sheet area is touchable; touches above it pass
            // through to the current app (issue #33).
            val height = context.resources.displayMetrics.heightPixels
            contentInsets.set(0, (height * (1f - ASSISTANT_SHEET_FRACTION)).toInt(), 0, 0)
            touchableInsets = Insets.TOUCHABLE_INSETS_CONTENT
        }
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
