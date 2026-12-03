package dev.nucleusframework.webview.web

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [IpcInbox] keeps what fits, in order, and nothing a page could grow without limit. */
class IpcInboxTest {
    @Test
    fun `messages come out oldest first and only once`() {
        val inbox = IpcInbox()
        assertTrue(inbox.offer(1L, "a"))
        assertTrue(inbox.offer(1L, "b"))
        assertEquals(listOf("a", "b"), inbox.drain(1L))
        assertEquals(emptyList(), inbox.drain(1L))
    }

    @Test
    fun `a view nobody drained yet keeps its messages`() {
        val inbox = IpcInbox()
        inbox.offer(1L, "early")
        assertEquals(listOf("early"), inbox.drain(1L))
    }

    @Test
    fun `a message beyond the count limit is dropped and the earlier ones stay`() {
        val inbox = IpcInbox(maxMessages = 2, maxChars = 100)
        assertTrue(inbox.offer(1L, "a"))
        assertTrue(inbox.offer(1L, "b"))
        assertFalse(inbox.offer(1L, "c"))
        assertEquals(listOf("a", "b"), inbox.drain(1L))
    }

    @Test
    fun `a message that does not fit the size limit is dropped and a shorter one after it is kept`() {
        val inbox = IpcInbox(maxMessages = 10, maxChars = 5)
        assertTrue(inbox.offer(1L, "abc"))
        assertFalse(inbox.offer(1L, "def"))
        assertTrue(inbox.offer(1L, "gh"))
        assertFalse(inbox.offer(1L, "i"))
        assertEquals(listOf("abc", "gh"), inbox.drain(1L))
    }

    @Test
    fun `draining makes room again`() {
        val inbox = IpcInbox(maxMessages = 1, maxChars = 3)
        assertTrue(inbox.offer(1L, "abc"))
        assertFalse(inbox.offer(1L, "d"))
        inbox.drain(1L)
        assertTrue(inbox.offer(1L, "def"))
        assertEquals(listOf("def"), inbox.drain(1L))
    }

    @Test
    fun `each view has its own queue and its own limits`() {
        val inbox = IpcInbox(maxMessages = 1, maxChars = 100)
        assertTrue(inbox.offer(1L, "one"))
        assertTrue(inbox.offer(2L, "two"))
        assertEquals(listOf("one"), inbox.drain(1L))
        assertEquals(listOf("two"), inbox.drain(2L))
    }

    @Test
    fun `a closed view has nothing left`() {
        val inbox = IpcInbox()
        inbox.offer(1L, "a")
        inbox.close(1L)
        assertEquals(emptyList(), inbox.drain(1L))
    }
}
