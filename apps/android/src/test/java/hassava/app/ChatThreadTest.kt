package hassava.app

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatThreadTest {

    @Test
    fun appendUserMessage_addsToThread() = runTest {
        val thread = ChatThread()
        thread.appendUserMessage("hello", typed = false)
        thread.appendUserMessage("typed message", typed = true)

        val items = thread.items.value
        assertEquals(2, items.size)
        assertEquals(ThreadItem.UserMessage("hello", typed = false), items[0])
        assertEquals(ThreadItem.UserMessage("typed message", typed = true), items[1])
    }

    @Test
    fun appendReply_addsToThreadAndRecordsConversationId() = runTest {
        val thread = ChatThread()
        thread.appendUserMessage("what time is it", typed = true)
        thread.appendReply("It is noon", conversationId = "conv-123")

        val items = thread.items.value
        assertEquals(2, items.size)
        assertEquals(ThreadItem.AssistantReply("It is noon"), items[1])
        assertEquals("conv-123", thread.conversationId)
    }

    @Test
    fun appendError_addsToThread() = runTest {
        val thread = ChatThread()
        thread.appendError("Pipeline failure")

        val items = thread.items.value
        assertEquals(1, items.size)
        assertEquals(ThreadItem.ErrorMessage("Pipeline failure"), items[0])
    }

    @Test
    fun setConversationId_recordsIdBeforeFirstReply() = runTest {
        val thread = ChatThread()
        thread.setConversationId("conv-abc")
        assertEquals("conv-abc", thread.conversationId)
        assertTrue(thread.items.value.isEmpty())
    }

    @Test
    fun clear_emptiesThreadAndResetsConversationId() = runTest {
        val thread = ChatThread()
        thread.appendUserMessage("hello", typed = true)
        thread.appendReply("hi there", conversationId = "conv-123")
        thread.appendError("some error")

        thread.clear()

        assertTrue(thread.items.value.isEmpty())
        assertNull(thread.conversationId)
    }

    @Test
    fun clear_thenNewMessage_startsFreshConversation() = runTest {
        val thread = ChatThread()
        thread.appendUserMessage("first question", typed = true)
        thread.appendReply("first answer", conversationId = "conv-old")

        thread.clear()

        // After clear, the next message has no conversation id to continue.
        assertNull(thread.conversationId)
        thread.appendUserMessage("new question", typed = true)
        assertNull(thread.conversationId)
        thread.appendReply("new answer", conversationId = "conv-new")
        assertEquals("conv-new", thread.conversationId)

        val items = thread.items.value
        assertEquals(2, items.size)
        assertEquals(ThreadItem.UserMessage("new question", typed = true), items[0])
        assertEquals(ThreadItem.AssistantReply("new answer"), items[1])
    }

    @Test
    fun conversationId_persistsAcrossMultipleExchanges() = runTest {
        val thread = ChatThread()
        thread.appendUserMessage("q1", typed = true)
        thread.appendReply("a1", conversationId = "conv-1")
        thread.appendUserMessage("q2", typed = false)
        thread.appendReply("a2", conversationId = "conv-1")

        assertEquals("conv-1", thread.conversationId)
        assertEquals(4, thread.items.value.size)
    }
}
