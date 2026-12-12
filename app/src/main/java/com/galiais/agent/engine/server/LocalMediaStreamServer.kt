package com.galiais.agent.engine.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

internal class HttpError(val status: Int, message: String) : RuntimeException(message)
internal fun missing(): Nothing = throw HttpError(404, "Not found")
internal fun refuse(): Nothing = throw HttpError(403, "Access denied")
internal fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
internal fun decode(s: String): String = URLDecoder.decode(s, "UTF-8")
internal const val INLINE_LIMIT = 2 * 1024 * 1024
internal fun InputStream.copyLimited(out: OutputStream, limit: Long, progress: (Long) -> Unit = {}): Long {
    val buf = ByteArray(32 * 1024)
    var count = 0L
    while (true) {
        val read = read(buf)
        if (read < 0) return count
        count += read
        if (count > limit) throw HttpError(413, "Content too large")
        progress(count)
        out.write(buf, 0, read)
    }
}
internal fun InputStream.inlineBytes(): ByteArray = ByteArrayOutputStream().also { copyLimited(it, INLINE_LIMIT.toLong()) }.toByteArray()

private fun InputStream.line(): String {
    val out = ByteArrayOutputStream()
    while (out.size() < 8192) {
        when (val c = read()) {
            -1 -> throw EOFException()
            13 -> { require(read() == 10); return out.toString("ISO-8859-1") }
            else -> out.write(c)
        }
    }
    throw HttpError(400, "Header line too long")
}

private class RequestBody(val input: InputStream, var remaining: Long, val chunked: Boolean) : InputStream() {
    private var finished = false
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one) < 0) -1 else one[0].toInt() and 255
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining == 0L && chunked && !finished) {
            remaining = input.line().substringBefore(';').toLongOrNull(16)?.takeIf { it >= 0 }
                ?: throw HttpError(400, "Invalid chunk size")
            if (remaining == 0L) {
                require(input.line().isEmpty()) { "Unexpected trailers" }
                finished = true
            }
        }
        if (remaining == 0L) return -1
        val n = input.read(b, off, minOf(remaining, len.toLong()).toInt())
        if (n < 0) throw EOFException("Incomplete request body")
        remaining -= n
        if (chunked && remaining == 0L) require(input.line().isEmpty())
        return n
    }
}

internal data class Request(
    val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>,
    val body: InputStream, val remoteIp: String, val baseUrl: String,
) {
    fun json() = JSONObject(body.inlineBytes().toString(Charsets.UTF_8))
}

private fun readRequest(socket: Socket): Request {
    val input = socket.getInputStream().buffered()
    val words = input.line().split(' ')
    require(words.size == 3 && words[1].startsWith("/") && words[2] in setOf("HTTP/1.1", "HTTP/1.0"))
    val headers = mutableMapOf<String, String>()
    var total = 0
    while (true) {
        val line = input.line()
        if (line.isEmpty()) break
        total += line.length
        require(total <= 32_768 && headers.size < 100 && ':' in line)
        val name = line.substringBefore(':').lowercase()
        require(headers.put(name, line.substringAfter(':').trim()) == null)
    }
    val ip = socket.localAddress.hostAddress ?: "127.0.0.1"
    val base = URI("http", null, ip, socket.localPort, null, null, null).toASCIIString()
    val allowedHosts = setOf(URI(base).rawAuthority, "localhost:${socket.localPort}".takeIf { socket.localAddress.isLoopbackAddress })
    val host = headers["host"]
    if (host != null && host !in allowedHosts) refuse()
    if (headers["origin"]?.let { it != "http://$host" } == true) refuse()
    val rawLength = headers["content-length"]
    val length = rawLength?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw HttpError(400, "Invalid length") } ?: 0L
    val transfer = headers["transfer-encoding"]
    require(transfer == null || (transfer.equals("chunked", true) && rawLength == null))
    val query = words[1].substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
        decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
    }
    return Request(words[0], words[1].substringBefore('?'), query, headers, RequestBody(input, length, transfer != null),
        socket.inetAddress.hostAddress.orEmpty(), base)
}

internal data class Reply(
    val code: Int, val type: String, val length: Long?, val headers: Map<String, String> = emptyMap(),
    val send: (OutputStream) -> Unit = {},
)
internal fun bytesReply(bytes: ByteArray, type: String, code: Int = 200) = Reply(code, type, bytes.size.toLong()) { it.write(bytes) }
internal fun jsonReply(value: JSONObject, code: Int = 200) = bytesReply(value.toString().toByteArray(), "application/json; charset=utf-8", code)
private val reasons = mapOf(200 to "OK", 202 to "Accepted", 206 to "Partial Content", 400 to "Bad Request",
    401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 409 to "Conflict",
    410 to "Gone", 413 to "Payload Too Large", 416 to "Range Not Satisfiable", 429 to "Too Many Requests", 500 to "Internal Server Error")

private fun respond(socket: Socket, route: (Request) -> Reply) {
    var head = false
    val reply = try {
        val req = readRequest(socket)
        head = req.method == "HEAD"
        route(req)
    } catch (e: Exception) {
        val code = when (e) {
            is HttpError -> e.status
            is SecurityException -> 403
            is IllegalArgumentException, is JSONException, is EOFException -> 400
            is java.io.FileNotFoundException, is java.nio.file.NoSuchFileException -> 404
            is java.nio.file.FileAlreadyExistsException -> 409
            else -> 500
        }
        jsonReply(obj("error" to (reasons[code] ?: "Request failed")), code)
    }
    val out = socket.getOutputStream().buffered()
    val header = buildString {
        append("HTTP/1.1 ${reply.code} ${reasons[reply.code].orEmpty()}\r\n")
        append("Connection: close\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n")
        append("Content-Type: ${reply.type}\r\n")
        reply.length?.let { append("Content-Length: $it\r\n") }
        reply.headers.forEach { (k, v) -> append("$k: $v\r\n") }
        append("\r\n")
    }
    out.write(header.toByteArray(Charsets.ISO_8859_1))
    if (!head) reply.send(out)
    out.flush()
}

internal class HttpListener(private val route: (Request) -> Reply) {
    private val state = MutableStateFlow(0)
    val port = state.asStateFlow()
    private var server: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private val clients = mutableSetOf<Socket>()

    @Synchronized fun start(address: String, port: Int): Int {
        server?.let { return it.localPort }
        val listener = ServerSocket()
        try {
            listener.reuseAddress = true
            listener.bind(InetSocketAddress(address, port))
        } catch (e: Exception) {
            listener.close()
            throw e
        }
        val io = CoroutineScope(Dispatchers.IO + SupervisorJob())
        server = listener
        scope = io
        state.value = listener.localPort
        io.launch {
            try {
                while (!listener.isClosed) {
                    val client = listener.accept()
                    synchronized(this@HttpListener) {
                        if (server !== listener || clients.size >= 48) client.close() else {
                            clients.add(client)
                            io.launch {
                                try {
                                    client.use { it.soTimeout = 30_000; respond(it, route) }
                                } catch (_: Exception) {
                                    // A client can disconnect during a streamed response.
                                } finally { synchronized(this@HttpListener) { clients.remove(client) } }
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // Closing the listening socket interrupts accept.
            } finally {
                synchronized(this@HttpListener) { if (server === listener) stop() }
            }
        }
        return listener.localPort
    }
    @Synchronized fun stop() {
        val listener = server
        server = null
        listener?.close()
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        scope?.cancel()
        scope = null
        state.value = 0
    }
}

internal fun rangeReply(req: Request, size: Long, mime: String, open: (Long, Long) -> InputStream): Reply {
    val header = req.headers["range"]
    val headers = mutableMapOf("Accept-Ranges" to "bytes", "Content-Security-Policy" to "sandbox")
    var first = 0L
    var end = size - 1
    if (header != null) {
        val match = Regex("""bytes=(\d*)-(\d*)""", RegexOption.IGNORE_CASE).matchEntire(header)
        val left = match?.groupValues?.get(1).orEmpty()
        val right = match?.groupValues?.get(2).orEmpty()
        val suffix = right.toLongOrNull()
        if (left.isEmpty()) {
            first = if (suffix == null || suffix == 0L) size else (size - suffix).coerceAtLeast(0)
        } else {
            first = left.toLongOrNull() ?: size
            if (right.isNotEmpty()) end = suffix?.coerceAtMost(end) ?: -1
        }
        if (first > end || size == 0L) return Reply(416, mime, 0, headers + ("Content-Range" to "bytes */$size"))
        headers["Content-Range"] = "bytes $first-$end/$size"
    }
    val length = end - first + 1
    return Reply(if (header == null) 200 else 206, mime, length, headers) { out ->
        open(first, length).use { input -> copyExactly(input, out, length) }
    }
}
internal fun copyExactly(input: InputStream, out: OutputStream, length: Long) {
    val buf = ByteArray(32 * 1024)
    var left = length
    while (left > 0) {
        val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
        if (n < 0) throw EOFException()
        out.write(buf, 0, n)
        left -= n
    }
}
internal fun File.openAt(offset: Long): FileInputStream = inputStream().also { it.channel.position(offset) }
private fun InputStream.skipExactly(length: Long) {
    var left = length
    while (left > 0) {
        val n = skip(left)
        if (n > 0) left -= n else if (read() < 0) throw EOFException() else left--
    }
}

class LocalMediaStreamServer {
    private data class Stream(val name: String, val mime: String, val size: Long, val open: (Long, Long) -> InputStream)
    private val streams = ConcurrentHashMap<String, Stream>()
    private val listener = HttpListener(::serve)
    val port get() = listener.port.value

    @Synchronized fun registerStream(name: String, mimeType: String, contentLength: Long, openRange: (Long, Long) -> InputStream): String {
        require(contentLength >= 0 && mimeType.isNotBlank() && mimeType.all { it.code in 32..126 })
        val port = listener.start("127.0.0.1", 0)
        val token = secret()
        val encoded = encode(name)
        streams[token] = Stream(encoded, mimeType, contentLength, openRange)
        return "http://127.0.0.1:$port/stream/$token/$encoded"
    }
    fun registerZipEntry(zipFile: File, entryPath: String, mimeType: String): String {
        val size = ZipFile(zipFile).use { requireNotNull(it.getEntry(entryPath)).size }
        return registerStream(entryPath.substringAfterLast('/'), mimeType, size) { offset, _ ->
            val zip = ZipFile(zipFile)
            try {
                val input = zip.getInputStream(requireNotNull(zip.getEntry(entryPath)))
                input.skipExactly(offset)
                object : FilterInputStream(input) {
                    override fun close() { try { super.close() } finally { zip.close() } }
                }
            } catch (e: Exception) { zip.close(); throw e }
        }
    }
    private fun serve(req: Request): Reply {
        if (req.method !in setOf("GET", "HEAD")) throw HttpError(405, "GET or HEAD required")
        val parts = req.path.split('/', limit = 4)
        if (parts.size != 4 || parts[1] != "stream") missing()
        val stream = streams[parts[2]]?.takeIf { it.name == parts[3] } ?: missing()
        return rangeReply(req, stream.size, stream.mime, stream.open)
    }
    fun unregister(token: String) { streams.remove(token) }
    @Synchronized fun stop() { listener.stop(); streams.clear() }
}
