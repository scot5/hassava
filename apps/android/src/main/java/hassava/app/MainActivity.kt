package hassava.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Single-activity entry point of the bare voice-loop app (milestone 2). */
class MainActivity : ComponentActivity() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var viewModel: AppViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel = AppViewModel(applicationContext, appScope)
        setContent {
            HassavaTheme {
                App(viewModel)
            }
        }
    }

    override fun onDestroy() {
        viewModel.close()
        appScope.cancel()
        super.onDestroy()
    }
}
