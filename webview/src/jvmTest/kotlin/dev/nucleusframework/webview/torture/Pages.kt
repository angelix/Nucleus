package dev.nucleusframework.webview.torture

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/** JavaScript for the text of a page's `marker` element, or `""` when it has none. */
internal const val MARKER = "(document.getElementById('marker')||{}).textContent||''"

private const val HTTP_OK = 200
private const val HTTP_NOT_FOUND = 404

/** A page that names itself in its `marker` element, then has [body] and runs [script]. */
internal fun markedPage(
    marker: String,
    script: String = "",
    head: String = "",
    body: String = "",
): String = "<html><head>$head</head><body><div id=\"marker\">$marker</div>$body<script>$script</script></body></html>"

/**
 * Pages served over HTTP from a port of 127.0.0.1: a real web [origin], reached by a real
 * navigation, without any network. Set a page by its path; [close] stops serving.
 */
internal class LocalPages : AutoCloseable {
    private val pages = ConcurrentHashMap<String, String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val origin: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { exchange ->
            val bytes = pages[exchange.requestURI.path]?.toByteArray()
            if (bytes == null) {
                exchange.sendResponseHeaders(HTTP_NOT_FOUND, -1)
            } else {
                exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                exchange.sendResponseHeaders(HTTP_OK, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            exchange.close()
        }
        server.start()
    }

    operator fun set(
        path: String,
        html: String,
    ) {
        pages[path] = html
    }

    override fun close() {
        server.stop(0)
    }
}
