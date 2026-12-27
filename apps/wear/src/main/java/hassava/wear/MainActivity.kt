package hassava.wear

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider

/** Single-activity entry point of the watch app (issue #46). */
class MainActivity : ComponentActivity() {

    private val viewModel: WearViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return WearViewModel.create(applicationContext) as T
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WearApp(viewModel)
        }
        // Handle the launch intent only on fresh creation: after a
        // configuration change getIntent() still returns the consumed
        // ASSIST intent, and replaying it would start another voice run
        // without a new invocation (CodeRabbit review, PR #52). Fresh
        // ASSIST events keep arriving through onNewIntent.
        if (savedInstanceState == null) {
            handleAssistIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAssistIntent(intent)
    }

    /**
     * Device assistant invocation (issue #48): when the system launches the
     * app through the ASSIST intent (long-press of the hardware button, once
     * the user picks hassava as the device assistant), start listening
     * immediately instead of waiting for the hold-to-talk button.
     */
    private fun handleAssistIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_ASSIST) {
            viewModel.onAssistantInvocation()
        }
    }

    // The connection is bound to screen visibility, not to the ViewModel
    // lifetime (spec 01 § Connection: connect on demand while the app is
    // visible; CodeRabbit review, PR #51).
    override fun onStart() {
        super.onStart()
        viewModel.onScreenStart()
    }

    override fun onStop() {
        viewModel.onScreenStop()
        super.onStop()
    }
}
