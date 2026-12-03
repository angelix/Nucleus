package dev.nucleusframework.webview.web

import java.util.concurrent.ConcurrentHashMap

/**
 * Raw `window.ipc` messages waiting to be drained, per native view handle. Each desktop bridge owns
 * one.
 *
 * `window.ipc` exists in every frame of every page, so a page decides how many messages arrive and
 * how long they are, and a view nobody drains keeps what it was sent. A view therefore holds at most
 * [maxMessages] messages and [maxChars] UTF-16 units; a message that does not fit is dropped, and
 * the ones before it stay in order. Safe to call from any thread.
 */
internal class IpcInbox(
    private val maxMessages: Int = MAX_MESSAGES,
    private val maxChars: Int = MAX_CHARS,
) {
    private class Queue {
        val messages = ArrayDeque<String>()
        var chars = 0
    }

    private val queues = ConcurrentHashMap<Long, Queue>()

    /** Queues [message] for [handle] and returns true, or drops it when the view's queue has no room. */
    fun offer(
        handle: Long,
        message: String,
    ): Boolean {
        val queue = queues.getOrPut(handle) { Queue() }
        synchronized(queue) {
            if (queue.messages.size >= maxMessages || message.length > maxChars - queue.chars) return false
            queue.messages.addLast(message)
            queue.chars += message.length
            return true
        }
    }

    /** Removes and returns everything queued for [handle], oldest first. */
    fun drain(handle: Long): List<String> {
        val queue = queues[handle] ?: return emptyList()
        synchronized(queue) {
            val drained = queue.messages.toList()
            queue.messages.clear()
            queue.chars = 0
            return drained
        }
    }

    /** Forgets [handle] and whatever is queued for it. */
    fun close(handle: Long) {
        queues.remove(handle)
    }

    private companion object {
        const val MAX_MESSAGES = 4096

        /** 4 Mi UTF-16 units, 8 MiB of text: room for a few large messages between two drains. */
        const val MAX_CHARS = 4 * 1024 * 1024
    }
}
