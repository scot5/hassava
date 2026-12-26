package hassava.app

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatThreadTest {

    @Test
    fun appendPendingUserMessage_addsPendingBubbleWithId() = runTest {
        val thread = ChatThread()
        val id = thread.appendPendingUserMessage("hello", typed = false)
        thread.appendPendingUserMessage("typed message", typed = true)

        val items = thread.items.value
        assertEquals(2, items.size)
        assertEquals(ThreadItem.UserMessage(id, "hello", typed = false, pending = true), items[0])
        assertEquals(
            ThreadItem.UserMessage(id + 1, "typed message", typed = true, pending = true),
            items[1],
        )
    }

    @Test
    fun setUserMessageText_fillsPlaceholderInPlace() = runTest {
        val thread = ChatThread()
        val id = thread.appendPendingUserMessage("", typed = false)

        thread.setUserMessageText(id, "turn on the light")

        assertEquals(
            ThreadItem.UserMessage(id, "turn on the light", typed = false, pending = true),
            thread.items.value[0],
        )
    }

    @Test
    fun markUserMessageSent_setsSentFlag() = runTest {
        val thread = ChatThread()
        val id = thread.appendPendingUserMessage("hello", typed = true)

        thread.markUserMessageSent(id)

        assertEquals(
            ThreadItem.UserMessage(id, "hello", typed = true, pending = true, sent = true),
            thread.items.value[0],
        )
    }

    @Test
    fun markUserMessageSent_ignoresUnknownId() = runTest {
        val thread = ChatThread()
        thread.appendPendingUserMessage("hello", typed = true)

        thread.markUserMessageSent(999)

        assertEquals(
            ThreadItem.UserMessage(0, "hello", typed = true, pending = true, sent = false),
            thread.items.value[0],
        )
    }

    @Test
    fun finishUserMessage_dropsPendingButKeepsMessage() = runTest {
        val thread = ChatThread()
        val id = thread.appendPendingUserMessage("hello", typed = true)

        thread.finishUserMessage(id)

        assertEquals(
            ThreadItem.UserMessage(id, "hello", typed = true, pending = false),
            thread.items.value[0],
        )
    }

    @Test
    fun finishUserMessage_removesPlaceholderThatNeverGotATranscript() = runTest {
        val thread = ChatThread()
        val id = thread.appendPendingUserMessage("", typed = false)

        thread.finishUserMessage(id)

        assertTrue(thread.items.value.isEmpty())
    }

    @Test
    fun removeUserMessage_removesBubble() = runTest {
        val thread = ChatThread()
        val first = thread.appendPendingUserMessage("first", typed = true)
        thread.appendPendingUserMessage("second", typed = true)

        thread.removeUserMessage(first)

        val items = thread.items.value
        assertEquals(1, items.size)
        assertEquals("second", (items[0] as ThreadItem.UserMessage).text)
    }

    @Test
    fun appendReply_addsToThreadAndRecordsConversationId() = runTest {
        val thread = ChatThread()
        thread.appendPendingUserMessage("what time is it", typed = true)
        val replyId = thread.appendReply("It is noon", conversationId = "conv-123")

        val items = thread.items.value
        assertEquals(2, items.size)
        assertEquals(ThreadItem.AssistantReply(replyId, "It is noon"), items[1])
        assertEquals("conv-123", thread.conversationId)
    }

    @Test
    fun appendPendingReply_showsLoadingIndicator() = runTest {
        val thread = ChatThread()
        val id = thread.appendPendingReply()

        assertEquals(
            ThreadItem.AssistantReply(id, "", pending = true),
            thread.items.value[0],
        )
    }

    @Test
    fun setReplyText_fillsPendingReplyAndClearsPending() = runTest {
        val thread = ChatThread()
        val id = thread.appendPendingReply()

        thread.setReplyText(id, "The light is on", conversationId = "conv-1")

        assertEquals(
            ThreadItem.AssistantReply(id, "The light is on", pending = false),
            thread.items.value[0],
        )
        assertEquals("conv-1", thread.conversationId)
    }

    @Test
    fun removePendingReply_removesOnlyWhilePending() = runTest {
        val thread = ChatThread()
        val pendingId = thread.appendPendingReply()
        val filledId = thread.appendPendingReply()
        thread.setReplyText(filledId, "Hello", conversationId = "conv-1")

        // Removing the pending reply works.
        thread.removePendingReply(pendingId)
        assertEquals(1, thread.items.value.size)

        // Removing the filled reply is a no-op: it has its text.
        thread.removePendingReply(filledId)
        assertEquals(1, thread.items.value.size)
        assertEquals(
            ThreadItem.AssistantReply(filledId, "Hello", pending = false),
            thread.items.value[0],
        )
    }

    @Test
    fun setReplyPlaying_marksOnlyTheTargetReply() = runTest {
        val thread = ChatThread()
        val firstId = thread.appendReply("first reply", conversationId = "conv-1")
        val secondId = thread.appendReply("second reply", conversationId = "conv-1")

        thread.setReplyPlaying(secondId, true)
        assertEquals(
            listOf(
                ThreadItem.AssistantReply(firstId, "first reply"),
                ThreadItem.AssistantReply(secondId, "second reply", playing = true),
            ),
            thread.items.value,
        )

        // Marking the first reply clears the second.
        thread.setReplyPlaying(firstId, true)
        assertEquals(
            listOf(
                ThreadItem.AssistantReply(firstId, "first reply", playing = true),
                ThreadItem.AssistantReply(secondId, "second reply"),
            ),
            thread.items.value,
        )

        // A null id clears all.
        thread.setReplyPlaying(null, false)
        assertEquals(
            listOf(
                ThreadItem.AssistantReply(firstId, "first reply"),
                ThreadItem.AssistantReply(secondId, "second reply"),
            ),
            thread.items.value,
        )
    }

    @Test
    fun appendError_addsToThread() = runTest {
        val thread = ChatThread()
        val id = thread.appendError("Pipeline failure")

        val items = thread.items.value
        assertEquals(1, items.size)
        assertTrue(items[0] is ThreadItem.ErrorMessage)
        assertEquals("Pipeline failure", (items[0] as ThreadItem.ErrorMessage).text)
        assertEquals(id, (items[0] as ThreadItem.ErrorMessage).id)
    }

    @Test
    fun removeError_removesOnlyTheTargetError() = runTest {
        val thread = ChatThread()
        val first = thread.appendError("First error")
        thread.appendError("Second error")

        thread.removeError(first)

        val items = thread.items.value
        assertEquals(1, items.size)
        assertEquals("Second error", (items[0] as ThreadItem.ErrorMessage).text)
    }

    @Test
    fun removeError_ignoresUnknownId() = runTest {
        val thread = ChatThread()
        thread.appendError("Error")

        thread.removeError(999)

        assertEquals(1, thread.items.value.size)
    }

    @Test
    fun clear_emptiesThreadAndResetsConversationId() = runTest {
        val thread = ChatThread()
        thread.appendPendingUserMessage("hello", typed = true)
        thread.appendReply("hi", conversationId = "conv-1")

        thread.clear()

        assertEquals(emptyList(), thread.items.value)
        assertNull(thread.conversationId)
    }
}
