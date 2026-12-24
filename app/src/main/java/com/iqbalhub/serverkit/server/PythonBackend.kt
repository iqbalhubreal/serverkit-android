package com.iqbalhub.serverkit.server

import android.content.Context
import android.system.Os
import com.chaquo.python.PyException
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.Base64

class PyResponse(val status: Int, val reason: String, val headers: List<Pair<String, String>>, val body: ByteArray)

/**
 * Runs a WSGI app (Flask, Bottle, plain functions) from the picked folder, in-process through Chaquopy.
 *
 * Python needs real file paths, but the picked folder only offers content:// URIs, so the folder is
 * copied into app storage first and re-copied when something in it changes. Files the app writes itself
 * (a SQLite database, uploads) are left alone when the folder is re-synced.
 *
 * The list of synced relative paths is persisted outside the app folder so files removed from the
 * source folder while Serverkit was closed are cleaned up on the next start/sync.
 */
class PythonBackend(
    private val context: Context,
    private val key: String,
    private val source: Source
) : Closeable {

    private val baseDir = File(context.filesDir, "python")
    private val dir = File(baseDir, key)
    private val manifestFile = File(baseDir, ".$key.synced.json")
    private val lock = Any()
    private val synced = HashSet<String>()          // relative paths copied from the source last time
    private var entry = ""
    private var signature = 0L
    @Volatile private var lastCheck = 0L
    @Volatile private var failure: String? = null

    /** Copies the folder, starts Python and imports the app. Throws a readable message on failure. */
    fun start() = synchronized(lock) {
        // Python apps find libqjs.so (the bundled JavaScript runtime) here. Must be set before Python starts.
        runCatching { Os.setenv("SERVERKIT_NATIVE_LIB_DIR", context.applicationInfo.nativeLibraryDir, true) }
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        entry = ENTRIES.firstOrNull { source.resolve(listOf(it))?.isDir == false }
            ?: throw IllegalStateException("Python mode needs app.py (or main.py, server.py, wsgi.py) in the folder.")
        loadManifest()
        sync()
        load()
        signature = runCatching { source.signature() }.getOrDefault(0L)
        lastCheck = System.currentTimeMillis()
    }

    fun handle(
        method: String, path: String, query: String, headers: Map<String, String>,
        body: ByteArray, port: Int, remote: String
    ): PyResponse {
        maybeReload()
        failure?.let { return error(it) }
        return try {
            val b64 = if (body.isEmpty()) "" else Base64.getEncoder().encodeToString(body)
            val r: List<PyObject> = module().callAttr(
                "handle", key, method, path, query, JSONObject(headers as Map<*, *>).toString(),
                b64, "localhost", port, remote
            ).asList()
            val arr = JSONArray(r[2].toString())
            val hs = List(arr.length()) { arr.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }
            PyResponse(r[0].toInt(), r[1].toString(), hs, Base64.getDecoder().decode(r[3].toString()))
        } catch (e: PyException) {
            error(e.message ?: "Python error")
        }
    }

    override fun close() {
        runCatching { if (Python.isStarted()) module().callAttr("unload", key) }
    }

    // ------------------------------------------------------------------ internals

    private fun module(): PyObject = Python.getInstance().getModule("serverkit_wsgi")

    private fun load() {
        try {
            module().callAttr("load", key, dir.absolutePath, entry, "app")
            failure = null
        } catch (e: PyException) {
            throw IllegalStateException(shorten(e.message ?: "The Python app could not be loaded."))
        }
    }

    /** At most every 1.5 s (and only while requests arrive): re-copy and re-import if the folder changed. */
    private fun maybeReload() {
        if (System.currentTimeMillis() - lastCheck < RELOAD_MS) return
        synchronized(lock) {
            if (System.currentTimeMillis() - lastCheck < RELOAD_MS) return
            lastCheck = System.currentTimeMillis()
            val sig = runCatching { source.signature() }.getOrNull() ?: return
            if (sig == signature) return
            signature = sig
            failure = try { sync(); load(); null } catch (t: Throwable) { t.message ?: "Reload failed" }
        }
    }

    private fun sync() {
        dir.mkdirs()
        val root = dir.canonicalPath + File.separator
        val seen = HashSet<String>()
        var files = 0
        var bytes = 0L

        fun walk(node: Node, rel: String) {
            for (n in source.children(node)) {
                if (n.name == "." || n.name == ".." || n.name.contains('/') || n.name.contains('\\')) continue
                if (n.isDir) {
                    if (n.name !in SKIP_DIRS) walk(n, "$rel${n.name}/")
                    continue
                }
                if (++files > MAX_FILES || bytes + n.size > MAX_BYTES) {
                    throw IllegalStateException("This folder is too big for Python mode (limit $MAX_FILES files / ${MAX_BYTES / 1048576} MB).")
                }
                bytes += n.size
                val relPath = "$rel${n.name}"
                seen.add(relPath)
                val dest = File(dir, relPath)
                if (!dest.canonicalPath.startsWith(root)) continue
                if (dest.isFile && dest.length() == n.size && (n.lastModified <= 0 || dest.lastModified() == n.lastModified)) continue
                dest.parentFile?.mkdirs()
                source.open(n, 0, if (n.size > 0) n.size else Long.MAX_VALUE).use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                }
                if (n.lastModified > 0) dest.setLastModified(n.lastModified)
            }
        }
        walk(source.root, "")

        // Remove files that were copied before but are gone from the source; keep files the app created.
        for (old in synced - seen) File(dir, old).takeIf { it.canonicalPath.startsWith(root) }?.delete()
        synced.clear()
        synced.addAll(seen)
        saveManifest()
    }

    private fun loadManifest() {
        synced.clear()
        runCatching {
            if (!manifestFile.isFile) return
            val arr = JSONArray(manifestFile.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val rel = arr.optString(i)
                if (rel.isNotEmpty()) synced.add(rel)
            }
        }
    }

    private fun saveManifest() {
        runCatching {
            baseDir.mkdirs()
            val arr = JSONArray()
            synced.sorted().forEach { arr.put(it) }
            val tmp = File(baseDir, ".$key.synced.json.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(manifestFile)) {
                manifestFile.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun error(message: String) = PyResponse(
        500, "Internal Server Error",
        listOf("Content-Type" to "text/plain; charset=utf-8"),
        ("500 Python error\n\n" + message).toByteArray(Charsets.UTF_8)
    )

    private fun shorten(s: String) = if (s.length > 800) s.take(800) + "…" else s

    companion object {
        private val ENTRIES = listOf("app.py", "main.py", "server.py", "wsgi.py")
        private val SKIP_DIRS = setOf(".git", "node_modules", "__pycache__", ".idea", ".gradle", "venv", ".venv")
        private const val MAX_FILES = 5000
        private const val MAX_BYTES = 200L * 1024 * 1024
        private const val RELOAD_MS = 1500L
    }
}
