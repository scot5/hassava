package hassava.cli

import hassava.core.AssistStatus
import hassava.core.HaClient
import hassava.core.HaConfig
import hassava.core.HaError
import hassava.core.HaException
import hassava.core.KtorHaTransportFactory
import hassava.core.PipelineEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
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
    val config = readConfig() ?: exitProcess(1)
    config.insecureWarning?.let { println("Warning: $it") }

    val client = HaClient(config, KtorHaTransportFactory(), this)
    val stateJob = launch { printStates(client) }
    client.start()
    println("Connecting to ${config.webSocketUrl} (retries with backoff until HA answers)...")
    if (!awaitReady(client)) exitProcess(1)

    printInstructions()
    runRepl(client)
    client.stop()
    stateJob.cancel()
}

/** Reads and validates the HA connection settings from the environment. */
private fun readConfig(): HaConfig? {
    val url = System.getenv("HASSAVA_HA_URL")
    val token = System.getenv("HASSAVA_HA_TOKEN")
    if (url.isNullOrBlank() || token.isNullOrBlank()) {
        System.err.println(
            "Set HASSAVA_HA_URL (for example http://homeassistant.local:8123) and\n" +
                "HASSAVA_HA_TOKEN (a long-lived access token from your HA profile), then run again.",
        )
        return null
    }
    return try {
        HaConfig(url, token)
    } catch (e: IllegalArgumentException) {
        System.err.println(e.message)
        null
    }
}

private suspend fun CoroutineScope.printStates(client: HaClient) {
    client.state.collect { state ->
        val error = state.error?.let { " error=[$it]" } ?: ""
        println("[${state.status}$error]")
    }
}

/** Waits for the first connection; returns false when the login was rejected. */
private suspend fun awaitReady(client: HaClient): Boolean {
    val ready = client.state.first { it.status == AssistStatus.IDLE || it.error is HaError.LoginExpired }
    val error = ready.error
    if (error is HaError.LoginExpired) {
        System.err.println("Login failed: ${error.message}")
        return false
    }
    return true
}

private fun printInstructions() {
    println("Type a message and press Enter. :cancel cancels the running command, :quit exits.")
    println("Follow-up questions keep the conversation context.")
}

private suspend fun CoroutineScope.runRepl(client: HaClient) {
    var conversationId: String? = null
    var activeQuestion: Job? = null
    var running = true
    while (running) {
        val line = prompt() ?: break
        when {
            line.isBlank() -> Unit
            line.trim() == ":quit" -> running = false
            line.trim() == ":cancel" -> client.cancelActiveRun()
            activeQuestion?.isActive == true ->
                println("HA is still working on the previous question; wait for the reply or type :cancel.")
            else -> {
                // Run the question in a child job so the input loop keeps
                // reading (:cancel and :quit stay reachable during a run).
                val question = line
                val previousConversation = conversationId
                activeQuestion = launch {
                    conversationId = ask(client, question, previousConversation)
                }
            }
        }
    }
    // :quit or end of input: cancel the active question before the client stops.
    activeQuestion?.cancelAndJoin()
}

/** Prints the prompt and reads one line; null on end of input. */
private suspend fun prompt(): String? = withContext(Dispatchers.IO) {
    print("You: ")
    System.out.flush()
    readlnOrNull()
}

/** Sends one line and prints the reply; returns the conversation id for follow-ups. */
private suspend fun ask(client: HaClient, line: String, conversationId: String?): String? {
    var conversation = conversationId
    try {
        client.runTyped(line, conversation).collect { event ->
            when (event) {
                is PipelineEvent.ReplyReceived -> {
                    conversation = event.conversationId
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
    return conversation
}
