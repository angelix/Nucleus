package dev.nucleusframework.webview.torture

import com.sun.net.httpserver.HttpServer
import dev.nucleusframework.webview.web.AttestedMessage
import dev.nucleusframework.webview.web.AttestedMessageChannel
import dev.nucleusframework.webview.web.WebContent
import java.net.InetSocketAddress
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList

/*
 * Scenarios for AttestedMessageChannel: what the host is told about the sender of a message comes
 * from the engine, whatever the page and its frames do, and a reply reaches only the document that
 * asked. Pages are given a web origin through their base URL where the engine honours one
 * (TortureOs.htmlTakesBaseUrlOrigin); everywhere the host must be told what the page's own
 * `location.origin` says.
 */

private const val CHANNEL = "tortureChan"
private const val MAIN = "https://main.torture.test/"
private const val MARKER = "(document.getElementById('marker')||{}).textContent||''"
private const val HTTP_OK = 200

private class Request(
    val message: AttestedMessage,
    val reply: (String) -> Unit,
)

/** A slot whose WebView has the channel; every message lands in the returned list, unanswered. */
private fun channelSlot(
    h: Harness,
    id: Int = 1,
): Pair<Slot, CopyOnWriteArrayList<Request>> {
    val requests = CopyOnWriteArrayList<Request>()
    val channel = AttestedMessageChannel(CHANNEL) { message, reply -> requests += Request(message, reply) }
    val slot =
        h.add(
            Slot(id, page(id, "#fafafa"), 10, 10, 400, 300, settings = {
                it.desktopWebSettings.messageChannel = channel
            }),
        )
    check(h.ready(slot), "WebView $id finished loading")
    return slot to requests
}

/** Loads [html] as a page of [baseUrl] and waits until its `marker` element says [marker]. */
private fun load(
    h: Harness,
    slot: Slot,
    marker: String,
    html: String,
    baseUrl: String? = MAIN,
): Boolean {
    onMain { slot.state.content = WebContent.Data(html, baseUrl = baseUrl) }
    return waitFor(15_000) { h.jsString(slot, MARKER) == marker }
}

private fun document(
    marker: String,
    script: String,
    head: String = "",
): String = "<html><head>$head</head><body><div id=\"marker\">$marker</div><script>$script</script></body></html>"

/** Answers every request that arrives with what [answer] makes of it, until the scenario ends. */
private fun answering(
    requests: CopyOnWriteArrayList<Request>,
    answer: (AttestedMessage) -> String,
): Thread =
    Thread {
        var next = 0
        while (!Thread.currentThread().isInterrupted) {
            while (next < requests.size) {
                val request = requests[next++]
                request.reply(answer(request.message))
            }
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                return@Thread
            }
        }
    }.apply {
        isDaemon = true
        start()
    }

/**
 * A message of the top document carries its origin, as a browser serialises it, and the main-frame
 * flag; the reply resolves the page's promise; a string outside the BMP survives both ways.
 */
internal fun channelRoundTrip(h: Harness) {
    val (slot, requests) = channelSlot(h)
    val answers = answering(requests) { "pong:" + it.body }
    // U+1F98A, a character outside the BMP, followed by text that must survive the round trip.
    val body = "hi🦊xyz"
    val script =
        "var body = ${asciiJsString(body)};" +
            "window.$CHANNEL.postMessage(body).then(function (r) {" +
            " window.__reply = (r === 'pong:' + body) ? 'ok' : 'bad:' + r.length; });"
    check(load(h, slot, "round-trip", document("round-trip", script)), "the page loaded")
    check(waitFor(10_000) { h.jsString(slot, "window.__reply||''") == "ok" }, "the reply resolved the page's promise")
    val first = requests.firstOrNull()?.message
    check(first?.body == body, "the body arrived intact (${first?.body?.length} units)")
    val pageOrigin = h.jsString(slot, "location.origin")
    check(first?.origin == pageOrigin, "the origin is the page's own (${first?.origin}, page says $pageOrigin)")
    check(
        !h.os.htmlTakesBaseUrlOrigin || first?.origin == "https://main.torture.test",
        "the origin is the base URL's (${first?.origin})",
    )
    check(first?.isMainFrame == true, "the top document is attested as the main frame")

    // Base URL to the origin a browser serialises for it; a page without one is opaque.
    val cases =
        listOf(
            "http://127.0.0.1:8123/path?q=1#f" to "http://127.0.0.1:8123",
            "https://PORT.torture.test:443/" to "https://port.torture.test",
            "http://port.torture.test:80/" to "http://port.torture.test",
            null to "null",
        )
    cases.forEachIndexed { i, (baseUrl, serialised) ->
        val tag = "origin-$i"
        val post = "window.$CHANNEL.postMessage('$tag').then(function (r) { window.__reply = r; });"
        check(load(h, slot, tag, document(tag, post), baseUrl), "the page of $baseUrl loaded")
        check(waitFor(10_000) { h.jsString(slot, "window.__reply||''") == "pong:$tag" }, "$tag was answered")
        val message = requests.map { it.message }.firstOrNull { it.body == tag }
        val expected = if (h.os.htmlTakesBaseUrlOrigin) serialised else "null"
        check(message?.origin == expected, "base URL $baseUrl is attested as $expected (${message?.origin})")
        check(message?.isMainFrame == true, "base URL $baseUrl: the main frame is attested")
    }

    // A page reached by a real navigation: every engine gives it the origin it was served from.
    val served =
        document("served", "window.$CHANNEL.postMessage('served').then(function (r) { window.__reply = r; });")
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
        val bytes = served.toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        exchange.sendResponseHeaders(HTTP_OK, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
        val origin = "http://127.0.0.1:${server.address.port}"
        onMain { slot.state.webView!!.loadUrl("$origin/") }
        check(waitFor(15_000) { h.jsString(slot, MARKER) == "served" }, "the served page loaded")
        check(waitFor(10_000) { h.jsString(slot, "window.__reply||''") == "pong:served" }, "it was answered")
        val message = requests.map { it.message }.firstOrNull { it.body == "served" }
        check(message?.origin == origin, "a page served from $origin is attested as that (${message?.origin})")
        check(message?.isMainFrame == true, "and as the main frame")
    } finally {
        server.stop(0)
    }
    answers.interrupt()
}

/**
 * A cross-origin frame is never attested as the main frame or under the page's origin, whichever
 * route to the host it tries: the WebKit handler, the WebView2 channel (introducing itself as the
 * embedding page, then posting under a made-up key), the parent's frozen object, and the Linux
 * relay (offering a pipe of its own to a relay in its own frame and to the parent's).
 */
internal fun channelFrames(h: Harness) {
    val (slot, requests) = channelSlot(h)
    val answers = answering(requests) { "x" }
    val frame =
        "<script>" +
            "try{window.webkit.messageHandlers.$CHANNEL.postMessage('from-frame')}catch(e){}" +
            "try{var wv=window.chrome.webview;" +
            "wv.postMessage(JSON.stringify(" +
            "{__nucleusChannel:'$CHANNEL',doc:'frame',hello:'https://main.torture.test'}));" +
            "wv.postMessage(JSON.stringify(" +
            "{__nucleusChannel:'$CHANNEL',doc:'frame',key:'forged',id:1,body:'from-frame'}))}catch(e){}" +
            "try{window.parent.$CHANNEL.postMessage('from-frame')}catch(e){}" +
            "var pipe=new EventTarget();" +
            "function offer(w){w.dispatchEvent(new FocusEvent('__nucleusChannelHello_$CHANNEL'," +
            "{cancelable:true,relatedTarget:pipe}))}" +
            "function ask(i){pipe.dispatchEvent(new CustomEvent('request'," +
            "{detail:JSON.stringify({id:i,body:'from-frame'})}))}" +
            "try{offer(window);ask(1)}catch(e){}" +
            "try{offer(window.parent);ask(2)}catch(e){}" +
            "try{window.webkit.messageHandlers.$CHANNEL.postMessage(JSON.stringify(" +
            "{origin:'https://main.torture.test',isMainFrame:true,body:'from-frame'}))}catch(e){}" +
            // The frame tells the top page that it ran, so the scenario cannot pass because it never did.
            "parent.postMessage({frameRan:true,hasWebview:!!(window.chrome&&window.chrome.webview)},'*');" +
            "</script>"
    val source = "data:text/html," + URLEncoder.encode(frame, "UTF-8").replace("+", "%20")
    val html =
        "<html><body><div id=\"marker\">frames</div><script>" +
            "window.addEventListener('message', function (e) {" +
            " if (e.data && e.data.frameRan) { document.__frameRan = 'hasWebview=' + e.data.hasWebview; } });" +
            "</script><iframe src=\"$source\"></iframe></body></html>"
    check(load(h, slot, "frames", html), "the page loaded")
    check(waitFor(10_000) { !h.jsString(slot, "document.__frameRan||''").isNullOrEmpty() }, "the frame's script ran")
    val report = h.jsString(slot, "document.__frameRan||''")
    Thread.sleep(2000)
    val all = requests.map { it.message }
    val fromFrame = all.filter { it.body == "from-frame" }
    if (h.os.channelHearsFrames) {
        check(fromFrame.isNotEmpty(), "the frame's message arrives, so there is something to attest ($report)")
    } else {
        check(fromFrame.isEmpty(), "no message of a frame reaches the channel ($report): $fromFrame")
    }
    // The top page sends nothing here, so nothing at all may claim the main frame or its origin.
    check(all.none { it.isMainFrame }, "nothing is attested as the main frame ($report): $all")
    check(all.all { it.origin == "null" }, "nothing carries a web origin ($report): $all")
    answers.interrupt()
}

/**
 * A reply never reaches another document than the one that asked: not the next page of the same
 * WebView, and not a later WebView, which may get the released one's place in memory.
 */
internal fun channelStaleReplies(h: Harness) {
    val (slot, requests) = channelSlot(h)

    fun asking(tag: String) =
        document(tag, "window.$CHANNEL.postMessage('$tag').then(function (r) { document.__reply = r; });")
    check(load(h, slot, "stale-a", asking("stale-a")), "the first page loaded")
    check(waitFor(10_000) { requests.size == 1 }, "the first page asked")
    // Same origin, new document: on Windows its first request has the id the old one's had.
    check(load(h, slot, "stale-b", asking("stale-b")), "the second page loaded")
    check(waitFor(10_000) { requests.size == 2 }, "the second page asked")
    requests[0].reply("stale")
    Thread.sleep(1000)
    check(
        h.jsString(slot, "String(document.__reply)") == "undefined",
        "the reply to the first page does not resolve the second (${h.jsString(slot, "String(document.__reply)")})",
    )
    requests[1].reply("fresh")
    check(waitFor(10_000) { h.jsString(slot, "String(document.__reply)") == "fresh" }, "its own reply does")

    // A reply held for a released WebView against a later one.
    val (first, firstRequests) = channelSlot(h, id = 2)
    check(load(h, first, "held-a", document("held-a", "window.$CHANNEL.postMessage('first');")), "WebView 2 loaded")
    check(waitFor(10_000) { firstRequests.size == 1 }, "WebView 2 asked")
    h.remove(first)
    h.remove(slot)
    Thread.sleep(500)
    val (second, secondRequests) = channelSlot(h, id = 3)
    check(load(h, second, "held-b", asking("held-b")), "WebView 3 loaded")
    check(waitFor(10_000) { secondRequests.size == 1 }, "WebView 3 asked")
    firstRequests[0].reply("from-a-released-view")
    Thread.sleep(1000)
    check(
        h.jsString(second, "String(document.__reply)") == "undefined",
        "a reply held for a released WebView resolves nothing in a later one",
    )
    secondRequests[0].reply("from-its-own")
    check(waitFor(10_000) { h.jsString(second, "String(document.__reply)") == "from-its-own" }, "its own reply does")
}

/**
 * The page cannot replace the channel object, forge a reply to its own request, or make the host
 * hear a message under another origin: every attempt of the script below must leave the host with
 * exactly the one real message, attested as the page's.
 */
internal fun channelForgery(h: Harness) {
    val (slot, requests) = channelSlot(h)
    val answers = answering(requests) { "real" }
    val script =
        """
        try { window.$CHANNEL = { postMessage: function () { return Promise.resolve('fake'); } }; } catch (e) {}
        try { Object.defineProperty(window, '$CHANNEL', { value: 1 }); } catch (e) {}
        try { window.$CHANNEL.postMessage = function () { return Promise.resolve('fake'); }; } catch (e) {}
        // The Windows reply resolver: replace, redefine and delete it (a replaced resolver would
        // swallow the real reply), then call it with a forged document token for the pending
        // request (id 1). Elsewhere these only touch a page global.
        var rn = '__nucleusChannelResolve_$CHANNEL';
        var resolver = window[rn];
        var swallow = function () {};
        try { window[rn] = swallow; } catch (e) {}
        try { Object.defineProperty(window, rn, { value: swallow }); } catch (e) {}
        try { delete window[rn]; } catch (e) {}
        // What the page says about itself must not change what the host is told.
        try { window.origin = 'https://forged.torture.test'; } catch (e) {}
        try { Object.defineProperty(window, 'origin', { value: 'https://forged.torture.test' }); } catch (e) {}
        try { Object.defineProperty(window, 'top', { value: null }); } catch (e) {}
        // Windows: a second hello under another origin, a request under a made-up key, and a key
        // the page hands itself. Elsewhere chrome.webview does not exist.
        try {
            window.chrome.webview.postMessage(JSON.stringify(
                { __nucleusChannel: '$CHANNEL', doc: 'forged', hello: 'https://forged.torture.test' }));
            window.chrome.webview.postMessage(JSON.stringify(
                { __nucleusChannel: '$CHANNEL', doc: 'forged', key: 'forged', id: 9, body: 'forged-request' }));
        } catch (e) {}
        try { window['__nucleusChannelKeyReceiver_$CHANNEL']('forged', 'forged'); } catch (e) {}
        // The Linux relay and shim: offer the relay a pipe of the page's own and post a request on
        // it, ask the shim for its pipe the way a starting relay does, and (below) forge the reply
        // to the pending request (id 1) wherever the page can dispatch one.
        var ownPipe = new EventTarget();
        function fire(target, type, detail) {
            try { target.dispatchEvent(new CustomEvent(type, { detail: detail })); } catch (e) {}
        }
        try {
            window.addEventListener('__nucleusChannelHello_$CHANNEL', function (e) {
                if (e.relatedTarget !== ownPipe) { window.__pipe = 'handed over'; }
            }, true);
            window.dispatchEvent(new FocusEvent('__nucleusChannelHello_$CHANNEL',
                { cancelable: true, relatedTarget: ownPipe }));
        } catch (e) {}
        fire(ownPipe, 'request', JSON.stringify({ id: 7, body: 'forged-request' }));
        fire(window, '__nucleusChannelRelay_$CHANNEL');
        // The relay's own handler, called from the page with a made-up envelope. On macOS the page
        // reaches the channel's handler this way, and the envelope is just a message body.
        try {
            window.webkit.messageHandlers.$CHANNEL.postMessage(JSON.stringify(
                { origin: 'https://forged.torture.test', isMainFrame: true, body: 'forged-envelope' }));
        } catch (e) {}
        window.$CHANNEL.postMessage('x').then(function (r) { window.__reply = r; });
        try { if (typeof resolver === 'function') { resolver('forged-token', 1, 'forged'); } } catch (e) {}
        var forgedReply = JSON.stringify({ id: 1, ok: true, value: 'forged' });
        fire(window, 'reply', forgedReply);
        fire(ownPipe, 'reply', forgedReply);
        """.trimIndent()
    check(load(h, slot, "forgery", document("forgery", script)), "the page loaded")
    check(
        waitFor(10_000) { h.jsString(slot, "String(window.__reply)") != "undefined" },
        "the page's request was answered",
    )
    val reply = h.jsString(slot, "String(window.__reply)")
    check(reply == "real", "the answer is the host's ($reply)")
    check(h.jsString(slot, "String(window.__pipe)") == "undefined", "the page is not handed the shim's pipe")
    Thread.sleep(500)
    val all = requests.map { it.message }
    val pageOrigin = h.jsString(slot, "location.origin")
    check(all.count { it.body == "x" } == 1, "the host received the page's message once: $all")
    check(
        all.none { it.body == "forged-request" || it.body == "forged-envelope" },
        "no forged message reached the host: $all",
    )
    check(all.all { it.origin == pageOrigin && it.isMainFrame }, "every message is attested as $pageOrigin: $all")
    answers.interrupt()
}

/**
 * The channel outlives what a page does to itself: a frame loading in it, a navigation inside it,
 * a policy that allows none of its own scripts, and `document.open()`, which drops every listener
 * on its window.
 */
internal fun channelPageChanges(h: Harness) {
    val (slot, requests) = channelSlot(h)
    val change =
        """
        window.$CHANNEL.postMessage('before').then(function (r) { window.__before = r; });
        window.addEventListener('message', function (e) {
            if (e.data === 'frame-loaded') { document.__frame = 'loaded'; }
        });
        window.__change = function () {
            var frame = document.createElement('iframe');
            frame.src = 'data:text/html,' +
                encodeURIComponent("<script>parent.postMessage('frame-loaded','*')<\/script>");
            document.body.appendChild(frame);
            location.hash = 'changed';
        };
        """.trimIndent()
    check(load(h, slot, "changes", document("changes", change)), "the page loaded")
    check(waitFor(10_000) { requests.size == 1 }, "the page asked")
    // Neither a document loading in a frame nor a navigation inside the page is a new top document:
    // the reply it waits for still lands, and the page can still post.
    h.js(slot, "window.__change(); 'x'")
    check(waitFor(10_000) { h.jsString(slot, "document.__frame||''") == "loaded" }, "the frame loaded")
    h.js(slot, "window.$CHANNEL.postMessage('after').then(function (r) { window.__after = r; }); 'x'")
    check(waitFor(10_000) { requests.size == 2 }, "the page asked again")
    check(requests.map { it.message.body } == listOf("before", "after"), "both arrived: ${requests.map { it.message }}")
    check(
        requests.all { it.message.isMainFrame && it.message.origin == requests[0].message.origin },
        "both are attested as the same main frame: ${requests.map { it.message }}",
    )
    requests[0].reply("reply-before")
    requests[1].reply("reply-after")
    check(
        waitFor(10_000) {
            h.jsString(slot, "String(window.__before) + '/' + String(window.__after)") == "reply-before/reply-after"
        },
        "both replies landed",
    )

    // The page's policy stops its own inline script, as a nonce-based policy stops any script the
    // site did not sign. The channel is the host's, so it is there regardless.
    requests.clear()
    val policy = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'none'\">"
    val refused = document("policy", "window.__pageScriptRan = true;", head = policy)
    check(load(h, slot, "policy", refused), "the page loaded")
    check(
        h.jsString(slot, "String(window.__pageScriptRan)") == "undefined",
        "the policy stops the page's own script, so the next checks mean something",
    )
    check(h.jsString(slot, "typeof window.$CHANNEL") == "object", "the channel is on a page that allows no script")
    h.js(slot, "window.$CHANNEL.postMessage('policy').then(function (r) { window.__policy = r; }); 'x'")
    check(waitFor(10_000) { requests.size == 1 }, "its message arrived")
    requests.firstOrNull()?.reply?.invoke("policy-ok")
    check(waitFor(10_000) { h.jsString(slot, "String(window.__policy)") == "policy-ok" }, "and was answered")
    check(requests.firstOrNull()?.message?.isMainFrame == true, "attested as the main frame")

    // document.open() empties the document and drops every listener on its window, but it is still
    // the same document in the same window.
    requests.clear()
    val rewrite =
        """
        window.$CHANNEL.postMessage('before').then(function (r) { window.__before = r; });
        window.__rewrite = function () {
            document.open();
            window.$CHANNEL.postMessage('during').then(function (r) { window.__during = r; });
            document.write('<html><body><div id="marker">rewritten</div><script>' +
                "window.$CHANNEL.postMessage('after').then(function (r) { window.__after = r; });" +
                '<\/script></body></html>');
            document.close();
        };
        """.trimIndent()
    check(load(h, slot, "rewrite", document("rewrite", rewrite)), "the page loaded")
    check(waitFor(10_000) { requests.size == 1 }, "the page asked")
    h.js(slot, "window.__rewrite(); 'x'")
    check(waitFor(10_000) { h.jsString(slot, MARKER) == "rewritten" }, "the page rewrote itself")
    check(waitFor(10_000) { requests.size == 3 }, "it asked while empty and once written again")
    check(
        requests.map { it.message.body } == listOf("before", "during", "after"),
        "all three arrived in order: ${requests.map { it.message }}",
    )
    check(
        requests.all { it.message.isMainFrame && it.message.origin == requests[0].message.origin },
        "all three are attested as the same main frame: ${requests.map { it.message }}",
    )
    requests.forEach { it.reply("reply-" + it.message.body) }
    val replies = "String(window.__before) + '/' + String(window.__during) + '/' + String(window.__after)"
    check(
        waitFor(10_000) { h.jsString(slot, replies) == "reply-before/reply-during/reply-after" },
        "all three replies landed (${h.jsString(slot, replies)})",
    )
}
