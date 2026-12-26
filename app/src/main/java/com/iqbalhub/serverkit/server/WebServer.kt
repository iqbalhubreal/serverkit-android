package com.iqbalhub.serverkit.server

import android.net.Uri
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response.Status
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Options one server reads on every request, so toggles apply without a restart. */
class ServerOptions {
    @Volatile var cors = false          // off: other websites cannot read your files
    @Volatile var spa = false
    @Volatile var liveReload = true
    @Volatile var listing = true
    @Volatile var coi = false
    /** Password other devices must enter; empty = none. Requests from this phone never need it. */
    @Volatile var pin = ""
}

typealias RequestLogger = (method: String, path: String, status: Int, ms: Long, bytes: Long, remote: String) -> Unit

/**
 * A small static file server.
 *  - GET / HEAD / OPTIONS, Range requests (video seeking), index.html, folder listings
 *  - optional CORS, Cross-Origin Isolation (COOP/COEP for SharedArrayBuffer/WASM threads)
 *  - optional per-folder serverkit.json (headers, redirects, mimeTypes, cors/spa/coi overrides)
 *  - single-page-app fallback, live reload (Server-Sent Events)
 *  - blocks dotfiles (except /.well-known), serverkit.json, and Python bytecode/source files
 *  - rejects ".." paths; only reads files that belong to [source]
 *  - rejects unknown Host names (DNS rebinding) and cross-site writes; asks other devices for a PIN
 */
class WebServer(
    hostname: String?,
    port: Int,
    private val source: Source,
    private val options: ServerOptions,
    private val python: PythonBackend? = null,
    private val tempDir: File = File(System.getProperty("java.io.tmpdir") ?: "."),
    private val log: RequestLogger
) : NanoHTTPD(hostname, port) {

    private class Reply(val resp: Response, val bytes: Long = 0)

    private class RedirectRule(val target: String, val status: Int)

    private class FolderConfig(
        val headers: Map<String, String> = emptyMap(),
        val redirects: Map<String, RedirectRule> = emptyMap(),
        val mimeTypes: Map<String, String> = emptyMap(),
        val cors: Boolean? = null,
        val spa: Boolean? = null,
        val coi: Boolean? = null,
        val allowDataFiles: Boolean = false
    )

    private class PayloadTooLargeException : RuntimeException("Request body too large")

    @Volatile private var cachedConfig = FolderConfig()
    @Volatile private var lastConfigCheck = 0L
    @Volatile private var lastConfigError = ""

    private val sessionToken = UUID.randomUUID().toString().replace("-", "")
    private class Failures(var count: Int = 0, var blockedUntil: Long = 0)
    private val failures = ConcurrentHashMap<String, Failures>()

    // Shared by every open tab, so several of them do not each rescan the folder.
    private val signatureLock = Any()
    private var signatureValue = 0L
    private var signatureAt = 0L

    private fun signature(): Long? = synchronized(signatureLock) {
        val now = System.currentTimeMillis()
        if (now - signatureAt >= signatureTtl()) {
            signatureValue = runCatching { source.signature() }.getOrNull() ?: return null
            signatureAt = System.currentTimeMillis()
        }
        signatureValue
    }

    // Picked folders are listed through Android's document provider, which is much slower than files.
    private fun signatureTtl() = if (source is TreeSource) 3000L else 1000L

    // NanoHTTPD gzips every text/* response. That buffers the live-reload event stream forever
    // and corrupts byte ranges, so both are sent as they are.
    override fun useGzipWhenAccepted(r: Response): Boolean =
        r.mimeType?.startsWith("text/event-stream") != true &&
            r.status.requestStatus != 206 &&
            r.getHeader("content-encoding") == null &&
            super.useGzipWhenAccepted(r)

    /** Lets a WSGI app answer with any status code, not just the ones NanoHTTPD knows. */
    private class CodeStatus(private val code: Int, private val reason: String) : Response.IStatus {
        override fun getRequestStatus() = code
        override fun getDescription() = "$code $reason"
    }

    override fun serve(session: IHTTPSession): Response {
        val started = System.currentTimeMillis()
        val path = session.uri ?: "/"
        val isInternal = path.startsWith(INTERNAL)
        val cfg = folderConfig()
        var cookie: String? = null
        var consumedAuth = false
        val remote = session.remoteIpAddress ?: ""
        val corsEnabled = cfg.cors ?: options.cors

        var refused: Response? = null
        if (!hostAllowed(session.headers["host"])) {
            refused = text(Status.FORBIDDEN, "403 Unknown host name. Use the address shown in Serverkit.")
        } else if (!corsEnabled && isCrossSiteWrite(session)) {
            refused = text(Status.FORBIDDEN, "403 Cross-site request refused. Turn on CORS to allow it.")
        } else if (options.pin.isNotEmpty() && remote != "127.0.0.1" && remote != "::1") {
            val expected = "serverkit_$listeningPort=$sessionToken"
            val hasCookie = session.headers["cookie"]?.split(';')?.any { it.trim() == expected } == true
            if (!hasCookie) {
                refused = checkPin(session, remote)
                if (refused == null) {
                    cookie = "$expected; Path=/; HttpOnly; SameSite=Strict"
                    consumedAuth = true
                }
            }
        }

        val reply = if (refused != null) Reply(refused) else try {
            if (consumedAuth) session.headers.remove("authorization")
            handle(session, path, cfg)
        } catch (t: Throwable) {
            Reply(text(Status.INTERNAL_ERROR, "500 Server error\n${t.message ?: ""}"))
        }
        val resp = reply.resp
        // An unread request body would be mistaken for the next request on the same connection.
        if (session.method != Method.GET && session.method != Method.HEAD && resp.status.requestStatus >= 400) {
            resp.closeConnection(true)
        }
        if (corsEnabled) {
            addIfAbsent(resp, "Access-Control-Allow-Origin", "*")
            addIfAbsent(resp, "Access-Control-Allow-Methods",
                if (python != null) "GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS" else "GET, HEAD, OPTIONS")
            addIfAbsent(resp, "Access-Control-Allow-Headers", "*")
            addIfAbsent(resp, "Access-Control-Max-Age", "600")
        }
        val coiEnabled = cfg.coi ?: options.coi
        if (coiEnabled) {
            addIfAbsent(resp, "Cross-Origin-Opener-Policy", "same-origin")
            addIfAbsent(resp, "Cross-Origin-Embedder-Policy", "require-corp")
            addIfAbsent(resp, "Cross-Origin-Resource-Policy", if (corsEnabled) "cross-origin" else "same-origin")
        }
        cookie?.let { resp.addHeader(caseVariant("Set-Cookie", 1), it) }
        var hasCacheControl = resp.getHeader("cache-control") != null
        for ((k, v) in cfg.headers) {
            if (k.equals("cache-control", ignoreCase = true)) hasCacheControl = true
            resp.addHeader(k, v)
        }
        if (!hasCacheControl) {
            resp.addHeader("Cache-Control", "no-store")   // always fresh while testing
        }
        if (!isInternal) {
            val query = session.queryParameterString?.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: ""
            log(session.method.name, path + query, resp.status.requestStatus,
                System.currentTimeMillis() - started, reply.bytes, remote)
        }
        return resp
    }

    private fun addIfAbsent(resp: Response, name: String, value: String) {
        if (resp.getHeader(name) == null) resp.addHeader(name, value)
    }

    // ------------------------------------------------------------------ access control

    /**
     * A web page can point its own domain at this phone ("DNS rebinding") and then read the server.
     * That needs a domain name, so only localhost, IP addresses and .local names are accepted.
     */
    private fun hostAllowed(header: String?): Boolean {
        if (header.isNullOrBlank()) return true
        val h = header.trim().lowercase(Locale.US)
        val name = if (h.startsWith("[")) h.substringBefore(']') + "]" else h.substringBeforeLast(':')
        return name == "localhost" || name.startsWith("[") || name.endsWith(".local") || IPV4.matches(name)
    }

    private fun isCrossSiteWrite(session: IHTTPSession): Boolean {
        if (session.method == Method.GET || session.method == Method.HEAD || session.method == Method.OPTIONS) return false
        val origin = session.headers["origin"] ?: return false
        return !origin.substringAfter("://").equals(session.headers["host"], ignoreCase = true)
    }

    /** Returns null when the PIN is right, otherwise the response to send. */
    private fun checkPin(session: IHTTPSession, remote: String): Response? {
        val f = failures.getOrPut(remote) { Failures() }
        synchronized(f) {
            val now = System.currentTimeMillis()
            if (now < f.blockedUntil) return text(Status.FORBIDDEN, "403 Too many wrong PINs. Wait a minute.")
            val auth = session.headers["authorization"].orEmpty()
            if (auth.startsWith("Basic ", ignoreCase = true)) {
                val given = runCatching {
                    String(java.util.Base64.getDecoder().decode(auth.substring(6).trim()), Charsets.UTF_8)
                }.getOrDefault("").substringAfter(':')
                if (given == options.pin) {
                    f.count = 0
                    return null
                }
                if (++f.count >= MAX_PIN_TRIES) {
                    f.count = 0
                    f.blockedUntil = now + PIN_BLOCK_MS
                }
            }
        }
        val r = text(Status.UNAUTHORIZED, "401 Enter the PIN shown in Serverkit (any user name).")
        r.addHeader("WWW-Authenticate", "Basic realm=\"Serverkit PIN\", charset=\"UTF-8\"")
        return r
    }

    // ------------------------------------------------------------------ serverkit.json

    private fun folderConfig(): FolderConfig {
        val now = System.currentTimeMillis()
        if (now - lastConfigCheck < CONFIG_TTL_MS) return cachedConfig
        lastConfigCheck = now
        val parsed = runCatching {
            val node = source.resolve(listOf(CONFIG_FILE))?.takeIf { !it.isDir && it.size in 1..MAX_CONFIG_BYTES }
                ?: return@runCatching FolderConfig()
            val raw = source.open(node, 0, node.size).use { it.readBytes() }.toString(Charsets.UTF_8)
            val o = JSONObject(raw)

            val headers = LinkedHashMap<String, String>()
            o.optJSONObject("headers")?.let { h ->
                h.keys().forEach { k -> headers[k] = h.optString(k, "") }
            }

            val redirects = LinkedHashMap<String, RedirectRule>()
            o.optJSONObject("redirects")?.let { rd ->
                rd.keys().forEach { from ->
                    val v = rd.opt(from)
                    when (v) {
                        is String -> redirects[from] = RedirectRule(v, 302)
                        is JSONObject -> {
                            val to = v.optString("to", "")
                            if (to.isNotEmpty()) {
                                val st = v.optInt("status", 302).takeIf { it in REDIRECT_CODES } ?: 302
                                redirects[from] = RedirectRule(to, st)
                            }
                        }
                    }
                }
            }

            val mimes = LinkedHashMap<String, String>()
            o.optJSONObject("mimeTypes")?.let { m ->
                m.keys().forEach { ext ->
                    val cleanExt = ext.trimStart('.').lowercase(Locale.US)
                    val mime = m.optString(ext, "").trim()
                    if (cleanExt.isNotEmpty() && mime.contains('/')) mimes[cleanExt] = mime
                }
            }

            FolderConfig(
                headers = headers,
                redirects = redirects,
                mimeTypes = mimes,
                cors = if (o.has("cors")) o.optBoolean("cors") else null,
                spa = if (o.has("spa")) o.optBoolean("spa") else null,
                coi = if (o.has("coi")) o.optBoolean("coi") else null,
                allowDataFiles = o.optBoolean("allowDataFiles", false)
            )
        }.onSuccess { lastConfigError = "" }.getOrElse { e ->
            val message = "serverkit.json ignored: ${e.message}"
            if (message != lastConfigError) {
                lastConfigError = message
                log("WARN", message, 0, 0, 0, "")
            }
            FolderConfig()
        }
        cachedConfig = parsed
        return parsed
    }

    // ------------------------------------------------------------------ routing

    private fun handle(session: IHTTPSession, path: String, cfg: FolderConfig): Reply {
        val method = session.method
        // With CORS off, a Python app may want to answer preflight requests itself.
        if (method == Method.OPTIONS && (python == null || (cfg.cors ?: options.cors))) {
            return Reply(newFixedLengthResponse(Status.NO_CONTENT, MIME_PLAINTEXT, ""))
        }
        val isRead = method == Method.GET || method == Method.HEAD
        if (!isRead && python == null) {
            return Reply(text(Status.METHOD_NOT_ALLOWED, "405 Method not allowed"))
        }
        if (path.startsWith(INTERNAL)) return handleInternal(path)

        val segments = clean(path) ?: return Reply(text(Status.BAD_REQUEST, "400 Bad path"))

        cfg.redirects[path]?.let { rule ->
            val reason = when (rule.status) {
                301 -> "Moved Permanently"
                307 -> "Temporary Redirect"
                308 -> "Permanent Redirect"
                else -> "Found"
            }
            val r = newFixedLengthResponse(CodeStatus(rule.status, reason), MIME_PLAINTEXT, "")
            r.addHeader("Location", rule.target)
            return Reply(r)
        }

        // Python mode: the app answers first. A 404 on a GET falls through to the static files, but only
        // when such a file exists, so the app's own 404 (for example a JSON error from an API) still wins.
        var pyReply: Reply? = null
        if (python != null) {
            val r = handlePython(session, path)
            if (!isRead || r.resp.status.requestStatus != 404) return r
            pyReply = r
        }

        // Never expose dotfiles (except /.well-known), serverkit.json, or Python internals as static files.
        if (isBlockedPath(segments) || (python != null && !cfg.allowDataFiles && isPrivateData(segments))) {
            return pyReply ?: Reply(text(Status.NOT_FOUND, "404 Not found\n$path"))
        }

        var node = source.resolve(segments)
        val spaEnabled = cfg.spa ?: options.spa

        // Single-page apps: unknown "route-like" paths (no file extension) fall back to index.html.
        if (node == null && spaEnabled && !(segments.lastOrNull() ?: "").contains('.')) {
            node = source.resolve(listOf("index.html"))?.takeIf { !it.isDir }
        }
        if (node == null) return pyReply ?: Reply(text(Status.NOT_FOUND, "404 Not found\n$path"))
        // The app's source/bytecode files are never served as static files.
        if (!node.isDir && isBlockedFile(node.name)) return pyReply ?: Reply(text(Status.NOT_FOUND, "404 Not found\n$path"))

        if (!node.isDir && python != null && !cfg.allowDataFiles && isPrivateData(listOf(node.name))) {
            return pyReply ?: Reply(text(Status.NOT_FOUND, "404 Not found\n$path"))
        }

        if (node.isDir) {
            if (!path.endsWith("/")) {
                val query = session.queryParameterString?.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: ""
                val r = newFixedLengthResponse(Status.REDIRECT, MIME_PLAINTEXT, "")
                r.addHeader("Location", "$path/$query")
                return Reply(r)
            }
            val index = source.children(node).firstOrNull { !it.isDir && it.name.equals("index.html", ignoreCase = true) }
            if (index != null) return serveFile(session, index, cfg)
            if (!options.listing) return Reply(text(Status.FORBIDDEN, "403 Folder listing is turned off"))
            val html = listing(path, node, segments.isEmpty(), cfg.allowDataFiles)
            val bytes = html.toByteArray(Charsets.UTF_8)
            return Reply(htmlResponse(Status.OK, bytes), bytes.size.toLong())
        }
        return serveFile(session, node, cfg)
    }

    // ------------------------------------------------------------------ python (WSGI)

    private fun handlePython(session: IHTTPSession, path: String): Reply {
        val transferEncoding = session.headers["transfer-encoding"].orEmpty()
        val chunked = transferEncoding.contains("chunked", ignoreCase = true)
        val length = session.headers["content-length"]?.toLongOrNull() ?: 0L
        var body: File? = null
        val r = try {
            if (length > MAX_BODY) throw PayloadTooLargeException()
            if (chunked || length > 0) {
                tempDir.mkdirs()
                val file = File.createTempFile("req-", null, tempDir)
                body = file
                file.outputStream().use { out ->
                    if (chunked) readChunked(session.inputStream, out, MAX_BODY)
                    else copyExactly(session.inputStream, out, length)
                }
            }
            python!!.handle(
                session.method.name, path, session.queryParameterString ?: "",
                session.headers, body?.absolutePath ?: "", listeningPort, session.remoteIpAddress ?: ""
            )
        } catch (_: PayloadTooLargeException) {
            val tooLarge = newFixedLengthResponse(CodeStatus(413, "Payload Too Large"), "text/plain; charset=utf-8", "413 Request body too large")
            tooLarge.closeConnection(true)
            return Reply(tooLarge)
        } finally {
            body?.delete()
        }
        val mime = r.headers.firstOrNull { it.first.equals("content-type", ignoreCase = true) }?.second
            ?: "application/octet-stream"
        var stream = r.body
        var size = r.length
        val whole = r.bytes
        if (whole != null && options.liveReload && session.method == Method.GET && mime.startsWith("text/html") &&
            r.headers.none { it.first.equals("content-encoding", ignoreCase = true) }
        ) {
            val page = inject(whole.toString(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
            stream = ByteArrayInputStream(page)
            size = page.size.toLong()
        }
        val resp = newFixedLengthResponse(CodeStatus(r.status, r.reason), mime, stream, size)

        // NanoHTTPD keeps one value per header name. A repeated header (several Set-Cookie lines) would
        // overwrite itself, so repeats are sent under differently-cased names; HTTP names are case-insensitive.
        val count = HashMap<String, Int>()
        for ((name, value) in r.headers) {
            val lower = name.lowercase(Locale.US)
            if (lower in DROPPED_HEADERS || lower == "content-type") continue
            val n = (count[lower] ?: 0).also { count[lower] = it + 1 }
            resp.addHeader(caseVariant(name, n), value)
        }
        return Reply(resp, size)
    }

    private fun copyExactly(input: InputStream, out: java.io.OutputStream, length: Long) {
        val buf = ByteArray(16384)
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) throw IllegalArgumentException("Unexpected end of request body")
            out.write(buf, 0, n)
            left -= n
        }
    }

    /** Decodes an HTTP/1.1 Transfer-Encoding: chunked stream up to [maxBytes]. */
    private fun readChunked(input: InputStream, out: java.io.OutputStream, maxBytes: Long) {
        var total = 0L
        val lineBuf = ByteArrayOutputStream()

        fun readLine(): String? {
            lineBuf.reset()
            while (true) {
                val b = input.read()
                if (b == -1) return if (lineBuf.size() == 0) null else lineBuf.toString("US-ASCII")
                if (b == '\n'.code) break
                if (b != '\r'.code) lineBuf.write(b)
                if (lineBuf.size() > 4096) throw IllegalArgumentException("Chunk header too long")
            }
            return lineBuf.toString("US-ASCII")
        }

        val tmp = ByteArray(8192)
        while (true) {
            val sizeLine = readLine() ?: break
            val hex = sizeLine.substringBefore(';').trim()
            if (hex.isEmpty()) continue
            val chunkSize = hex.toLongOrNull(16) ?: throw IllegalArgumentException("Invalid chunk size: $hex")
            if (chunkSize == 0L) {
                // Consume trailing headers up to empty line.
                while (true) {
                    val trailer = readLine() ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            total += chunkSize
            if (total > maxBytes) throw PayloadTooLargeException()
            var remaining = chunkSize
            while (remaining > 0) {
                val n = input.read(tmp, 0, minOf(tmp.size.toLong(), remaining).toInt())
                if (n <= 0) throw IllegalArgumentException("Unexpected EOF in chunked body")
                out.write(tmp, 0, n)
                remaining -= n
            }
            readLine() // consume CRLF after chunk payload
        }
    }

    private fun caseVariant(name: String, n: Int): String {
        if (n == 0) return name
        val chars = name.toCharArray()
        val letters = chars.indices.filter { chars[it].isLetter() }
        val i = letters.getOrNull(n - 1) ?: return name
        chars[i] = if (chars[i].isUpperCase()) chars[i].lowercaseChar() else chars[i].uppercaseChar()
        return String(chars)
    }

    private fun serveFile(session: IHTTPSession, node: Node, cfg: FolderConfig): Reply {
        val ext = node.name.substringAfterLast('.', "").lowercase(Locale.US)
        val mime = cfg.mimeTypes[ext] ?: node.mime
        val total = node.size

        // HTML pages get the live-reload script injected.
        if (mime.startsWith("text/html") && options.liveReload && total in 0..MAX_INJECT) {
            val html = source.open(node, 0, if (total > 0) total else MAX_INJECT).use { it.readBytes() }.toString(Charsets.UTF_8)
            val bytes = inject(html).toByteArray(Charsets.UTF_8)
            return Reply(newFixedLengthResponse(Status.OK, mime, ByteArrayInputStream(bytes), bytes.size.toLong()), bytes.size.toLong())
        }

        // Size unknown: stream until the end.
        if (total <= 0) {
            val r = newChunkedResponse(Status.OK, mime, source.open(node, 0, Long.MAX_VALUE))
            return Reply(withCommon(r, node))
        }

        val range = session.headers["range"]
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            var start = -1L
            var end = -1L
            if (dash == 0) {                                   // "-500": the last 500 bytes
                val n = spec.substring(1).toLongOrNull()
                if (n != null && n > 0) { start = maxOf(0L, total - n); end = total - 1 }
            } else if (dash > 0) {
                start = spec.substring(0, dash).toLongOrNull() ?: -1L
                end = spec.substring(dash + 1).toLongOrNull() ?: (total - 1)
            }
            if (start < 0 || start >= total || end < start) {
                val r = text(Status.RANGE_NOT_SATISFIABLE, "416 Range not satisfiable")
                r.addHeader("Content-Range", "bytes */$total")
                return Reply(r)
            }
            end = minOf(end, total - 1)
            val len = end - start + 1
            val r = newFixedLengthResponse(Status.PARTIAL_CONTENT, mime, source.open(node, start, len), len)
            r.addHeader("Content-Range", "bytes $start-$end/$total")
            return Reply(withCommon(r, node), len)
        }

        val r = newFixedLengthResponse(Status.OK, mime, source.open(node, 0, total), total)
        return Reply(withCommon(r, node), total)
    }

    private fun withCommon(r: Response, node: Node): Response {
        r.addHeader("Accept-Ranges", "bytes")
        if (node.lastModified > 0) r.addHeader("Last-Modified", httpDate(node.lastModified))
        return r
    }

    // ------------------------------------------------------------------ live reload

    private fun handleInternal(path: String): Reply {
        if (!options.liveReload) return Reply(text(Status.NOT_FOUND, "404 Live reload is off"))
        return when (path) {
            "$INTERNAL/reload.js" -> {
                val bytes = RELOAD_JS.toByteArray(Charsets.UTF_8)
                Reply(newFixedLengthResponse(Status.OK, "text/javascript; charset=utf-8", ByteArrayInputStream(bytes), bytes.size.toLong()))
            }
            "$INTERNAL/events" -> {
                val r = newChunkedResponse(Status.OK, "text/event-stream", ReloadStream())
                r.addHeader("X-Accel-Buffering", "no")
                Reply(r)
            }
            else -> Reply(text(Status.NOT_FOUND, "404 Not found"))
        }
    }

    /** Server-Sent Events: sends "reload" when the served files change, a ping otherwise. */
    private inner class ReloadStream : InputStream() {
        @Volatile private var closed = false
        private var buf = "retry: 1000\n\n".toByteArray(Charsets.UTF_8)
        private var pos = 0
        private var last = Long.MIN_VALUE
        private var ticks = 0

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (!closed) {
                if (pos < buf.size) {
                    val n = minOf(len, buf.size - pos)
                    System.arraycopy(buf, pos, b, off, n)
                    pos += n
                    return n
                }
                val next = poll() ?: continue
                buf = next.toByteArray(Charsets.UTF_8)
                pos = 0
            }
            return -1
        }

        private fun poll(): String? {
            try { Thread.sleep(POLL_MS) } catch (e: InterruptedException) { closed = true; return null }
            val sig = signature() ?: last
            if (last == Long.MIN_VALUE) { last = sig; return null }
            if (sig != last) { last = sig; return "data: reload\n\n" }
            return if (++ticks % 10 == 0) ": ping\n\n" else null
        }

        override fun close() { closed = true }
    }

    // ------------------------------------------------------------------ helpers

    private fun isBlockedPath(segments: List<String>): Boolean {
        for ((i, seg) in segments.withIndex()) {
            if (seg.startsWith(".") && !(i == 0 && seg == ".well-known")) return true
            if (python != null && seg == "__pycache__") return true
        }
        return false
    }

    private fun isBlockedFile(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        if (lower == CONFIG_FILE) return true
        if (lower.startsWith(".")) return true
        if (python != null && (lower.endsWith(".py") || lower.endsWith(".pyc") || lower.endsWith(".pyo"))) return true
        return false
    }

    /** Python mode: databases, keys, cookies and bundled packages are for the app, not for download. */
    private fun isPrivateData(segments: List<String>): Boolean {
        if (segments.size > 1 && segments.first() in PACKAGE_DIRS) return true
        val name = segments.lastOrNull()?.lowercase(Locale.US) ?: return false
        return name in PRIVATE_NAMES || PRIVATE_SUFFIXES.any { name.endsWith(it) }
    }

    private fun clean(path: String): List<String>? {
        if (path.indexOf('\u0000') >= 0 || path.indexOf('\\') >= 0) return null
        val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return null
        return parts
    }

    private fun inject(html: String): String {
        val tag = "<script src=\"$INTERNAL/reload.js\"></script>"
        val i = html.lastIndexOf("</body>", ignoreCase = true)
        return if (i >= 0) html.substring(0, i) + tag + html.substring(i) else html + tag
    }

    private fun text(status: Status, body: String): Response =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", body)

    private fun htmlResponse(status: Status, bytes: ByteArray): Response =
        newFixedLengthResponse(status, "text/html; charset=utf-8", ByteArrayInputStream(bytes), bytes.size.toLong())

    private fun httpDate(ms: Long): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }.format(Date(ms))

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun listing(path: String, dir: Node, isRoot: Boolean, allowData: Boolean): String {
        val items = source.children(dir)
            .filter { n ->
                if (n.isDir) {
                    if (n.name.startsWith(".") && !(isRoot && n.name == ".well-known")) return@filter false
                    if (python != null && n.name == "__pycache__") return@filter false
                    !(python != null && !allowData && isRoot && n.name in PACKAGE_DIRS)
                } else {
                    !isBlockedFile(n.name) && !(python != null && !allowData && isPrivateData(listOf(n.name)))
                }
            }
            .sortedWith(compareBy<Node>({ !it.isDir }, { it.name.lowercase() }))
        val sb = StringBuilder()
        sb.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        sb.append("<title>Index of ").append(esc(path)).append("</title><style>")
        sb.append(":root{color-scheme:light dark}body{font:16px/1.5 system-ui,sans-serif;margin:0;padding:16px;max-width:760px}")
        sb.append("h1{font-size:18px;word-break:break-all}ul{list-style:none;padding:0;margin:0}")
        sb.append("li{display:flex;gap:12px;padding:10px 0;border-top:1px solid #8884}a{flex:1;word-break:break-all;text-decoration:none}")
        sb.append("small{opacity:.65;white-space:nowrap}</style></head><body><h1>Index of ").append(esc(path)).append("</h1><ul>")
        if (!isRoot) sb.append("<li><a href=\"../\">../</a></li>")
        for (n in items) {
            val href = Uri.encode(n.name) + if (n.isDir) "/" else ""
            sb.append("<li><a href=\"").append(esc(href)).append("\">").append(esc(n.name)).append(if (n.isDir) "/" else "").append("</a>")
            if (!n.isDir) sb.append("<small>").append(sizeText(n.size)).append("</small>")
            sb.append("</li>")
        }
        if (items.isEmpty()) sb.append("<li>This folder is empty.</li>")
        sb.append("</ul>")
        if (options.liveReload) sb.append("<script src=\"$INTERNAL/reload.js\"></script>")
        sb.append("</body></html>")
        return sb.toString()
    }

    private fun sizeText(n: Long) = when {
        n < 1024 -> "$n B"
        n < 1048576 -> String.format(Locale.US, "%.1f KB", n / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", n / 1048576.0)
    }

    companion object {
        private const val INTERNAL = "/__serverkit"
        private const val CONFIG_FILE = "serverkit.json"
        private const val CONFIG_TTL_MS = 1500L
        private const val MAX_CONFIG_BYTES = 64_000L
        private val REDIRECT_CODES = setOf(301, 302, 307, 308)
        private const val MAX_INJECT = 5_000_000L
        private const val MAX_BODY = 250_000_000L
        private const val MAX_PIN_TRIES = 10
        private const val PIN_BLOCK_MS = 60_000L
        private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
        private val PACKAGE_DIRS = setOf("vendor", "site-packages")
        private val PRIVATE_NAMES = setOf("cookies.txt", "requirements.txt")
        private val PRIVATE_SUFFIXES = listOf(".db", ".db-wal", ".db-shm", ".db-journal", ".sqlite", ".sqlite3",
            ".env", ".pem", ".key", ".p12", ".jks", ".keystore", ".log")
        private val DROPPED_HEADERS = setOf("content-length", "transfer-encoding", "connection", "keep-alive")
        private const val POLL_MS = 1500L
        private const val RELOAD_JS =
            "(function(){try{var e=new EventSource('/__serverkit/events');" +
                "e.onmessage=function(){location.reload()};}catch(x){}})();"
    }
}
