package com.galiais.agent.engine.fs

import com.galiais.agent.engine.EnvSshRepository
import com.galiais.agent.engine.SshHostConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.xml.parsers.DocumentBuilderFactory

private fun segments(path: String): List<String> = path.split('/').filter(String::isNotEmpty).onEach {
    require(it != "." && it != ".." && it.none { c -> c in "\u0000\r\n" }) { "Invalid remote path" }
}

private fun childName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." &&
    name.none { it in "/\u0000\r\n" }

private fun joinPath(vararg paths: String) = paths.flatMap(::segments).joinToString("/", prefix = "/")
private fun RemoteMountConfig.remote(path: String) = joinPath(basePath, path)
private fun RemoteMountConfig.endpointUri(): URI {
    val scheme = if (useTls) "https" else "http"
    val uri = URI(if ("://" in endpoint) endpoint else "$scheme://$endpoint")
    require(uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null)
    return uri
}

private fun encodePart(value: String) = buildString {
    val hex = "0123456789ABCDEF"
    for (byte in value.toByteArray()) {
        val n = byte.toInt() and 255
        val c = n.toChar()
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~") append(c)
        else append('%').append(hex[n / 16]).append(hex[n % 16])
    }
}

private fun decodePart(value: String): String = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
private fun wirePath(path: String) = path.split('/').joinToString("/", transform = ::encodePart)
private val awsTime = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US).withZone(ZoneOffset.UTC)
private val emptyHash = MessageDigest.getInstance("SHA-256").digest().toFsHex()
private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toFsHex()

private fun xmlRoot(xml: String): Element {
    require(!xml.contains("<!DOCTYPE", ignoreCase = true)) { "DTD is disabled" }
    val builder = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
    builder.setEntityResolver { _, _ -> throw IOException("External entities disabled") }
    return builder.parse(InputSource(StringReader(xml))).documentElement
}

private fun Element.children(name: String): List<Element> = (0 until childNodes.length).mapNotNull {
    (childNodes.item(it) as? Element)?.takeIf { child -> child.localName == name }
}
private fun Element.field(name: String): String? = children(name).firstOrNull()?.textContent

private fun httpDate(raw: String?): Long = runCatching {
    ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
}.getOrDefault(0)
private fun instant(raw: String?): Long = runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0)

private fun Socket.secure(host: String): Socket {
    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(this, host, port, true) as SSLSocket
    ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
    ssl.startHandshake()
    return ssl
}

private fun socket(host: String, port: Int): Socket {
    val socket = Socket()
    try {
        socket.connect(InetSocketAddress(host, port), 15000)
        socket.soTimeout = 60000
        return socket
    } catch (e: Exception) {
        socket.close()
        throw e
    }
}

private class LimitedInput(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
    override fun read(): Int {
        if (remaining == 0L) return -1
        return super.read().also { if (it >= 0) remaining-- }
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining == 0L) return -1
        return super.read(b, off, minOf(len.toLong(), remaining).toInt()).also { if (it > 0) remaining -= it }
    }
    override fun skip(n: Long) = super.skip(minOf(n, remaining)).also { remaining -= it }
    override fun markSupported() = false
    override fun reset(): Unit = throw IOException("Stream cannot be reset")
}

private fun InputStream.onClose(action: () -> Unit) = object : FilterInputStream(this) {
    override fun close() { try { super.close() } finally { action() } }
}

private fun transfer(input: InputStream, output: OutputStream, total: Long, progress: (Long, Long) -> Unit): Long {
    val buffer = ByteArray(65536)
    var done = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        output.write(buffer, 0, n)
        done += n
        progress(done, total)
    }
    if (total >= 0 && done != total) throw EOFException("Expected $total bytes, received $done")
    return done
}

private data class HttpResult(val status: Int, val headers: Map<String, String>, val body: InputStream) : Closeable {
    override fun close() = body.close()
}

private class HttpError(val status: Int) : IOException("HTTP $status")

/** The platform URLConnection has a method allowlist. Send DAV extension verbs as HTTP/1.0
 * with connection-close framing. GET/PUT and all S3 requests use the platform HTTP stack. */
private fun davCommand(uri: URI, method: String, headers: Map<String, String>): String {
    val secure = uri.scheme == "https"
    val port = if (uri.port > 0) uri.port else if (secure) 443 else 80
    return socket(uri.host, port).use { plain ->
        (if (secure) plain.secure(uri.host) else plain).use { conn ->
            val request = buildString {
                append("$method ${uri.rawPath} HTTP/1.0\r\nHost: ${uri.rawAuthority}\r\nConnection: close\r\nContent-Length: 0\r\n")
                headers.forEach { (k, v) -> require(v.none { it in "\r\n" }); append("$k: $v\r\n") }
                append("\r\n")
            }
            conn.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            val input = conn.getInputStream().buffered()
            val status = protocolLine(input).substringAfter(' ').substringBefore(' ').toInt()
            if (status !in 200..299) throw HttpError(status)
            var line = protocolLine(input)
            var chunked = false
            var length: Long? = null
            while (line.isNotEmpty()) {
                when (line.substringBefore(':').lowercase()) {
                    "transfer-encoding" -> chunked = line.substringAfter(':').trim().equals("chunked", true)
                    "content-length" -> length = line.substringAfter(':').trim().toLong()
                }
                line = protocolLine(input)
            }
            val output = ByteArrayOutputStream()
            if (chunked) {
                while (true) {
                    val chunk = protocolLine(input).substringBefore(';').toLong(16)
                    require(chunk >= 0)
                    if (chunk == 0L) break
                    transfer(LimitedInput(input, chunk), output, chunk) { _, _ -> }
                    require(protocolLine(input).isEmpty())
                }
            } else transfer(if (length == null) input else LimitedInput(input, length), output, length ?: -1) { _, _ -> }
            output.toString("UTF-8")
        }
    }
}

private fun protocolLine(input: InputStream): String {
    val out = ByteArrayOutputStream()
    while (out.size() < 65536) {
        when (val byte = input.read()) {
            -1 -> throw EOFException("Incomplete protocol line")
            10 -> return out.toString("UTF-8").removeSuffix("\r")
            else -> out.write(byte)
        }
    }
    throw IOException("Protocol line is too long")
}

class RemoteVfsClient(private val sshRepository: EnvSshRepository? = null, private val tempDir: File? = null) {
    companion object {
        internal fun parseWebDavPropfindXml(xml: String, requestPath: String): List<RemoteFileEntry> {
            val parent = joinPath(requestPath)
            return xmlRoot(xml).children("response").mapNotNull { response ->
                val href = response.field("href")?.trim() ?: return@mapNotNull null
                val uri = URI(href)
                val path = if (uri.path.startsWith('/')) joinPath(uri.path) else joinPath(parent, uri.path)
                if (path == parent || path.substringBeforeLast('/').ifEmpty { "/" } != parent) return@mapNotNull null
                val props = response.children("propstat").filter {
                    it.field("status")?.substringAfter(' ')?.take(3)?.toIntOrNull() in 200..299
                }.flatMap { it.children("prop") }
                if (props.isEmpty()) return@mapNotNull null
                fun field(name: String) = props.firstNotNullOfOrNull { it.field(name) }
                val directory = props.any { it.children("resourcetype").any { type -> type.children("collection").isNotEmpty() } }
                RemoteFileEntry(path, path.substringAfterLast('/'), directory, field("getcontentlength")?.toLongOrNull() ?: 0,
                    httpDate(field("getlastmodified")), field("getcontenttype").orEmpty())
            }
        }

        internal fun parseS3ListObjectsXml(xml: String): List<RemoteFileEntry> = s3Entries(xmlRoot(xml))

        private fun s3Entries(root: Element): List<RemoteFileEntry> {
            val prefix = root.field("Prefix").orEmpty()
            return buildList {
                for (node in root.children("CommonPrefixes") + root.children("Contents")) {
                    val key = node.field("Key") ?: node.field("Prefix") ?: continue
                    if (!key.startsWith(prefix) || key == prefix) continue
                    val path = "/" + key.trimEnd('/')
                    val name = path.substringAfterLast('/')
                    if (!childName(name)) continue
                    add(RemoteFileEntry(path, name, key.endsWith('/'), node.field("Size")?.toLongOrNull() ?: 0,
                        instant(node.field("LastModified"))))
                }
            }.distinctBy { it.path }
        }

        internal fun signAwsV4(method: String, uri: URI, headers: Map<String, String>, payloadHash: String,
                               accessKey: String, secretKey: String, region: String, timestamp: String): Map<String, String> {
            val fields = headers.mapKeys { it.key.lowercase(Locale.ROOT) }.toMutableMap()
            fields["host"] = uri.rawAuthority
            fields["x-amz-date"] = timestamp
            fields["x-amz-content-sha256"] = payloadHash
            val sorted = fields.toSortedMap()
            val canonicalHeaders = sorted.entries.joinToString("") { (k, v) -> "$k:${v.trim().replace(Regex("\\s+"), " ")}\n" }
            val signed = sorted.keys.joinToString(";")
            val query = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.map {
                encodePart(decodePart(it.substringBefore('='))) + "=" + encodePart(decodePart(it.substringAfter('=', "")))
            }.sortedWith(compareBy<String> { it.substringBefore('=') }.thenBy { it.substringAfter('=') }).joinToString("&")
            val path = uri.rawPath.ifEmpty { "/" }.split('/').joinToString("/") { encodePart(decodePart(it)) }
            val canonical = listOf(method, path, query, canonicalHeaders, signed, payloadHash).joinToString("\n")
            val day = timestamp.take(8)
            val scope = "$day/$region/s3/aws4_request"
            fun hmac(key: ByteArray, text: String): ByteArray = Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal(text.toByteArray())
            }
            val key = listOf(day, region, "s3", "aws4_request").fold(("AWS4" + secretKey).toByteArray(), ::hmac)
            val signature = hmac(key, "AWS4-HMAC-SHA256\n$timestamp\n$scope\n${sha256(canonical)}").toFsHex()
            fields["Authorization"] = "AWS4-HMAC-SHA256 Credential=$accessKey/$scope,SignedHeaders=$signed,Signature=$signature"
            return fields
        }

        private val unixList = Regex("""^([bcdlps-])\S*\s+\d+\s+\S+\s+\S+\s+(\d+)\s+([A-Za-z]{3})\s+(\d+)\s+(\d{4}|\d\d:\d\d)\s+(.+)$""")
        private val dosList = Regex("""^(\d\d-\d\d-\d\d(?:\d\d)?)\s+(\d{1,2}:\d\d[AP]M)\s+(<DIR>|\d+)\s+(.+)$""", RegexOption.IGNORE_CASE)
        internal fun parseFtpListLine(line: String, parentPath: String = "/"): RemoteFileEntry? {
            fun entry(name: String, dir: Boolean, size: Long, time: Long) = if (childName(name))
                RemoteFileEntry(joinPath(parentPath, name), name, dir, size, time) else null
            val facts = line.substringBefore(' ')
            if ('=' in facts && facts.endsWith(';')) {
                val attrs = facts.trimEnd(';').split(';').associate { it.substringBefore('=').lowercase() to it.substringAfter('=') }
                val type = attrs["type"]?.lowercase() ?: return null
                if (type in setOf("cdir", "pdir")) return null
                val ms = runCatching { LocalDateTime.parse(attrs["modify"]?.take(14),
                    DateTimeFormatter.ofPattern("yyyyMMddHHmmss")).toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrDefault(0)
                return entry(line.substringAfter(' '), type == "dir", attrs["size"]?.toLongOrNull() ?: 0, ms)
            }
            unixList.matchEntire(line)?.let {
                val (kind, size, month, day, stamp, raw) = it.destructured
                val now = LocalDateTime.now()
                val ms = runCatching {
                    val hour = if (':' in stamp) stamp else "00:00"
                    val year = if (':' in stamp) now.year.toString() else stamp
                    val fmt = DateTimeFormatter.ofPattern("MMM d yyyy HH:mm", Locale.US)
                    var date = LocalDateTime.parse("$month $day $year $hour", fmt)
                    if (':' in stamp && date > now.plusDays(1)) date = date.minusYears(1)
                    date.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                }.getOrDefault(0)
                return entry(if (kind == "l") raw.substringBefore(" -> ") else raw, kind == "d", size.toLong(), ms)
            }
            return dosList.matchEntire(line)?.let {
                val (date, time, size, name) = it.destructured
                val fmt = DateTimeFormatter.ofPattern(if (date.length == 8) "MM-dd-yy h:mma" else "MM-dd-yyyy h:mma", Locale.US)
                val ms = runCatching { LocalDateTime.parse("$date $time", fmt).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrDefault(0)
                entry(name, size.equals("<DIR>", true), size.toLongOrNull() ?: 0, ms)
            }
        }
    }

private fun url(m: RemoteMountConfig, path: String, bucketRoot: Boolean = false, query: Map<String, String> = emptyMap()): URI {
        val ep = m.endpointUri()
        require(ep.scheme in setOf("http", "https"))
        val s3 = m.protocol == RemoteProtocol.S3
        if (s3) require(m.bucket.isNotBlank() && childName(m.bucket))
        val host = if (s3 && !m.pathStyle) "${m.bucket}.${ep.host}" else ep.host
        val port = if (ep.port > 0) ep.port else m.port
        val default = if (ep.scheme == "https") 443 else 80
        val authority = URI(ep.scheme, null, host, if (port == default) -1 else port, null, null, null)
        val bucket = if (s3 && m.pathStyle) m.bucket else ""
        val full = joinPath(ep.path, bucket, if (bucketRoot) "" else m.remote(path))
        val suffix = if (path.endsWith('/') && !full.endsWith('/') && !bucketRoot) "/" else ""
        val params = query.entries.joinToString("&") { (k, v) -> encodePart(k) + "=" + encodePart(v) }
        return URI(authority.toString() + wirePath(full) + suffix + if (params.isEmpty()) "" else "?$params")
    }

    private fun basic(m: RemoteMountConfig): Map<String, String> {
        if (m.username.isEmpty() && m.password.isEmpty()) return emptyMap()
        val credentials = Base64.getEncoder().encodeToString("${m.username}:${m.password}".toByteArray())
        return mapOf("Authorization" to "Basic $credentials")
    }

    private fun http(m: RemoteMountConfig, method: String, uri: URI, extra: Map<String, String> = emptyMap(),
                     file: File? = null, progress: (Long, Long) -> Unit = { _, _ -> }): HttpResult {
        val headers = if (m.protocol == RemoteProtocol.S3) {
            signAwsV4(method, uri, extra, file?.let(TextCodec::sha256File) ?: emptyHash, m.username, m.password,
                m.region, awsTime.format(Instant.now()))
        } else basic(m) + extra
        val conn = uri.toURL().openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = false
            conn.requestMethod = method
            conn.setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (k, v) -> if (!k.equals("host", true)) conn.setRequestProperty(k, v) }
            if (method == "PUT") {
                val size = file?.length() ?: 0
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(size)
                conn.outputStream.use { out -> file?.inputStream()?.use { transfer(it, out, size, progress) } }
            }
            val code = conn.responseCode
            if (code !in 200..299) throw HttpError(code)
            val fields = buildMap {
                conn.headerFields.forEach { (key, values) -> if (key != null) put(key.lowercase(Locale.ROOT), values.first()) }
            }
            return HttpResult(code, fields, conn.inputStream.onClose(conn::disconnect))
        } catch (e: Exception) {
            conn.disconnect()
            throw e
        }
    }

    private fun s3List(m: RemoteMountConfig, path: String): List<RemoteFileEntry> {
        val prefix = m.remote(path).trim('/') .let { if (it.isEmpty()) "" else "$it/" }
        val params = mutableMapOf("list-type" to "2", "delimiter" to "/", "prefix" to prefix)
        val seen = mutableSetOf<String>()
        return buildList {
            do {
                val root = http(m, "GET", url(m, "/", true, params)).use { xmlRoot(it.body.bufferedReader().readText()) }
                require(root.localName == "ListBucketResult") { "Invalid S3 listing" }
                for (entry in s3Entries(root)) add(entry.copy(path = joinPath(path, entry.name)))
                if (root.field("IsTruncated") != "true") break
                val token = requireNotNull(root.field("NextContinuationToken"))
                check(seen.add(token)) { "Repeated S3 continuation token" }
                params["continuation-token"] = token
            } while (true)
        }
    }

    private fun davList(m: RemoteMountConfig, path: String): List<RemoteFileEntry> {
        val uri = url(m, path.trimEnd('/') + "/")
        val xml = davCommand(uri, "PROPFIND", basic(m) + ("Depth" to "1"))
        return parseWebDavPropfindXml(xml, uri.path).map { it.copy(path = joinPath(path, it.name)) }
    }

    private suspend fun <T> withSsh(m: RemoteMountConfig, block: suspend (EnvSshRepository, SshHostConfig) -> T): T {
        val repo = requireNotNull(sshRepository) { "SFTP requires EnvSshRepository" }
        val linked = m.sshHostId
        if (!linked.isNullOrBlank()) return block(repo, requireNotNull(repo.sshHosts.value.find { it.id == linked }) { "SSH host not found" })
        val ep = m.endpointUri()
        val host = SshHostConfig(id = java.util.UUID.randomUUID().toString(), alias = m.name, name = m.name,
            host = ep.host, port = ep.port.takeIf { it > 0 } ?: m.port, user = m.username,
            authType = if (m.password.isEmpty()) "key" else "password", keyName = if (m.password.isEmpty()) "id_ed25519" else "")
        repo.nativeSsh.putEphemeralPassword(host.id, m.password)
        return try { block(repo, host) } finally { repo.nativeSftp.closeHost(host.id) }
    }

    suspend fun list(mount: RemoteMountConfig, path: String): List<RemoteFileEntry> = withContext(Dispatchers.IO) {
        when (mount.protocol) {
            RemoteProtocol.WEBDAV -> davList(mount, path)
            RemoteProtocol.S3 -> s3List(mount, path)
            RemoteProtocol.FTP -> FtpSession(mount).use { it.list(mount.remote(path), path) }
            RemoteProtocol.SFTP -> withSsh(mount) { repo, host ->
                repo.sftpList(host, mount.remote(path)).second.map { entry ->
                    require(childName(entry.name))
                    val ms = runCatching { LocalDateTime.parse(entry.modified, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrDefault(0)
                    RemoteFileEntry(joinPath(path, entry.name), entry.name, entry.directory, entry.size, ms)
                }
            }
        }
    }

    private fun s3Head(m: RemoteMountConfig, path: String): Map<String, String> =
        http(m, "HEAD", url(m, path)).use { it.headers }

    suspend fun headObject(mount: RemoteMountConfig, path: String): RemoteFileEntry = withContext(Dispatchers.IO) {
        require(mount.protocol == RemoteProtocol.S3)
        val headers = s3Head(mount, path)
        RemoteFileEntry(path, path.trimEnd('/').substringAfterLast('/'), path.endsWith('/'),
            headers["content-length"]?.toLongOrNull() ?: -1, httpDate(headers["last-modified"]), headers["content-type"].orEmpty())
    }

    suspend fun readBytes(mount: RemoteMountConfig, path: String, maxBytes: Int): ByteArray = withContext(Dispatchers.IO) {
        require(maxBytes >= 0)
        openRangeInputStream(mount, path, 0, maxBytes.toLong()).use { it.readBytes() }
    }

    suspend fun openRangeInputStream(mount: RemoteMountConfig, remotePath: String, offset: Long, length: Long): InputStream =
        withContext(Dispatchers.IO) {
            require(offset >= 0 && length >= 0)
            if (length == 0L) return@withContext ByteArrayInputStream(byteArrayOf())
            val stream = when (mount.protocol) {
                RemoteProtocol.FTP -> {
                    val ftp = FtpSession(mount)
                    try { ftp.retrieve(mount.remote(remotePath), offset).onClose(ftp::close) }
                    catch (e: Exception) { ftp.close(); throw e }
                }
                RemoteProtocol.SFTP -> {
                    // NativeSftpClient publishes whole downloads atomically. Spool to disk to bound heap usage.
                    val temp = File.createTempFile(".sftp-range-", ".tmp", tempDir)
                    try {
                        downloadToFile(mount, remotePath, temp)
                        temp.inputStream().apply { channel.position(offset) }.onClose { temp.delete() }
                    } catch (e: Exception) { temp.delete(); throw e }
                }
                else -> httpRange(mount, remotePath, offset, length)
            }
            LimitedInput(stream, length)
        }

    private fun httpRange(m: RemoteMountConfig, path: String, offset: Long, length: Long): InputStream {
        val end = offset + minOf(length - 1, Long.MAX_VALUE - offset)
        val result = try { http(m, "GET", url(m, path), mapOf("Range" to "bytes=$offset-$end")) }
        catch (e: HttpError) { if (e.status == 416) return ByteArrayInputStream(byteArrayOf()) else throw e }
        try {
            if (result.status == 206) {
                check(result.headers["content-range"]?.startsWith("bytes $offset-") == true) { "Invalid HTTP range" }
            } else {
                var left = offset
                while (left > 0) {
                    val skipped = result.body.skip(left)
                    if (skipped > 0) left -= skipped else if (result.body.read() == -1) break else left--
                }
            }
            return result.body
        } catch (e: Exception) { result.close(); throw e }
    }

    suspend fun downloadToFile(mount: RemoteMountConfig, remotePath: String, destFile: File,
                               onProgress: (Long, Long) -> Unit = { _, _ -> }): File = withContext(Dispatchers.IO) {
        when (mount.protocol) {
            RemoteProtocol.SFTP -> withSsh(mount) { repo, host ->
                val path = mount.remote(remotePath)
                val size = repo.sftpList(host, path.substringBeforeLast('/').ifEmpty { "/" }).second
                    .find { it.name == path.substringAfterLast('/') }?.size ?: -1
                repo.nativeSftp.downloadFile(host, repo.sshHosts.value, path, destFile) { pct ->
                    onProgress(if (size >= 0) size * pct / 100 else 0, size)
                }
            }
            RemoteProtocol.FTP -> writeFsAtomically(destFile) { stage ->
                FtpSession(mount).use { ftp -> ftp.retrieve(mount.remote(remotePath), 0).use { input ->
                    stage.outputStream().use { transfer(input, it, -1, onProgress) }
                } }
            }
            else -> writeFsAtomically(destFile) { stage ->
                http(mount, "GET", url(mount, remotePath)).use { response ->
                    stage.outputStream().use { transfer(response.body, it, response.headers["content-length"]?.toLongOrNull() ?: -1, onProgress) }
                }
            }
        }
        destFile
    }

    suspend fun uploadFromFile(mount: RemoteMountConfig, localFile: File, remotePath: String,
                               onProgress: (Long, Long) -> Unit = { _, _ -> }): Unit = withContext(Dispatchers.IO) {
        require(localFile.isFile && segments(remotePath).isNotEmpty())
        val path = mount.remote(remotePath)
        when (mount.protocol) {
            RemoteProtocol.SFTP -> withSsh(mount) { repo, host ->
                val name = path.substringAfterLast('/')
                val dir = if (name == localFile.name) null else
                    (tempDir?.let { Files.createTempDirectory(it.toPath(), ".sftp-upload-") } ?: Files.createTempDirectory(".sftp-upload-")).toFile()
                val file = dir?.let { File(it, name) } ?: localFile
                try {
                    if (dir != null) localFile.copyTo(file)
                    val size = file.length()
                    repo.nativeSftp.uploadFile(host, repo.sshHosts.value, file, path.substringBeforeLast('/')) { onProgress(size * it / 100, size) }
                } finally { if (dir != null) { file.delete(); dir.delete() } }
            }
            RemoteProtocol.FTP -> FtpSession(mount).use { it.upload(path, localFile, onProgress) }
            else -> http(mount, "PUT", url(mount, remotePath), file = localFile, progress = onProgress).close()
        }
        Unit
    }

    suspend fun mkdir(mount: RemoteMountConfig, path: String): Unit = withContext(Dispatchers.IO) {
        require(segments(path).isNotEmpty())
        when (mount.protocol) {
            RemoteProtocol.SFTP -> withSsh(mount) { repo, host -> repo.sftpMkdir(host, mount.remote(path)) }
            RemoteProtocol.FTP -> FtpSession(mount).use { it.expect("MKD ${mount.remote(path)}", 2) }
            RemoteProtocol.WEBDAV -> davCommand(url(mount, path), "MKCOL", basic(mount))
            RemoteProtocol.S3 -> http(mount, "PUT", url(mount, path.trimEnd('/') + "/")).close()
        }
        Unit
    }

    suspend fun delete(mount: RemoteMountConfig, path: String, isDirectory: Boolean): Unit = withContext(Dispatchers.IO) {
        require(segments(path).isNotEmpty())
        when (mount.protocol) {
            RemoteProtocol.SFTP -> withSsh(mount) { repo, host -> repo.sftpDelete(host, mount.remote(path), isDirectory) }
            RemoteProtocol.FTP -> FtpSession(mount).use { it.expect("${if (isDirectory) "RMD" else "DELE"} ${mount.remote(path)}", 2) }
            else -> {
                val key = if (isDirectory) path.trimEnd('/') + "/" else path
                if (isDirectory && mount.protocol == RemoteProtocol.S3) check(s3List(mount, key).isEmpty()) { "Directory is not empty" }
                http(mount, "DELETE", url(mount, key)).close()
            }
        }
        Unit
    }

    suspend fun rename(mount: RemoteMountConfig, oldPath: String, newName: String): Unit = withContext(Dispatchers.IO) {
        require(segments(oldPath).isNotEmpty() && childName(newName))
        val old = joinPath(oldPath)
        val dest = joinPath(old.substringBeforeLast('/'), newName)
        if (old == dest) return@withContext
        when (mount.protocol) {
            RemoteProtocol.SFTP -> withSsh(mount) { repo, host -> repo.sftpRename(host, mount.remote(old), newName) }
            RemoteProtocol.FTP -> FtpSession(mount).use {
                it.expect("RNFR ${mount.remote(old)}", 3)
                it.expect("RNTO ${mount.remote(dest)}", 2)
            }
            RemoteProtocol.WEBDAV -> davCommand(url(mount, old), "MOVE", basic(mount) +
                mapOf("Destination" to url(mount, dest).toASCIIString(), "Overwrite" to "F"))
            RemoteProtocol.S3 -> renameS3(mount, old, dest)
        }
        Unit
    }

    private fun renameS3(m: RemoteMountConfig, old: String, dest: String) {
        val keys = try {
            s3Head(m, old)
            listOf(old)
        } catch (e: HttpError) {
            if (e.status != 404) throw e
            s3Subtree(m, old)
        }
        for (key in keys) {
            val target = dest + key.removePrefix(old)
            val source = "/" + encodePart(m.bucket) + wirePath(m.remote(key)) + if (key.endsWith('/')) "/" else ""
            val result = http(m, "PUT", url(m, target), mapOf("x-amz-copy-source" to source)).use {
                xmlRoot(it.body.bufferedReader().readText())
            }
            check(result.localName == "CopyObjectResult" && result.field("ETag") != null) { "S3 copy failed" }
        }
        keys.forEach { http(m, "DELETE", url(m, it)).close() }
    }

    private fun s3Subtree(m: RemoteMountConfig, path: String): List<String> {
        val pending = java.util.ArrayDeque<String>()
        pending.add(path)
        val keys = mutableListOf<String>()
        while (pending.isNotEmpty()) {
            val folder = pending.removeFirst()
            try { s3Head(m, "$folder/"); keys.add("$folder/") } catch (e: HttpError) { if (e.status != 404) throw e }
            for (entry in s3List(m, folder)) {
                if (entry.isDirectory) pending.add(entry.path) else keys.add(entry.path)
            }
        }
        check(keys.isNotEmpty()) { "Missing S3 object" }
        return keys
    }

    suspend fun testConnection(mount: RemoteMountConfig): Result<String> = try {
        val count = list(mount, "/").size
        Result.success("${mount.protocol.label}: $count")
    } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
}

private class FtpError(val code: Int) : IOException("FTP $code")

private class FtpSession(mount: RemoteMountConfig) : Closeable {
    private val endpoint = mount.endpointUri()
    private val host = endpoint.host
    private val port = endpoint.port.takeIf { it > 0 } ?: mount.port
    private val tls = mount.useTls || endpoint.scheme == "ftps"
    private var control = socket(host, port)
    private var input = control.getInputStream().buffered()

    init {
        try {
            val implicit = tls && port == 990
            if (implicit) protectControl()
            checkReply(reply(), 2)
            if (tls && !implicit) { expect("AUTH TLS", 2); protectControl() }
            val user = command("USER " + mount.username.ifEmpty { "anonymous" })
            if (user.first == 331) expect("PASS " + mount.password, 2) else checkReply(user, 2)
            if (tls) { expect("PBSZ 0", 2); expect("PROT P", 2) }
            expect("TYPE I", 2)
        } catch (e: Exception) { close(); throw e }
    }

    private fun protectControl() {
        control = control.secure(host)
        input = control.getInputStream().buffered()
    }

    private fun reply(): Pair<Int, String> {
        val line = protocolLine(input)
        val code = line.take(3).toInt()
        if (line.getOrNull(3) == '-') {
            var tail: String
            do { tail = protocolLine(input) } while (!tail.startsWith("$code "))
            return code to tail
        }
        return code to line
    }

    private fun command(cmd: String): Pair<Int, String> {
        require(cmd.none { it in "\r\n\u0000" })
        control.getOutputStream().write((cmd + "\r\n").toByteArray())
        return reply()
    }

    private fun checkReply(response: Pair<Int, String>, group: Int): String {
        if (response.first / 100 != group) throw FtpError(response.first)
        return response.second
    }

    fun expect(cmd: String, group: Int) = checkReply(command(cmd), group)

    private fun passivePort(): Int {
        val epsv = command("EPSV")
        if (epsv.first == 229) {
            val value = epsv.second.substringAfter('(').substringBefore(')')
            val fields = value.split(value.first())
            require(fields.size == 5)
            return fields[3].toInt().also { require(it in 1..65535) }
        }
        val pasv = expect("PASV", 2)
        val parts = Regex("""(\d{1,3},){5}\d{1,3}""").find(pasv)?.value?.split(',')?.map(String::toInt)
        require(parts != null && parts.all { it in 0..255 })
        // NAT servers often advertise a private address. Always use the control peer.
        return parts[4] * 256 + parts[5]
    }

    private fun dataSocket(cmd: String, offset: Long = 0): Socket {
        val data = socket(control.inetAddress.hostAddress ?: host, passivePort())
        try {
            if (offset > 0) expect("REST $offset", 3)
            expect(cmd, 1)
            return if (tls) data.secure(host) else data
        } catch (e: Exception) { data.close(); throw e }
    }

    fun list(path: String, virtual: String): List<RemoteFileEntry> {
        val data = try { dataSocket("MLSD $path") } catch (e: FtpError) {
            if (e.code !in setOf(500, 501, 502, 504)) throw e
            dataSocket("LIST $path")
        }
        val entries = data.use { sock -> sock.getInputStream().bufferedReader().useLines { lines ->
            lines.mapNotNull { RemoteVfsClient.parseFtpListLine(it, virtual) }.toList()
        } }
        checkReply(reply(), 2)
        return entries
    }

    fun retrieve(path: String, offset: Long): InputStream {
        val data = dataSocket("RETR $path", offset)
        return object : FilterInputStream(data.getInputStream()) {
            private var finished = false
            private fun verify(n: Int): Int {
                if (n == -1 && !finished) {
                    finished = true
                    data.close()
                    checkReply(reply(), 2)
                }
                return n
            }
            override fun read() = if (finished) -1 else verify(super.read())
            override fun read(b: ByteArray, off: Int, len: Int) = if (finished) -1 else verify(super.read(b, off, len))
            override fun close() = data.close()
        }
    }

    fun upload(path: String, file: File, progress: (Long, Long) -> Unit) {
        dataSocket("STOR $path").use { data ->
            file.inputStream().use { transfer(it, data.getOutputStream(), file.length(), progress) }
        }
        checkReply(reply(), 2)
    }

    override fun close() = control.close()
}
