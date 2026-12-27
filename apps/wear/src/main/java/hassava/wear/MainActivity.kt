package hassava.wear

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
