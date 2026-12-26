package hassava.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One item in the chat thread (spec 06). Cards join this list in milestone 5. */
sealed interface ThreadItem {
    /**
     * The user's message: a spoken transcript or typed text. While [pending]
     * is true the run behind it is still active: the bubble shows a cancel
     * button, and cancelling removes the bubble from the thread (issue #30).
     * [text] is empty while a voice placeholder waits for its transcript;
     * the placeholder is filled in place. While [pending] is true and [sent]
     * is false the bubble shows the busy animation: the message is still
     * being recorded or transmitted. [sent] becomes true once the message
     * has been successfully sent — the transcript arrived (voice) or HA
     * accepted the run (typed) — and the busy animation stops, while the
     * cancel button stays until the run ends (issue #38 follow-up).
     */
    data class UserMessage(
        val id: Long,
        val text: String,
        val typed: Boolean,
        val pending: Boolean = false,
        val sent: Boolean = false,
    ) : ThreadItem

    /**
     * The assistant's spoken reply, also shown as text. While [pending] is
     * true the reply has not arrived yet: the bubble shows the busy
     * animation as a loading indicator (issue #38 follow-up). While [playing]
     * is true the reply is being spoken and the bubble offers a stop button
     * (spec 01: cancel works from every active state). [id] ties the reply
     * to its run, so only the active run's reply ever shows the stop button
     * (issue #30).
     */
    data class AssistantReply(
        val id: Long,
        val text: String,
        val playing: Boolean = false,
        val pending: Boolean = false,
    ) : ThreadItem

    /**
     * An error surfaced in the thread. [id] allows targeted removal, for
     * example the auto-dismiss of a transient "No speech detected" error
     * (issue #38).
     */
    data class ErrorMessage(val id: Long, val text: String) : ThreadItem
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

    private var nextId = 0L

    /**
     * Appends the pending bubble of a new run and returns its id. The bubble
     * shows the busy animation and a cancel button until [finishUserMessage]
     * or [removeUserMessage] (issue #30).
     */
    fun appendPendingUserMessage(text: String, typed: Boolean): Long {
        val id = nextId++
        _items.update { it + ThreadItem.UserMessage(id, text, typed, pending = true) }
        return id
    }

    /** Fills in the transcript of a pending voice bubble, in place (issue #30). */
    fun setUserMessageText(id: Long, text: String) {
        _items.update { items ->
            items.map { item ->
                if (item is ThreadItem.UserMessage && item.id == id) item.copy(text = text) else item
            }
        }
    }

    /**
     * Marks the message behind [id] as sent: the busy animation stops (the
     * message has been transmitted), while the cancel button stays until
     * the run ends (issue #38 follow-up). For voice this is called when the
     * transcript arrives; for typed when HA accepts the run.
     */
    fun markUserMessageSent(id: Long) {
        _items.update { items ->
            items.map { item ->
                if (item is ThreadItem.UserMessage && item.id == id) item.copy(sent = true) else item
            }
        }
    }

    /** Ends a run's bubble: the cancel button goes away, the message stays.
 * A voice placeholder that never received a transcript has nothing to
 * show and is removed instead (issue #30). */
    fun finishUserMessage(id: Long) {
        _items.update { items ->
            items.mapNotNull { item ->
                if (item is ThreadItem.UserMessage && item.id == id) {
                    if (item.text.isEmpty()) null else item.copy(pending = false)
                } else {
                    item
                }
            }
        }
    }

    /** Removes a bubble: a cancelled run's message disappears (issue #30). */
    fun removeUserMessage(id: Long) {
        _items.update { items -> items.filterNot { it is ThreadItem.UserMessage && it.id == id } }
    }

    /** Appends the assistant's reply, records the conversation id for
     * follow-ups, and returns the reply's id (issue #30). */
    fun appendReply(text: String, conversationId: String): Long {
        this.conversationId = conversationId
        val id = nextId++
        _items.update { it + ThreadItem.AssistantReply(id, text) }
        return id
    }

    /**
     * Appends a pending assistant reply: a loading indicator shown while
     * the assistant is processing, before the reply text arrives (issue #38
     * follow-up). Returns the reply's id; [setReplyText] fills it in.
     */
    fun appendPendingReply(): Long {
        val id = nextId++
        _items.update { it + ThreadItem.AssistantReply(id, "", pending = true) }
        return id
    }

    /**
     * Fills in the text of a pending assistant reply and clears its pending
     * flag: the loading indicator stops and the reply text shows (issue #38
     * follow-up). Records the conversation id for follow-ups.
     */
    fun setReplyText(id: Long, text: String, conversationId: String) {
        this.conversationId = conversationId
        _items.update { items ->
            items.map { item ->
                if (item is ThreadItem.AssistantReply && item.id == id) {
                    item.copy(text = text, pending = false)
                } else {
                    item
                }
            }
        }
    }

    /**
     * Removes the reply behind [id]: a pending reply that never received
     * its text is removed when the run ends without one (issue #38
     * follow-up), like an empty voice placeholder.
     */
    fun removeReply(id: Long) {
        _items.update { items -> items.filterNot { it is ThreadItem.AssistantReply && it.id == id } }
    }

    /**
     * Removes the reply behind [id] only while it is still pending (no text
     * yet): a run that ends without delivering its reply leaves no empty
     * loading bubble behind (issue #38 follow-up). A reply that already has
     * its text is kept.
     */
    fun removePendingReply(id: Long) {
        _items.update { items ->
            items.filterNot {
                it is ThreadItem.AssistantReply && it.id == id && it.pending
            }
        }
    }

    /**
     * Marks the reply behind [id] as playing or not, for the stop button
     * (spec 01). Every other reply is cleared, so only the active run's
     * reply ever shows the stop button — an old reply cannot offer a
     * control that cancels a newer run (issue #30). A null [id] clears all.
     */
    fun setReplyPlaying(id: Long?, playing: Boolean) {
        _items.update { items ->
            items.map { item ->
                if (item is ThreadItem.AssistantReply) {
                    item.copy(playing = playing && item.id == id)
                } else {
                    item
                }
            }
        }
    }

    /** Appends an error bubble and returns its id, for targeted removal. */
    fun appendError(text: String): Long {
        val id = nextId++
        _items.update { it + ThreadItem.ErrorMessage(id, text) }
        return id
    }

    /** Removes the error bubble behind [id] (issue #38: auto-dismiss). */
    fun removeError(id: Long) {
        _items.update { items -> items.filterNot { it is ThreadItem.ErrorMessage && it.id == id } }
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
