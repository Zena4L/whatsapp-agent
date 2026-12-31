package com.orderassistant.whatsapp

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** Tiny stand-in for graph.facebook.com, using the JDK's HTTP server. */
class FakeGraphApi : AutoCloseable {
    data class Request(val method: String, val path: String, val headers: Map<String, List<String>>, val body: String)
    data class Response(val status: Int, val body: String, val contentType: String = "application/json")

    val requests = CopyOnWriteArrayList<Request>()

    /** Responses served in order for matching paths; falls back to [default]. */
    private val queued = CopyOnWriteArrayList<Pair<String, Response>>()
    var default: (Request) -> Response = { Response(200, """{"messaging_product":"whatsapp","messages":[{"id":"wamid.OUT${requests.size}"}]}""") }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val req = Request(ex.requestMethod, ex.requestURI.path, ex.requestHeaders.toMap(), ex.requestBody.readBytes().decodeToString())
            requests += req
            val match = queued.firstOrNull { req.path.endsWith(it.first) }
            val resp = if (match != null) { queued.remove(match); match.second } else default(req)
            val bytes = resp.body.toByteArray()
            ex.responseHeaders.add("Content-Type", resp.contentType)
            ex.sendResponseHeaders(resp.status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    fun enqueue(pathSuffix: String, response: Response) { queued += pathSuffix to response }

    override fun close() = server.stop(0)
}
