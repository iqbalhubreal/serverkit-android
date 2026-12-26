package com.iqbalhub.serverkit.server

import android.content.Context
import com.chaquo.python.PyException
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

class PyResponse(val status: Int, val reason: String, val headers: List<Pair<String, String>>, val body: InputStream, val length: Long,
                 val bytes: ByteArray? = null)   // set when the whole body is in memory

/**
 * Runs a WSGI app (Flask, Bottle, plain functions) from the picked folder, in-process through Chaquopy.
 *
 * Python needs real file paths, but the picked folder only offers content:// URIs, so the folder is
 * copied into app storage first and re-copied when something in it changes. Files the app writes itself
 * (a SQLite database, uploads) are left alone when the folder is re-synced.
 *
 * A manifest (kept outside the app folder) records the size and date of every source file as it was
 * copied. A file is copied again only when the SOURCE changes, so a database that shipped with the
 * folder and was then changed by the app is not overwritten.
 */
class PythonBackend(
    private val context: Context,
    private val key: String,
    private val source: Source,
    identity: String                                // which folder this is, so two never share data
) : Closeable {

    private val baseDir = File(context.filesDir, "python")
    private val slot = "$key-${Integer.toHexString(identity.hashCode())}"
    private val dir = File(baseDir, slot)
    private val manifestFile = File(baseDir, ".$slot.synced.json")
    private val tmpDir = File(context.cacheDir, "python-tmp")
    private val lock = Any()
    private val synced = HashMap<String, String>()  // relative path -> "size:date" of the source file when copied
    private var entry = ""
    private var signature = 0L
    @Volatile private var lastCheck = 0L
    @Volatile private var failure: String? = null

    /** Copies the folder, starts Python and imports the app. Throws a readable message on failure. */
    fun start() = synchronized(lock) {
        tmpDir.mkdirs()
        // Carry over data from versions that stored it under the server id alone.
        val old = File(baseDir, key)
        val oldManifest = File(baseDir, ".$key.synced.json")
        if (!dir.exists() && old.isDirectory) {
            old.renameTo(dir)
            oldManifest.renameTo(manifestFile)
        }
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        entry = ENTRIES.firstOrNull { source.resolve(listOf(it))?.isDir == false }
            ?: throw IllegalStateException("Python mode needs app.py (or main.py, server.py, wsgi.py) in the folder.")
        loadManifest()
        sync()
        load()
        signature = runCatching { source.signature() }.getOrDefault(0L)
        lastCheck = System.currentTimeMillis()
    }

    /** [bodyPath] is a file holding the request body, or "" when there is none. */
    fun handle(
        method: String, path: String, query: String, headers: Map<String, String>,
        bodyPath: String, port: Int, remote: String
    ): PyResponse {
        maybeReload()
        failure?.let { return error(it) }
        return try {
            val r: List<PyObject> = module().callAttr(
                "handle", key, method, path, query, JSONObject(headers as Map<*, *>).toString(),
                bodyPath, "localhost", port, remote, tmpDir.absolutePath
            ).asList()
            val arr = JSONArray(r[2].toString())
            val hs = List(arr.length()) { arr.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }
            val spill = r[4].toString()
            if (spill.isEmpty()) {
                val bytes = r[3].toJava(ByteArray::class.java)
                PyResponse(r[0].toInt(), r[1].toString(), hs, bytes.inputStream(), bytes.size.toLong(), bytes)
            } else {
                val file = File(spill)
                val length = file.length()
                val input = FileInputStream(file)
                file.delete()                       // the open stream keeps the data until it is closed
                PyResponse(r[0].toInt(), r[1].toString(), hs, input, length)
            }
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
            throw IllegalStateException(e.message ?: "The Python app could not be loaded.")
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
        val seen = HashMap<String, String>()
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
                val sig = "${n.size}:${n.lastModified}"
                seen[relPath] = sig
                val dest = File(dir, relPath)
                if (!dest.canonicalPath.startsWith(root)) continue
                if (dest.isFile) {
                    val before = synced[relPath]
                    if (before == sig) continue
                    // Manifest from an older version (no signature): keep a file the app changed since.
                    if (before == "" && dest.length() == n.size && dest.lastModified() == n.lastModified) continue
                    if (before == "" && n.lastModified > 0 && dest.lastModified() > n.lastModified) continue
                }
                dest.parentFile?.mkdirs()
                source.open(n, 0, if (n.size > 0) n.size else Long.MAX_VALUE).use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                }
                if (n.lastModified > 0) dest.setLastModified(n.lastModified)
            }
        }
        walk(source.root, "")

        // Remove files that were copied before but are gone from the source; keep files the app created.
        for (old in synced.keys - seen.keys) File(dir, old).takeIf { it.canonicalPath.startsWith(root) }?.delete()
        synced.clear()
        synced.putAll(seen)
        saveManifest()
    }

    private fun loadManifest() {
        synced.clear()
        runCatching {
            if (!manifestFile.isFile) return
            val raw = manifestFile.readText(Charsets.UTF_8)
            if (raw.startsWith("[")) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) synced[arr.getString(i)] = ""
            } else {
                val o = JSONObject(raw)
                o.keys().forEach { synced[it] = o.getString(it) }
            }
        }
    }

    private fun saveManifest() {
        runCatching {
            baseDir.mkdirs()
            val text = JSONObject(synced as Map<*, *>).toString()
            val tmp = File(baseDir, ".$slot.synced.json.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(manifestFile)) {
                manifestFile.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun error(message: String): PyResponse {
        val bytes = ("500 Python error\n\n$message").toByteArray(Charsets.UTF_8)
        return PyResponse(500, "Internal Server Error", listOf("Content-Type" to "text/plain; charset=utf-8"),
            bytes.inputStream(), bytes.size.toLong(), bytes)
    }

    companion object {
        /** What the Python apps printed, newest last. */
        fun logs(): String = if (!Python.isStarted()) "" else
            Python.getInstance().getModule("serverkit_wsgi").callAttr("logs").toString()

        fun clearLogs() {
            if (Python.isStarted()) Python.getInstance().getModule("serverkit_wsgi").callAttr("clear_logs")
        }

        private val ENTRIES = listOf("app.py", "main.py", "server.py", "wsgi.py")
        private val SKIP_DIRS = setOf(".git", "node_modules", "__pycache__", ".idea", ".gradle", "venv", ".venv")
        private const val MAX_FILES = 5000
        private const val MAX_BYTES = 200L * 1024 * 1024
        private const val RELOAD_MS = 1500L
    }
}
