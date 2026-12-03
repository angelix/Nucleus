package dev.nucleusframework.webview.torture

import java.net.URLEncoder

/*
 * Scenarios for what a WebView refuses a page whatever the host does: a second window, and the
 * camera.
 */

/**
 * A page never gets a second window. Where the engine says which frame asked
 * ([TortureOs.popupsLoadInPlace]), a popup the top document opens for an http(s) URL loads in the
 * view itself; a popup of a frame, or for another scheme, never moves the view.
 */
internal fun popups(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(slot), "WebView finished loading")

    fun open(
        site: LocalPages,
        path: String,
        marker: String,
    ): Boolean {
        onMain { slot.state.webView!!.loadUrl(site.origin + path) }
        return waitFor(15_000) { h.jsString(slot, MARKER) == marker }
    }
    LocalPages().use { site ->
        site["/popup"] = markedPage("popup")
        site["/opener"] = markedPage("opener")
        // A frame of another origin calls window.open, then tells the top page that it did, so the
        // check cannot pass because the frame never ran.
        val frame =
            "<script>try{window.open('${site.origin}/popup')}catch(e){}" +
                "parent.postMessage('frame-opened','*');</script>"
        val source = "data:text/html," + URLEncoder.encode(frame, "UTF-8").replace("+", "%20")
        site["/framed"] =
            markedPage(
                "framed",
                "window.addEventListener('message', function (e) {" +
                    " if (e.data === 'frame-opened') { document.__frame = 'opened'; } });",
                body = "<iframe src=\"$source\"></iframe>",
            )

        check(open(site, "/framed", "framed"), "the page with a frame loaded")
        check(waitFor(10_000) { h.jsString(slot, "document.__frame||''") == "opened" }, "its frame called window.open")
        Thread.sleep(2000)
        check(
            h.jsString(slot, MARKER) == "framed",
            "a frame's window.open leaves the view on its page (${h.jsString(slot, MARKER)})",
        )

        check(open(site, "/opener", "opener"), "the opener page loaded")
        h.js(slot, "window.open('about:blank'); window.open('data:text/html,<p>popup</p>'); 'x'")
        Thread.sleep(1500)
        check(
            h.jsString(slot, MARKER) == "opener",
            "a popup that is not http(s) leaves the view on its page (${h.jsString(slot, MARKER)})",
        )

        h.js(slot, "window.open('/popup', '_blank'); 'x'")
        if (h.os.popupsLoadInPlace) {
            check(
                waitFor(10_000) { h.jsString(slot, MARKER) == "popup" },
                "the page's window.open of an http URL loads in the view itself (${h.jsString(slot, MARKER)})",
            )
        } else {
            Thread.sleep(2000)
            check(
                h.jsString(slot, MARKER) == "opener",
                "the page's window.open opens nothing (${h.jsString(slot, MARKER)})",
            )
        }
    }
}

/**
 * The camera is refused without a prompt. Only a machine with a camera can tell: without one
 * `getUserMedia` fails before any permission is asked, and the scenario says so instead.
 */
internal fun mediaCapture(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(slot), "WebView finished loading")
    LocalPages().use { site ->
        // getUserMedia exists in a secure context only, which 127.0.0.1 is.
        site["/"] = markedPage("media")
        onMain { slot.state.webView!!.loadUrl(site.origin + "/") }
        check(waitFor(15_000) { h.jsString(slot, MARKER) == "media" }, "the page loaded")
        // Engines put getUserMedia off for a hidden document: an occluded window never gets as far
        // as the permission.
        val visibility = h.jsString(slot, "document.visibilityState")
        if (visibility != "visible") {
            log("camera permission not exercised: the document is $visibility")
            return
        }
        h.js(
            slot,
            """
            (function () {
              window.__media = 'pending';
              var md = navigator.mediaDevices;
              if (!md || !md.getUserMedia || !md.enumerateDevices) {
                window.__media = 'skip:no mediaDevices';
                return 'x';
              }
              md.enumerateDevices().then(function (devices) {
                var hasCamera = devices.some(function (d) { return d.kind === 'videoinput'; });
                if (!hasCamera) { window.__media = 'skip:no videoinput device'; return; }
                md.getUserMedia({ video: true }).then(
                  function () { window.__media = 'granted'; },
                  function (e) { window.__media = 'rejected:' + (e && e.name); });
              }, function (e) { window.__media = 'skip:enumerateDevices failed ' + (e && e.name); });
              return 'x';
            })()
            """.trimIndent(),
        )
        check(waitFor(10_000) { h.jsString(slot, "window.__media||''") != "pending" }, "the page got its answer")
        val result = h.jsString(slot, "window.__media||''").orEmpty()
        if (result.startsWith("skip:")) {
            log("camera permission not exercised: ${result.removePrefix("skip:")}")
            return
        }
        check(result == "rejected:NotAllowedError", "the camera is refused ($result)")
    }
}
