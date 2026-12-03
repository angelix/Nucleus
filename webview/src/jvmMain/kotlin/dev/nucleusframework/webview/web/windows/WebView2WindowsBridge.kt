package dev.nucleusframework.webview.web.windows

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.webview.util.KLogger
import dev.nucleusframework.webview.web.AttestedChannelScripts
import dev.nucleusframework.webview.web.AttestedMessage
import dev.nucleusframework.webview.web.AttestedMessageChannel
import dev.nucleusframework.webview.web.IpcInbox
import dev.nucleusframework.webview.web.WindowsChannelSession
import dev.nucleusframework.webview.web.WindowsMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * JNI bridge to the WebView2 backend (`webview_*.cpp`: CompositionController + DirectComposition).
 *
 * Any thread may call in: the native side runs the work on the window's thread. Requests that
 * answer carry an id; each answer completes exactly one waiter, and every waiter of a view is
 * answered (empty) when the view is released or fails to come up.
 */
@Suppress("TooManyFunctions") // One entry per JNI function and callback: the native side defines the surface.
internal object WebView2WindowsBridge {
    private const val KEY_BYTES = 16
    private const val BYTE_MASK = 0xFF
    private const val BYTE_SPAN = 0x100
    private const val HEX = 16

    val isLoaded: Boolean =
        NativeLibraryLoader.load(
            "nucleus_webview",
            WebView2WindowsBridge::class.java,
            sidecarFiles = listOf("WebView2Loader.dll"),
        )

    private class Pending(
        val handle: Long,
        val complete: (Any?) -> Unit,
    )

    private val nextRequest = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, Pending>()
    private val navigateListeners = ConcurrentHashMap<Long, CopyOnWriteArrayList<(String) -> Boolean>>()
    private val ipcInbox = IpcInbox()
    private val failed = ConcurrentHashMap<Long, Int>()
    private val channels = ConcurrentHashMap<Long, AttestedMessageChannel>()
    private val sessions = ConcurrentHashMap<Long, WindowsChannelSession>()
    private val random = SecureRandom()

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
            .onFailure { KLogger.e(it, tag = "WebView2") { "a WebView callback threw" } }
    }

    fun hasFailed(handle: Long): Boolean = failed.containsKey(handle)

    /** The HRESULT the creation of [handle] failed with, if it did. */
    fun failure(handle: Long): Int? = failed[handle]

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
        sessions[handle] = WindowsChannelSession(newKey = ::newKey)
    }

    /** A key no page can guess: 128 random bits, in hex. */
    private fun newKey(): String {
        val bytes = ByteArray(KEY_BYTES).also(random::nextBytes)
        return bytes.joinToString("") { ((it.toInt() and BYTE_MASK) + BYTE_SPAN).toString(HEX).substring(1) }
    }

    fun drainIpcMessages(handle: Long): List<String> = ipcInbox.drain(handle)

    /** Forgets [handle] and answers every request still waiting on it. */
    fun clearHandle(handle: Long) {
        navigateListeners.remove(handle)
        ipcInbox.close(handle)
        failed.remove(handle)
        channels.remove(handle)
        sessions.remove(handle)
        pending.entries
            .filter { it.value.handle == handle }
            .forEach { answer(it.key, null) }
    }

    // ── Callbacks from native (JNI, UI thread) ─────────────────────────

    /** Every listener must allow a navigation; a listener that throws allows it. */
    @JvmStatic
    fun nativeOnNavigate(
        handle: Long,
        url: String,
    ): Boolean {
        val listeners = navigateListeners[handle] ?: return true
        return listeners.all { listener ->
            runCatching { listener(url) }
                .onFailure { KLogger.e(it, tag = "WebView2") { "a navigation listener threw for $url" } }
                .getOrDefault(true)
        }
    }

    /** What the page posted, from WebView2's JSON form of it: the string itself for a string literal. */
    private fun posted(json: String): String {
        val element = runCatching { Json.parseToJsonElement(json) }.getOrNull()
        return (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: json
    }

    /** [json] is the message as WebView2's JSON: a string literal for what `window.ipc` posts. */
    @JvmStatic
    fun nativeOnIpcMessage(
        handle: Long,
        json: String,
    ) {
        ipcInbox.offer(handle, posted(json))
    }

    /**
     * A message of a view with an attested channel ([json] as for [nativeOnIpcMessage]), with the
     * URL of the document that posted it ([source]) and the top-level document generation it arrived
     * in. What is not the channel's (the library's own `window.ipc` and JS bridge traffic) goes to
     * the ipc queue.
     *
     * A hello is answered with a key that only the top-level document receives; a request reaches
     * the channel only when it returns that key (see [WindowsChannelSession]).
     */
    @JvmStatic
    fun nativeOnSourcedMessage(
        handle: Long,
        generation: Long,
        source: String,
        json: String,
    ) {
        val raw = posted(json)
        val channel = channels[handle]
        val session = sessions[handle]
        val message = channel?.let { AttestedChannelScripts.parseWindowsMessage(raw, it.name) }
        if (channel == null || session == null || message == null) {
            ipcInbox.offer(handle, raw)
            return
        }
        when (message) {
            WindowsMessage.Malformed -> Unit
            is WindowsMessage.Hello -> {
                val key = session.hello(generation, message.document, message.origin, source) ?: return
                val script = AttestedChannelScripts.windowsKeyScript(channel.name, message.document, key)
                nativeExecuteIfGeneration(handle, generation, script)
            }
            is WindowsMessage.Request -> {
                val origin = session.authenticate(message.document, message.key, source) ?: return
                deliver(handle, generation, channel, message, origin, source)
            }
        }
    }

    /** Hands an authenticated request to the host; its reply runs only in the document that asked. */
    @Suppress("LongParameterList") // What identifies one request: the view, its document and the message.
    private fun deliver(
        handle: Long,
        generation: Long,
        channel: AttestedMessageChannel,
        request: WindowsMessage.Request,
        origin: String,
        source: String,
    ) {
        // The reply script compares location.origin, which follows the URL even when the document's
        // own origin is opaque.
        val urlOrigin = AttestedChannelScripts.originOf(source)
        val replied = AtomicBoolean(false)
        runCatching {
            channel.onMessage(AttestedMessage(body = request.body, origin = origin, isMainFrame = true)) { payload ->
                if (replied.compareAndSet(false, true)) {
                    val script =
                        AttestedChannelScripts.windowsReplyScript(
                            channel.name,
                            urlOrigin,
                            request.document,
                            request.id,
                            payload,
                        )
                    nativeExecuteIfGeneration(handle, generation, script)
                }
            }
        }.onFailure { KLogger.e(it, tag = "WebView2") { "channel \"${channel.name}\" onMessage threw" } }
    }

    // `handle` is part of the JNI signature; the request id identifies the waiter.
    @Suppress("UnusedParameter")
    @JvmStatic
    fun nativeOnJsResult(
        handle: Long,
        requestId: Long,
        result: String?,
    ) = answer(requestId, result)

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

    @JvmStatic
    fun nativeOnCreateFailed(
        handle: Long,
        hresult: Int,
    ) {
        KLogger.e(tag = "WebView2") {
            "WebView2 could not be created (HRESULT 0x%08X); is the WebView2 Runtime installed?".format(hresult)
        }
        failed[handle] = hresult
        pending.entries
            .filter { it.value.handle == handle }
            .forEach { answer(it.key, null) }
    }

    // ── Native methods ────────────────────────────────────────────────

    /** Must run on the parent window's thread; returns 0 when no view can be made. */
    @JvmStatic
    external fun nativeCreate(
        parentHwnd: Long,
        userAgent: String?,
        dataDirectory: String?,
        initScript: String?,
        jsBridgeScript: String?,
        incognito: Boolean,
        enableDevtools: Boolean,
        javascriptEnabled: Boolean,
        zoomLevel: Double,
        transparent: Boolean,
        backgroundArgb: Int,
        channelShim: String?,
    ): Long

    @JvmStatic external fun nativeRelease(handle: Long)

    /**
     * Runs [script] (a key or a reply of the attested channel) only while the top-level document of
     * [generation] is still the current one. Any thread.
     */
    @JvmStatic external fun nativeExecuteIfGeneration(
        handle: Long,
        generation: Long,
        script: String,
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

    @JvmStatic external fun nativeSetZoomLevel(
        handle: Long,
        zoom: Double,
    )

    @JvmStatic external fun nativeFocus(handle: Long)

    @JvmStatic external fun nativeOpenDevTools(handle: Long)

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

    /** Removes the cookies of [url], or every cookie of the profile when [url] is null. */
    @JvmStatic external fun nativeRemoveCookies(
        handle: Long,
        requestId: Long,
        url: String?,
    )

    @JvmStatic external fun nativeCaptureScreenshot(
        handle: Long,
        requestId: Long,
    )

    @JvmStatic external fun nativeSetBounds(
        handle: Long,
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
    )

    @JvmStatic external fun nativeSetCornerRadius(
        handle: Long,
        radiusPx: Float,
    )
}
