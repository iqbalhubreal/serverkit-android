package com.iqbalhub.serverkit.server

import android.content.Context
import android.net.Uri
import com.iqbalhub.serverkit.service.ServerService
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Saved settings of one server (what the user configured). */
class ServerConfig(
    val id: String,
    var name: String,
    var port: Int,
    var lan: Boolean = false,
    var autoPort: Boolean = true,
    var python: Boolean = false,
    val options: ServerOptions = ServerOptions(),
    var rootType: String? = null,        // "folder" | "files" | "local" | null
    var rootName: String = "",
    var treeUri: String? = null,
    var fileUris: List<String> = emptyList(),
    var localPath: String? = null
) {
    fun toStorageJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("port", port).put("lan", lan).put("autoPort", autoPort)
        .put("python", python).put("cors", options.cors).put("spa", options.spa)
        .put("liveReload", options.liveReload).put("listing", options.listing)
        .put("coi", options.coi)
        .put("rootType", rootType ?: JSONObject.NULL).put("rootName", rootName)
        .put("treeUri", treeUri ?: JSONObject.NULL)
        .put("fileUris", JSONArray(fileUris))
        .put("localPath", localPath ?: JSONObject.NULL)

    fun rootJson(): Any = if (rootType == null) JSONObject.NULL else
        JSONObject().put("type", rootType).put("name", rootName).put("count", fileUris.size)

    companion object {
        fun fromStorageJson(o: JSONObject): ServerConfig {
            val opts = ServerOptions().apply {
                cors = o.optBoolean("cors", true)
                spa = o.optBoolean("spa", false)
                liveReload = o.optBoolean("liveReload", true)
                listing = o.optBoolean("listing", true)
                coi = o.optBoolean("coi", false)
            }
            val files = o.optJSONArray("fileUris")
            return ServerConfig(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                name = o.optString("name", "Server"),
                port = o.optInt("port", 8080),
                lan = o.optBoolean("lan", false),
                autoPort = o.optBoolean("autoPort", true),
                python = o.optBoolean("python", false),
                options = opts,
                rootType = if (o.isNull("rootType")) null else o.optString("rootType"),
                rootName = o.optString("rootName", ""),
                treeUri = if (o.isNull("treeUri")) null else o.optString("treeUri"),
                fileUris = if (files == null) emptyList() else List(files.length()) { files.getString(it) },
                localPath = if (o.isNull("localPath")) null else o.optString("localPath")
            )
        }
    }
}

/**
 * Owns all servers. One instance per process, so servers keep running while the screen is closed
 * (the foreground service keeps the process alive) and the UI can re-attach later.
 */
class ServerManager private constructor(private val context: Context) {

    private class Running(
        val server: WebServer, val port: Int, val urls: List<Pair<String, String>>,
        val backend: PythonBackend? = null
    ) {
        fun shutdown() {
            server.stop()
            backend?.close()
        }
    }

    private val prefs = context.getSharedPreferences("serverkit", Context.MODE_PRIVATE)
    private val configs = LinkedHashMap<String, ServerConfig>()
    private val running = ConcurrentHashMap<String, Running>()
    private val starting = ConcurrentHashMap<String, AtomicBoolean>()

    /** Set by the UI bridge while a screen is attached. */
    @Volatile var emitter: ((type: String, payload: JSONObject) -> Unit)? = null

    init {
        runCatching {
            val arr = JSONArray(prefs.getString("servers", "[]"))
            for (i in 0 until arr.length()) {
                val c = ServerConfig.fromStorageJson(arr.getJSONObject(i))
                configs[c.id] = c
            }
        }
        ServerService.onStopAll = { stopAll() }
    }

    // ------------------------------------------------------------------ queries

    @Synchronized
    fun list(): JSONArray {
        val arr = JSONArray()
        configs.values.forEach { arr.put(view(it)) }
        return arr
    }

    private fun view(c: ServerConfig): JSONObject {
        val r = running[c.id]
        val o = JSONObject()
            .put("id", c.id).put("name", c.name).put("port", c.port)
            .put("lan", c.lan).put("autoPort", c.autoPort).put("python", c.python)
            .put("cors", c.options.cors).put("spa", c.options.spa)
            .put("liveReload", c.options.liveReload).put("listing", c.options.listing)
            .put("coi", c.options.coi)
            .put("root", c.rootJson())
            .put("running", r != null)
        if (r != null) {
            o.put("actualPort", r.port)
            o.put("urls", urlsJson(r.urls))
        }
        return o
    }

    private fun urlsJson(urls: List<Pair<String, String>>): JSONArray {
        val a = JSONArray()
        urls.forEach { a.put(JSONObject().put("label", it.first).put("url", it.second)) }
        return a
    }

    fun ips(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni ->
                ni.inetAddresses.toList().filterIsInstance<Inet4Address>()
                    .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
                    .mapNotNull { it.hostAddress }
            }
    }.getOrDefault(emptyList())

    // ------------------------------------------------------------------ editing

    @Synchronized
    fun add(): JSONObject {
        val taken = configs.values.map { it.port }.toSet()
        val port = listOf(8080, 9090, 3000, 5173, 8000, 4000, 5000, 8888).firstOrNull { it !in taken }
            ?: ((taken.maxOrNull() ?: 8080) + 1)
        val c = ServerConfig(UUID.randomUUID().toString().take(8), "Server ${configs.size + 1}", port)
        configs[c.id] = c
        persist()
        return view(c)
    }

    @Synchronized
    fun save(args: JSONObject) {
        val c = configs[args.optString("id")] ?: return
        args.optString("name").replace(Regex("\\s+"), " ").trim().take(40).takeIf { it.isNotEmpty() }?.let { c.name = it }
        if (args.has("port")) c.port = args.optInt("port", c.port)
        if (args.has("lan")) c.lan = args.optBoolean("lan")
        if (args.has("autoPort")) c.autoPort = args.optBoolean("autoPort")
        if (args.has("python") && !running.containsKey(c.id)) c.python = args.optBoolean("python")
        // These five are read on every request, so they apply to a running server immediately.
        if (args.has("cors")) c.options.cors = args.optBoolean("cors")
        if (args.has("spa")) c.options.spa = args.optBoolean("spa")
        if (args.has("liveReload")) c.options.liveReload = args.optBoolean("liveReload")
        if (args.has("listing")) c.options.listing = args.optBoolean("listing")
        if (args.has("coi")) c.options.coi = args.optBoolean("coi")
        persist()
    }

    @Synchronized
    fun remove(id: String) {
        stop(id)
        configs.remove(id)
        persist()
    }

    @Synchronized
    fun setRootFolder(id: String, treeUri: Uri, name: String): JSONObject {
        val c = editable(id)
        c.rootType = "folder"; c.rootName = name; c.treeUri = treeUri.toString(); c.fileUris = emptyList(); c.localPath = null
        persist()
        return JSONObject().put("root", c.rootJson())
    }

    @Synchronized
    fun setRootFiles(id: String, uris: List<Uri>): JSONObject {
        val c = editable(id)
        c.rootType = "files"; c.treeUri = null; c.fileUris = uris.map { it.toString() }; c.localPath = null
        c.rootName = if (uris.size == 1) "1 file" else "${uris.size} files"
        persist()
        return JSONObject().put("root", c.rootJson())
    }

    @Synchronized
    fun setRootLocal(id: String, dir: File, name: String, enablePython: Boolean = false): JSONObject {
        val c = editable(id)
        c.rootType = "local"; c.rootName = name; c.treeUri = null; c.fileUris = emptyList(); c.localPath = dir.absolutePath
        if (enablePython) c.python = true
        persist()
        return JSONObject().put("root", c.rootJson()).put("python", c.python)
    }

    @Synchronized
    fun clearRoot(id: String) {
        val c = editable(id)
        c.rootType = null; c.rootName = ""; c.treeUri = null; c.fileUris = emptyList(); c.localPath = null
        persist()
    }

    // ------------------------------------------------------------------ export / import

    @Synchronized
    fun exportConfigs(): String {
        val arr = JSONArray()
        configs.values.forEach { arr.put(it.toStorageJson()) }
        return JSONObject().put("app", "serverkit").put("version", 1).put("servers", arr).toString(2)
    }

    @Synchronized
    fun importConfigs(rawJson: String): Int {
        val trimmed = rawJson.trim()
        val arr = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            val o = JSONObject(trimmed)
            o.optJSONArray("servers") ?: throw IllegalArgumentException("Config JSON must contain a 'servers' array.")
        }
        var count = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val c = ServerConfig.fromStorageJson(o)
            val id = if (configs.containsKey(c.id)) UUID.randomUUID().toString().take(8) else c.id
            val imported = ServerConfig(
                id = id, name = c.name, port = c.port, lan = c.lan, autoPort = c.autoPort,
                python = c.python, options = c.options, rootType = c.rootType,
                rootName = c.rootName, treeUri = c.treeUri, fileUris = c.fileUris, localPath = c.localPath
            )
            configs[id] = imported
            count++
        }
        if (count > 0) persist()
        return count
    }

    private fun editable(id: String): ServerConfig {
        val c = configs[id] ?: throw IllegalArgumentException("Server not found")
        if (running.containsKey(id)) throw IllegalStateException("Stop the server before changing what it serves.")
        return c
    }

    // ------------------------------------------------------------------ start / stop

    fun start(id: String): JSONObject {
        val c = configs[id] ?: throw IllegalArgumentException("Server not found")
        running[id]?.let { return JSONObject().put("port", it.port).put("urls", urlsJson(it.urls)) }
        val cancel = AtomicBoolean(false)
        if (starting.putIfAbsent(id, cancel) != null) throw IllegalStateException("Server is already starting.")

        try {
            val source = buildSource(c) ?: throw IllegalStateException("Choose a folder or files to serve first.")
            if (c.port !in 1024..65535) throw IllegalStateException("Port must be a number from 1024 to 65535.")
            check(!cancel.get()) { "Server start cancelled." }

            // Python mode: copy the folder, start the interpreter and import the app before binding a port,
            // so a broken app.py is reported on the Start button instead of failing on the first request.
            val backend = if (c.python) PythonBackend(context, c.id, source).also {
                try { it.start() } catch (t: Throwable) { it.close(); throw t }
            } else null
            if (cancel.get()) {
                backend?.close()
                throw IllegalStateException("Server start cancelled.")
            }

            val host = if (c.lan) null else "127.0.0.1"      // null = all network interfaces
            val usedHere = running.values.map { it.port }.toSet()
            val attempts = if (c.autoPort) 25 else 1
            var started: WebServer? = null
            var chosen = -1

            for (i in 0 until attempts) {
                check(!cancel.get()) { "Server start cancelled." }
                val p = c.port + i
                if (p > 65535) break
                if (p in usedHere) {
                    if (!c.autoPort) { backend?.close(); throw IllegalStateException("Port $p is already used by another Serverkit server.") }
                    continue
                }
                val server = WebServer(host, p, source, c.options, backend) { method, path, status, ms, bytes, remote ->
                    emitter?.invoke("request", JSONObject()
                        .put("id", id).put("method", method).put("path", path).put("status", status)
                        .put("ms", ms).put("bytes", bytes).put("remote", remote))
                }
                try {
                    server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                    started = server
                    chosen = p
                    break
                } catch (e: IOException) {
                    // Port busy (maybe another app): try the next one if allowed.
                }
            }
            if (started == null) {
                backend?.close()
                throw IllegalStateException(
                    if (c.autoPort) "No free port found from ${c.port} to ${minOf(65535, c.port + attempts - 1)}."
                    else "Port ${c.port} is already in use. Pick another port."
                )
            }

            if (cancel.get()) {
                started.stop()
                backend?.close()
                throw IllegalStateException("Server start cancelled.")
            }
            val urls = ArrayList<Pair<String, String>>()
            urls.add("This phone" to "http://localhost:$chosen/")
            if (c.lan) ips().forEach { urls.add("Wi-Fi" to "http://$it:$chosen/") }
            running[id] = Running(started, chosen, urls, backend)
            refreshService()
            return JSONObject().put("port", chosen).put("urls", urlsJson(urls))
        } finally {
            starting.remove(id, cancel)
        }
    }

    fun cancelStart(id: String): Boolean = starting[id]?.let { it.set(true); true } ?: false

    @Synchronized
    fun stop(id: String) {
        running.remove(id)?.shutdown()
        refreshService()
    }

    @Synchronized
    fun stopAll() {
        val ids = running.keys.toList()
        ids.forEach { running.remove(it)?.shutdown() }
        refreshService()
        ids.forEach { emitter?.invoke("status", JSONObject().put("id", it).put("running", false)) }
    }

    fun runningTabs(): List<Triple<String, String, String>> = running.entries.mapNotNull { (id, r) ->
        val c = configs[id] ?: return@mapNotNull null
        Triple(id, "${c.name} :${r.port}", r.urls.first().second)
    }

    // ------------------------------------------------------------------ helpers

    private fun refreshService() {
        if (running.isEmpty()) {
            ServerService.stop(context)
        } else {
            val ports = running.values.map { it.port }.sorted().joinToString(", ")
            val n = running.size
            ServerService.update(context, if (n == 1) "Serving on port $ports" else "$n servers on ports $ports")
        }
    }

    private fun buildSource(c: ServerConfig): Source? = when (c.rootType) {
        "folder" -> c.treeUri?.let { TreeSource(context, Uri.parse(it), c.rootName.ifBlank { "Folder" }) }
        "files" -> if (c.fileUris.isEmpty()) null else FilesSource(context, c.fileUris.map { Uri.parse(it) }, c.rootName)
        "local" -> c.localPath?.let { File(it) }?.takeIf { it.isDirectory }?.let { LocalDirSource(it, c.rootName.ifBlank { it.name }) }
        else -> null
    }

    private fun persist() {
        val arr = JSONArray()
        configs.values.forEach { arr.put(it.toStorageJson()) }
        prefs.edit().putString("servers", arr.toString()).apply()
    }

    companion object {
        @Volatile private var instance: ServerManager? = null
        fun get(context: Context): ServerManager =
            instance ?: synchronized(this) { instance ?: ServerManager(context.applicationContext).also { instance = it } }
    }
}
