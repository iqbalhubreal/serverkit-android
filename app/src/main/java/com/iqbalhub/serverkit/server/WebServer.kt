package com.iqbalhub.serverkit.server

import android.net.Uri
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response.Status
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Options one server reads on every request, so toggles apply without a restart. */
class ServerOptions {
    @Volatile var cors = true
    @Volatile var spa = false
    @Volatile var liveReload = true
    @Volatile var listing = true
}

typealias RequestLogger = (method: String, path: String, status: Int, ms: Long, bytes: Long, remote: String) -> Unit

/**
 * A small static file server.
 *  - GET / HEAD / OPTIONS, Range requests (video seeking), index.html, folder listings
 *  - optional CORS, single-page-app fallback, live reload (Server-Sent Events)
 *  - rejects ".." paths; only reads files that belong to [source]
 */
class WebServer(
    hostname: String?,
    port: Int,
    private val source: Source,
    private val options: ServerOptions,
    private val python: PythonBackend? = null,
    private val log: RequestLogger
) : NanoHTTPD(hostname, port) {

    private class Reply(val resp: Response, val bytes: Long = 0)

    /** Lets a WSGI app answer with any status code, not just the ones NanoHTTPD knows. */
    private class CodeStatus(private val code: Int, private val reason: String) : Response.IStatus {
        override fun getRequestStatus() = code
        override fun getDescription() = "$code $reason"
    }

    override fun serve(session: IHTTPSession): Response {
        val started = System.currentTimeMillis()
        val path = session.uri ?: "/"
        val isInternal = path.startsWith(INTERNAL)
        val reply = try {
            handle(session, path)
        } catch (t: Throwable) {
            Reply(text(Status.INTERNAL_ERROR, "500 Server error\n${t.message ?: ""}"))
        }
        val resp = reply.resp
        if (options.cors) {
            resp.addHeader("Access-Control-Allow-Origin", "*")
            resp.addHeader("Access-Control-Allow-Methods",
                if (python != null) "GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS" else "GET, HEAD, OPTIONS")
            resp.addHeader("Access-Control-Allow-Headers", "*")
            resp.addHeader("Access-Control-Max-Age", "600")
        }
        resp.addHeader("Cache-Control", "no-store")   // always fresh while testing
        if (!isInternal) {
            val query = session.queryParameterString?.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: ""
            log(session.method.name, path + query, resp.status.requestStatus,
                System.currentTimeMillis() - started, reply.bytes, session.remoteIpAddress ?: "")
        }
        return resp
    }

    // ------------------------------------------------------------------ routing

    private fun handle(session: IHTTPSession, path: String): Reply {
        val method = session.method
        if (method == Method.OPTIONS) return Reply(newFixedLengthResponse(Status.NO_CONTENT, MIME_PLAINTEXT, ""))
        val isRead = method == Method.GET || method == Method.HEAD
        if (!isRead && python == null) {
            return Reply(text(Status.METHOD_NOT_ALLOWED, "405 Method not allowed"))
        }
        if (path.startsWith(INTERNAL)) return handleInternal(path)

        val segments = clean(path) ?: return Reply(text(Status.BAD_REQUEST, "400 Bad path"))

        // Python mode: the app answers first. A 404 on a GET falls through to the static files, but only
        // when such a file exists, so the app's own 404 (for example a JSON error from an API) still wins.
        var pyReply: Reply? = null
        if (python != null) {
            val r = handlePython(session, path)
            if (!isRead || r.resp.status.requestStatus != 404) return r
            pyReply = r
        }

        var node = source.resolve(segments)

        // Single-page apps: unknown "route-like" paths (no file extension) fall back to index.html.
        if (node == null && options.spa && !(segments.lastOrNull() ?: "").contains('.')) {
            node = source.resolve(listOf("index.html"))?.takeIf { !it.isDir }
        }
        if (node == null) return pyReply ?: Reply(text(Status.NOT_FOUND, "404 Not found\n$path"))
        // The app's source code is never served as a file.
        if (python != null && !node.isDir && node.name.endsWith(".py", ignoreCase = true)) return pyReply!!

        if (node.isDir) {
            if (!path.endsWith("/")) {
                val query = session.queryParameterString?.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: ""
                val r = newFixedLengthResponse(Status.REDIRECT, MIME_PLAINTEXT, "")
                r.addHeader("Location", "$path/$query")
                return Reply(r)
            }
            val index = source.children(node).firstOrNull { !it.isDir && it.name.equals("index.html", ignoreCase = true) }
            if (index != null) return serveFile(session, index)
            if (!options.listing) return Reply(text(Status.FORBIDDEN, "403 Folder listing is turned off"))
            val html = listing(path, node, segments.isEmpty())
            val bytes = html.toByteArray(Charsets.UTF_8)
            return Reply(htmlResponse(Status.OK, bytes), bytes.size.toLong())
        }
        return serveFile(session, node)
    }

    // ------------------------------------------------------------------ python (WSGI)

    private fun handlePython(session: IHTTPSession, path: String): Reply {
        val len = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (len > MAX_BODY) {
            return Reply(newFixedLengthResponse(CodeStatus(413, "Payload Too Large"), "text/plain; charset=utf-8", "413 Request body too large"))
        }
        val body = ByteArray(len.toInt())
        if (len > 0) DataInputStream(session.inputStream).readFully(body)

        val r = python!!.handle(
            session.method.name, path, session.queryParameterString ?: "",
            session.headers, body, listeningPort, session.remoteIpAddress ?: ""
        )
        val mime = r.headers.firstOrNull { it.first.equals("content-type", ignoreCase = true) }?.second
            ?: "application/octet-stream"
        val resp = newFixedLengthResponse(CodeStatus(r.status, r.reason), mime, ByteArrayInputStream(r.body), r.body.size.toLong())

        // NanoHTTPD keeps one value per header name. A repeated header (several Set-Cookie lines) would
        // overwrite itself, so repeats are sent under differently-cased names; HTTP names are case-insensitive.
        val count = HashMap<String, Int>()
        for ((name, value) in r.headers) {
            val lower = name.lowercase(Locale.US)
            if (lower in DROPPED_HEADERS || lower == "content-type") continue
            val n = (count[lower] ?: 0).also { count[lower] = it + 1 }
            resp.addHeader(caseVariant(name, n), value)
        }
        return Reply(resp, r.body.size.toLong())
    }

    private fun caseVariant(name: String, n: Int): String {
        if (n == 0) return name
        val chars = name.toCharArray()
        val letters = chars.indices.filter { chars[it].isLetter() }
        val i = letters.getOrNull(n - 1) ?: return name
        chars[i] = if (chars[i].isUpperCase()) chars[i].lowercaseChar() else chars[i].uppercaseChar()
        return String(chars)
    }

    private fun serveFile(session: IHTTPSession, node: Node): Reply {
        val mime = node.mime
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
            val sig = runCatching { source.signature() }.getOrDefault(last)
            if (last == Long.MIN_VALUE) { last = sig; return null }
            if (sig != last) { last = sig; return "data: reload\n\n" }
            return if (++ticks % 10 == 0) ": ping\n\n" else null
        }

        override fun close() { closed = true }
    }

    // ------------------------------------------------------------------ helpers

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

    private fun listing(path: String, dir: Node, isRoot: Boolean): String {
        val items = source.children(dir).sortedWith(compareBy<Node>({ !it.isDir }, { it.name.lowercase() }))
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
        private const val MAX_INJECT = 5_000_000L
        private const val MAX_BODY = 20_000_000L
        private val DROPPED_HEADERS = setOf("content-length", "transfer-encoding", "connection", "keep-alive")
        private const val POLL_MS = 1500L
        private const val RELOAD_JS =
            "(function(){try{var e=new EventSource('/__serverkit/events');" +
                "e.onmessage=function(){location.reload()};}catch(x){}})();"
    }
}
