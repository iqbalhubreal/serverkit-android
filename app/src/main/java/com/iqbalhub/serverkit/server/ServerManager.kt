package com.iqbalhub.serverkit.server

import android.content.Context
import android.content.Intent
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
    var localPath: String? = null,
    var localStamp: Long = 0,            // changes with every new import/template
    var pinEnabled: Boolean = true,      // ask other devices for a PIN
    var pin: String = newPin(),
    var autoStart: Boolean = false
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
        .put("localStamp", localStamp).put("pinEnabled", pinEnabled).put("pin", pin)
        .put("autoStart", autoStart).put("v", 2)

    fun activePin() = if (lan && pinEnabled) pin else ""

    fun rootJson(): Any = if (rootType == null) JSONObject.NULL else
        JSONObject().put("type", rootType).put("name", rootName).put("count", fileUris.size)

    companion object {
        fun newPin(): String = (100000 + java.security.SecureRandom().nextInt(900000)).toString()

        fun fromStorageJson(o: JSONObject): ServerConfig {
            val opts = ServerOptions().apply {
                // Version 1 saved "cors": true for everyone because it was the default; start those off.
                cors = o.optInt("v", 1) >= 2 && o.optBoolean("cors", false)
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
                localPath = if (o.isNull("localPath")) null else o.optString("localPath"),
                localStamp = o.optLong("localStamp", 0),
                pinEnabled = o.optBoolean("pinEnabled", true),
                pin = o.optString("pin").ifBlank { newPin() },
                autoStart = o.optBoolean("autoStart", false)
            )
        }
    }
}

/**
 * Owns all servers. One instance per process, so servers keep running while the screen is closed
 * (the foreground service keeps the process alive) and the UI can re-attach later.
 */
class ServerManager private constructor(private val context: Context) {

    private class Running(val server: WebServer, val port: Int, val backend: PythonBackend? = null) {
        fun shutdown() {
            server.stop()
            backend?.close()
        }
    }

    private val prefs = context.getSharedPreferences("serverkit", Context.MODE_PRIVATE)
    private val configs = LinkedHashMap<String, ServerConfig>()
    private val running = ConcurrentHashMap<String, Running>()
    private val starting = ConcurrentHashMap<String, AtomicBoolean>()
    private val logs = ConcurrentHashMap<String, ArrayDeque<JSONObject>>()   // kept while the screen is closed
    private var autoStartPending = true
    private val uploadDir = File(context.cacheDir, "uploads")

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
        uploadDir.deleteRecursively()
        File(context.cacheDir, "python-tmp").deleteRecursively()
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
            .put("pinEnabled", c.pinEnabled).put("pin", c.pin).put("autoStart", c.autoStart)
            .put("root", c.rootJson())
            .put("hasProject", !projectDir(c.id).list().isNullOrEmpty())
            .put("running", r != null)
            .put("log", logs[c.id]?.let { q -> synchronized(q) { JSONArray(q.toList().asReversed()) } } ?: JSONArray())
        if (r != null) {
            o.put("actualPort", r.port)
            o.put("urls", urlsJson(urls(c, r.port)))
        }
        return o
    }

    /** Ids to start now; only answered once per app process. */
    @Synchronized
    fun takeAutoStart(): JSONArray {
        val ids = if (autoStartPending) configs.values.filter { it.autoStart && !running.containsKey(it.id) }.map { it.id } else emptyList()
        autoStartPending = false
        return JSONArray(ids)
    }

    fun clearLog(id: String) { logs.remove(id) }

    private fun urls(c: ServerConfig, port: Int): List<Pair<String, String>> {
        val list = mutableListOf("This phone" to "http://localhost:$port/")
        if (c.lan) ips().forEach { list.add("Wi-Fi" to "http://$it:$port/") }
        return list
    }

    private fun urlsJson(urls: List<Pair<String, String>>): JSONArray {
        val a = JSONArray()
        urls.forEach { a.put(JSONObject().put("label", it.first).put("url", it.second)) }
        return a
    }

    fun ips(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            // Mobile data and VPN interfaces are not something a nearby device can reach.
            .filter { ni -> CELLULAR_OR_VPN.none { ni.name.startsWith(it) } }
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
        if (args.has("pinEnabled")) c.pinEnabled = args.optBoolean("pinEnabled")
        if (args.has("autoStart")) c.autoStart = args.optBoolean("autoStart")
        c.options.pin = c.activePin()
        persist()
    }

    @Synchronized
    fun remove(id: String) {
        stop(id)
        val gone = configs.remove(id) ?: return
        logs.remove(id)
        listOf(id, "$id.new", "$id.old").forEach { File(context.filesDir, "projects/$it").deleteRecursively() }
        File(context.filesDir, "python").listFiles()?.forEach {
            val n = it.name.removePrefix(".")
            if (n == id || n.startsWith("$id-") || n.startsWith("$id.")) it.deleteRecursively()
        }
        release(listOfNotNull(gone.treeUri) + gone.fileUris)
        persist()
    }

    /** Gives back Android's permission for folders no server uses any more (there is a system-wide cap). */
    private fun release(uris: List<String>) {
        val used = configs.values.flatMap { listOfNotNull(it.treeUri) + it.fileUris }.toSet()
        uris.filter { it !in used }.forEach {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(Uri.parse(it), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    fun projectDir(id: String) = File(context.filesDir, "projects/$id")

    /** The folder of an app-storage project (template or ZIP), which the built-in editor can change. */
    @Synchronized
    fun localRoot(id: String): File = configs[id]?.takeIf { it.rootType == "local" }?.localPath?.let { File(it) }
        ?.takeIf { it.isDirectory } ?: throw IllegalStateException("Only templates and imported ZIPs can be edited here.")

    /** Turns Python mode on or off to match what was just chosen. */
    private fun detectPython(c: ServerConfig) {
        val source = runCatching { buildSource(c) }.getOrNull() ?: return
        fun has(name: String) = source.resolve(listOf(name))?.isDir == false
        c.python = has("app.py") || has("wsgi.py") || (c.python && (has("main.py") || has("server.py")))
    }

    private fun rootResult(c: ServerConfig): JSONObject {
        persist()
        return JSONObject().put("root", c.rootJson()).put("python", c.python)
            .put("hasProject", !projectDir(c.id).list().isNullOrEmpty())
    }

    @Synchronized
    fun setRootFolder(id: String, treeUri: Uri, name: String): JSONObject {
        val c = editable(id)
        val old = listOfNotNull(c.treeUri) + c.fileUris
        c.rootType = "folder"; c.rootName = name; c.treeUri = treeUri.toString(); c.fileUris = emptyList(); c.localPath = null
        release(old)
        detectPython(c)
        return rootResult(c)
    }

    @Synchronized
    fun setRootFiles(id: String, uris: List<Uri>): JSONObject {
        val c = editable(id)
        c.rootType = "files"; c.treeUri = null; c.fileUris = uris.map { it.toString() }; c.localPath = null
        c.rootName = if (uris.size == 1) "1 file" else "${uris.size} files"
        c.python = false
        return rootResult(c)
    }

    @Synchronized
    fun setRootLocal(id: String, dir: File, name: String, enablePython: Boolean = false): JSONObject {
        val c = editable(id)
        c.rootType = "local"; c.rootName = name; c.treeUri = null; c.fileUris = emptyList(); c.localPath = dir.absolutePath
        c.localStamp = System.currentTimeMillis()
        if (enablePython) c.python = true else detectPython(c)
        return rootResult(c)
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
        configs.values.forEach { arr.put(it.toStorageJson().apply { remove("pin") }) }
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
            if (running.containsKey(c.id) || !c.id.matches(Regex("[A-Za-z0-9-]{1,36}"))) continue
            // A pasted config must not point a server at the app's private settings.
            val projects = File(context.filesDir, "projects").canonicalPath + File.separator
            if (c.rootType == "local" && c.localPath?.let { File(it).canonicalPath.startsWith(projects) } != true) {
                c.rootType = null; c.rootName = ""; c.localPath = null
            }
            configs[c.id] = c        // same id = same server: replace instead of duplicating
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
        running[id]?.let { return JSONObject().put("port", it.port).put("urls", urlsJson(urls(c, it.port))) }
        val cancel = AtomicBoolean(false)
        if (starting.putIfAbsent(id, cancel) != null) throw IllegalStateException("Server is already starting.")

        try {
            val source = buildSource(c) ?: throw IllegalStateException("Choose a folder or files to serve first.")
            if (c.port !in 1024..65535) throw IllegalStateException("Port must be a number from 1024 to 65535.")
            check(!cancel.get()) { "Server start cancelled." }

            // Python mode: copy the folder, start the interpreter and import the app before binding a port,
            // so a broken app.py is reported on the Start button instead of failing on the first request.
            val identity = "${c.rootType}|${c.treeUri}|${c.localPath}|${c.localStamp}"
            val backend = if (c.python) PythonBackend(context, c.id, source, identity).also {
                try { it.start() } catch (t: Throwable) { it.close(); throw t }
            } else null
            if (cancel.get()) {
                backend?.close()
                throw IllegalStateException("Server start cancelled.")
            }

            val host = if (c.lan) null else "127.0.0.1"      // null = all network interfaces
            val usedHere = running.values.map { it.port }.toSet()
            val attempts = if (c.autoPort) 25 else 1
            c.options.pin = c.activePin()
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
                val server = WebServer(host, p, source, c.options, backend, uploadDir) { method, path, status, ms, bytes, remote ->
                    val entry = JSONObject()
                        .put("id", id).put("method", method).put("path", path).put("status", status)
                        .put("ms", ms).put("bytes", bytes).put("remote", remote).put("time", System.currentTimeMillis())
                    val q = logs.getOrPut(id) { ArrayDeque() }
                    synchronized(q) {
                        q.addLast(entry)
                        while (q.size > MAX_LOG) q.removeFirst()
                    }
                    emitter?.invoke("request", entry)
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
            running[id] = Running(started, chosen, backend)
            refreshService()
            return JSONObject().put("port", chosen).put("urls", urlsJson(urls(c, chosen)))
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
        Triple(id, "${c.name} :${r.port}", "http://localhost:${r.port}/")
    }

    // ------------------------------------------------------------------ helpers

    private fun refreshService() {
        if (running.isEmpty()) {
            ServerService.stop(context)
        } else {
            val ports = running.values.map { it.port }.sorted().joinToString(", ")
            val n = running.size
            val shared = running.keys.any { configs[it]?.lan == true }
            ServerService.update(context, if (n == 1) "Serving on port $ports" else "$n servers on ports $ports", shared)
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
        private const val MAX_LOG = 100
        private val CELLULAR_OR_VPN = listOf("rmnet", "ccmni", "pdp", "tun", "ppp", "clat", "v4-", "dummy")
        @Volatile private var instance: ServerManager? = null
        fun get(context: Context): ServerManager =
            instance ?: synchronized(this) { instance ?: ServerManager(context.applicationContext).also { instance = it } }
    }
}
