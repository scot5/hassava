package hassava.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import hassava.core.OkHttpHaTransportFactory

/** Single-activity entry point of the chat app (spec 06). */
class MainActivity : ComponentActivity() {

    // by viewModels() retains the ViewModel across rotation: the thread, the
    // connection and the conversation all survive configuration changes
    // (spec 06, shares the fix with issue #6). Process death still clears
    // the thread — session-only means session-only.
    private val viewModel: AppViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return AppViewModel(
                    applicationContext,
                    AndroidSecureStore(applicationContext),
                ) { OkHttpHaTransportFactory() } as T
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            HassavaTheme {
                App(viewModel)
            }
        }
    }
}
