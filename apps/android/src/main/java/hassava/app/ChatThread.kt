package hassava.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One item in the chat thread (spec 06). Cards join this list in milestone 5. */
sealed interface ThreadItem {
    /** The user's message: a spoken transcript or typed text. */
    data class UserMessage(val text: String, val typed: Boolean) : ThreadItem

    /** The assistant's spoken reply, also shown as text. */
    data class AssistantReply(val text: String) : ThreadItem

    /** A failure surfaced in the thread (spec 06: errors appear in the thread). */
    data class ErrorMessage(val text: String) : ThreadItem
}

/**
 * The session-only chat thread (spec 06): one continuous list of messages and
 * replies, held in memory and deleted when the app closes. Follow-up questions
 * keep the HA conversation id until [clear] resets it.
 *
 * Pure Kotlin, no Android dependencies, so the thread state is unit-testable
 * on the JVM (apps/android/src/test).
 */
class ChatThread {
    private val _items = MutableStateFlow<List<ThreadItem>>(emptyList())
    val items: StateFlow<List<ThreadItem>> = _items.asStateFlow()

    /** The HA conversation id of the current thread, null after [clear]. */
    var conversationId: String? = null
        private set

    fun appendUserMessage(text: String, typed: Boolean) {
        _items.update { it + ThreadItem.UserMessage(text, typed) }
    }

    /** Appends the assistant's reply and records the conversation id for follow-ups. */
    fun appendReply(text: String, conversationId: String) {
        this.conversationId = conversationId
        _items.update { it + ThreadItem.AssistantReply(text) }
    }

    fun appendError(text: String) {
        _items.update { it + ThreadItem.ErrorMessage(text) }
    }

    /** Records the conversation id from run-start, before the first reply. */
    fun setConversationId(id: String) {
        conversationId = id
    }

    /** Empties the thread and resets the conversation id (spec 06 clear action). */
    fun clear() {
        _items.value = emptyList()
        conversationId = null
    }
}
