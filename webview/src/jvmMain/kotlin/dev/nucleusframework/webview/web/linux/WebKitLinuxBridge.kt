package dev.nucleusframework.webview.web.linux

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.webview.util.KLogger
import dev.nucleusframework.webview.web.AttestedChannelScripts
import dev.nucleusframework.webview.web.AttestedMessage
import dev.nucleusframework.webview.web.AttestedMessageChannel
import dev.nucleusframework.webview.web.IpcInbox
import dev.nucleusframework.webview.web.WebViewError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * JNI bridge to the WebKitGTK backend (`webview_*.c`).
 *
 * Any thread may call in: the native side runs GTK and WebKit work on the GTK thread (Tao's
 * event loop) and answers the getters from state cached there. Handles are registry ids, so a
 * call on a released view does nothing. Requests that answer carry an id; each answer completes
 * exactly one waiter, and every waiter of a view is answered (null) when the view is released.
 */
@Suppress("TooManyFunctions") // One entry per JNI function and callback: the native side defines the surface.
internal object WebKitLinuxBridge {
    val isLoaded: Boolean = NativeLibraryLoader.load("nucleus_webview", WebKitLinuxBridge::class.java)

    private class Pending(
        val handle: Long,
        val complete: (Any?) -> Unit,
    )

    private val nextRequest = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, Pending>()
    private val navigateListeners = ConcurrentHashMap<Long, CopyOnWriteArrayList<(String) -> Boolean>>()
    private val ipcInbox = IpcInbox()
    private val loadErrors = ConcurrentHashMap<Long, ConcurrentLinkedQueue<Pair<Long, WebViewError>>>()
    private val channels = ConcurrentHashMap<Long, AttestedMessageChannel>()

    /** Registers a waiter and returns its request id; [complete] runs once, with null on failure. */
    fun <T> request(
        handle: Long,
        complete: (T?) -> Unit,
    ): Long {
        val id = nextRequest.getAndIncrement()
        @Suppress("UNCHECKED_CAST")
        pending[id] = Pending(handle) { complete(it as T?) }
        return id
    }

    private fun answer(
        id: Long,
        value: Any?,
    ) {
        val waiter = pending.remove(id) ?: return
        runCatching { waiter.complete(value) }
            .onFailure { KLogger.e(it, tag = "WebKitGTK") { "a WebView callback threw" } }
    }

    fun addNavigateListener(
        handle: Long,
        listener: (String) -> Boolean,
    ) {
        navigateListeners.getOrPut(handle) { CopyOnWriteArrayList() }.add(listener)
    }

    fun removeNavigateListener(
        handle: Long,
        listener: (String) -> Boolean,
    ) {
        navigateListeners[handle]?.remove(listener)
    }

    /** Messages of the attested channel of [handle] go to [channel] from now on. */
    fun registerChannel(
        handle: Long,
        channel: AttestedMessageChannel,
    ) {
        channels[handle] = channel
    }

    fun drainIpcMessages(handle: Long): List<String> = ipcInbox.drain(handle)

    fun drainLoadErrors(handle: Long): List<Pair<Long, WebViewError>> {
        val queue = loadErrors[handle] ?: return emptyList()
        return buildList {
            while (true) add(queue.poll() ?: break)
        }
    }

    /** Forgets [handle] and answers every request still waiting on it. */
    fun clearHandle(handle: Long) {
        navigateListeners.remove(handle)
        ipcInbox.close(handle)
        loadErrors.remove(handle)
        channels.remove(handle)
        pending.entries
            .filter { it.value.handle == handle }
            .forEach { answer(it.key, null) }
    }

    // ── Callbacks from native (JNI, GTK thread) ────────────────────────

    /** Every listener must allow a navigation; a listener that throws allows it. */
    @JvmStatic
    fun nativeOnNavigate(
        handle: Long,
        url: String,
    ): Boolean {
        val listeners = navigateListeners[handle] ?: return true
        return listeners.all { listener ->
            runCatching { listener(url) }
                .onFailure { KLogger.e(it, tag = "WebKitGTK") { "a navigation listener threw for $url" } }
                .getOrDefault(true)
        }
    }

    /**
     * [json] is what the page passed to `window.ipc.postMessage`, as JSON: JavaScriptCore escapes
     * U+0000 and lone surrogates there, which a C string would have lost.
     */
    @JvmStatic
    fun nativeOnIpcMessage(
        handle: Long,
        json: String,
    ) {
        val element = runCatching { Json.parseToJsonElement(json) }.getOrNull()
        val message = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: json
        ipcInbox.offer(handle, message)
    }

    /**
     * A message on the attested channel, as the relay script in the channel's script world enveloped
     * it ([raw]). The page cannot reach that handler, so the envelope's origin and frame are the
     * relay's own reading of the document it runs in. The page's promise waits for
     * [nativeChannelReply] with [replyId], which the native side rejects when the view is released
     * first.
     */
    @JvmStatic
    fun nativeOnChannelMessage(
        handle: Long,
        replyId: Long,
        raw: String,
    ) {
        val channel = channels[handle]
        val envelope = AttestedChannelScripts.parseLinuxEnvelope(raw)
        if (channel == null || envelope == null) {
            KLogger.w(tag = "WebKitGTK") { "a channel message could not be delivered" }
            nativeChannelReply(handle, replyId, null)
            return
        }
        val message =
            AttestedMessage(
                body = envelope.body,
                origin = AttestedChannelScripts.originOf(envelope.origin),
                isMainFrame = envelope.isMainFrame,
            )
        val replied = AtomicBoolean(false)
        runCatching {
            channel.onMessage(message) { payload ->
                if (replied.compareAndSet(false, true)) nativeChannelReply(handle, replyId, payload)
            }
        }.onFailure { KLogger.e(it, tag = "WebKitGTK") { "channel \"${channel.name}\" onMessage threw" } }
    }

    /** A main-frame load failed; [navigation] is the count of finished navigations it made. */
    @JvmStatic
    fun nativeOnLoadError(
        handle: Long,
        navigation: Long,
        code: Int,
        description: String,
    ) {
        val error = WebViewError(code = code, description = description, isFromMainFrame = true)
        loadErrors.getOrPut(handle) { ConcurrentLinkedQueue() }.add(navigation to error)
    }

    // `handle` is part of the JNI signature; the request id identifies the waiter.
    @Suppress("UnusedParameter")
    @JvmStatic
    fun nativeOnJsResult(
        handle: Long,
        requestId: Long,
        json: String?,
    ) = answer(requestId, json)

    // `handle` is part of the JNI signature; the request id identifies the waiter.
    @Suppress("UnusedParameter")
    @JvmStatic
    fun nativeOnCookiesResult(
        handle: Long,
        requestId: Long,
        json: String?,
    ) = answer(requestId, json)

    // `handle` is part of the JNI signature; the request id identifies the waiter.
    @Suppress("UnusedParameter")
    @JvmStatic
    fun nativeOnScreenshotResult(
        handle: Long,
        requestId: Long,
        png: ByteArray?,
    ) = answer(requestId, png)

    // ── Native methods ────────────────────────────────────────────────

    /**
     * GTK thread only; returns 0 when no view can be made. Views on the same [dataDirectory]
     * share one web context (network process, cookie jar); incognito views share an ephemeral one.
     */
    @JvmStatic
    external fun nativeCreate(
        userAgent: String?,
        dataDirectory: String?,
        cacheDirectory: String?,
        initScript: String?,
        jsBridgeScript: String?,
        incognito: Boolean,
        enableDevtools: Boolean,
        javascriptEnabled: Boolean,
        zoomLevel: Double,
        backgroundArgb: Int,
        channelName: String?,
        channelWorld: String?,
        channelRelay: String?,
        channelShim: String?,
    ): Long

    /** GTK thread only: the `GtkWidget*` with a reference of its own, released by [nativeReleaseWidget]. */
    @JvmStatic external fun nativeRetainWidget(handle: Long): Long

    @JvmStatic external fun nativeReleaseWidget(widget: Long)

    @JvmStatic external fun nativeRelease(handle: Long)

    /**
     * Resolves the page's promise of the channel message [replyId] with [payload], or rejects it when
     * [payload] is null. Any thread.
     */
    @JvmStatic external fun nativeChannelReply(
        handle: Long,
        replyId: Long,
        payload: String?,
    )

    @JvmStatic external fun nativeLoadUrl(
        handle: Long,
        url: String,
        headerNames: Array<String>?,
        headerValues: Array<String>?,
    )

    @JvmStatic external fun nativeLoadHtml(
        handle: Long,
        html: String,
        baseUrl: String?,
    )

    @JvmStatic external fun nativeGoBack(handle: Long)

    @JvmStatic external fun nativeGoForward(handle: Long)

    @JvmStatic external fun nativeReload(handle: Long)

    @JvmStatic external fun nativeStopLoading(handle: Long)

    @JvmStatic external fun nativeCanGoBack(handle: Long): Boolean

    @JvmStatic external fun nativeCanGoForward(handle: Long): Boolean

    @JvmStatic external fun nativeCurrentUrl(handle: Long): String?

    @JvmStatic external fun nativeGetTitle(handle: Long): String?

    @JvmStatic external fun nativeIsLoading(handle: Long): Boolean

    @JvmStatic external fun nativeCompletedNavigations(handle: Long): Long

    @JvmStatic external fun nativeSetZoomLevel(
        handle: Long,
        zoom: Double,
    )

    @JvmStatic external fun nativeFocus(handle: Long)

    @JvmStatic external fun nativeOpenDevTools(handle: Long)

    @JvmStatic external fun nativeCloseDevTools(handle: Long)

    @JvmStatic external fun nativeEvaluateJavaScript(
        handle: Long,
        requestId: Long,
        script: String,
    )

    @JvmStatic external fun nativeGetCookies(
        handle: Long,
        requestId: Long,
        url: String,
    )

    @JvmStatic external fun nativeSetCookie(
        handle: Long,
        requestId: Long,
        name: String,
        value: String,
        domain: String?,
        path: String?,
        secure: Boolean,
        httpOnly: Boolean,
        expiresMs: Long,
        sameSite: String?,
    )

    /** Removes the cookies [url] would carry, or every cookie of the store when [url] is null. */
    @JvmStatic external fun nativeRemoveCookies(
        handle: Long,
        requestId: Long,
        url: String?,
    )

    @JvmStatic external fun nativeCaptureScreenshot(
        handle: Long,
        requestId: Long,
    )
}
