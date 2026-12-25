package hassava.cli

import hassava.core.AssistStatus
import hassava.core.HaClient
import hassava.core.HaConfig
import hassava.core.HaError
import hassava.core.HaException
import hassava.core.KtorHaTransportFactory
import hassava.core.PipelineEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.system.exitProcess

/**
 * Milestone 1 test client: connects to HA, sends typed text, prints the reply.
 *
 * Reads HASSAVA_HA_URL (for example http://homeassistant.local:8123) and
 * HASSAVA_HA_TOKEN (a long-lived access token from the HA profile) from the
 * environment, so no token ever lands in a file or a log.
 */
fun main() = runBlocking {
    val url = System.getenv("HASSAVA_HA_URL")
    val token = System.getenv("HASSAVA_HA_TOKEN")
    if (url.isNullOrBlank() || token.isNullOrBlank()) {
        System.err.println(
            "Set HASSAVA_HA_URL (for example http://homeassistant.local:8123) and\n" +
                "HASSAVA_HA_TOKEN (a long-lived access token from your HA profile), then run again.",
        )
        exitProcess(1)
    }
    val config = try {
        HaConfig(url, token)
    } catch (e: IllegalArgumentException) {
        System.err.println(e.message)
        exitProcess(1)
    }
    config.insecureWarning?.let { println("Warning: $it") }

    val client = HaClient(config, KtorHaTransportFactory(), this)
    val stateJob = launch {
        client.state.collect { state ->
            val error = state.error?.let { " error=[$it]" } ?: ""
            println("[${state.status}$error]")
        }
    }
    client.start()
    println("Connecting to ${config.webSocketUrl} (retries with backoff until HA answers)...")

    val ready = client.state.first { it.status == AssistStatus.IDLE || it.error is HaError.LoginExpired }
    if (ready.error is HaError.LoginExpired) {
        System.err.println("Login failed: ${(ready.error as HaError.LoginExpired).message}")
        exitProcess(1)
    }

    println("Type a message and press Enter. :cancel cancels the running command, :quit exits.")
    println("Follow-up questions keep the conversation context.")
    var conversationId: String? = null
    var running = true
    while (running) {
        val line = withContext(Dispatchers.IO) {
            print("You: ")
            System.out.flush()
            readLine()
        } ?: break
        when {
            line.isBlank() -> Unit
            line.trim() == ":quit" -> running = false
            line.trim() == ":cancel" -> client.cancelActiveRun()
            else -> {
                try {
                    client.runTyped(line, conversationId).collect { event ->
                        when (event) {
                            is PipelineEvent.ReplyReceived -> {
                                conversationId = event.conversationId
                                println("HA: ${event.text}")
                            }
                            is PipelineEvent.Failed ->
                                System.err.println("Pipeline error [${event.code}]: ${event.message}")
                            is PipelineEvent.ConnectionLost ->
                                System.err.println("Connection lost; the client reconnects by itself.")
                            else -> Unit
                        }
                    }
                } catch (e: HaException) {
                    System.err.println("Error: ${e.error}")
                }
            }
        }
    }
    client.stop()
    stateJob.cancel()
}
