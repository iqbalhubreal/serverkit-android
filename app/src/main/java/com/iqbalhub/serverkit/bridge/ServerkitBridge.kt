package com.iqbalhub.serverkit.bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.JavascriptInterface
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.iqbalhub.serverkit.server.ProjectTools
import com.iqbalhub.serverkit.server.PythonBackend
import com.iqbalhub.serverkit.server.ScriptRunner
import com.iqbalhub.serverkit.server.ServerManager
import com.iqbalhub.serverkit.server.TreeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class BrowserTabSpec(val id: String, val title: String, val url: String)

/** What the bridge needs from the Activity. */
interface BridgeHost {
    fun runJs(js: String)
    fun pickFolder(callback: (Uri?) -> Unit)
    fun pickFiles(callback: (List<Uri>) -> Unit)
    fun pickDocument(types: Array<String>, callback: (Uri?) -> Unit)
    fun createDocument(name: String, mime: String, callback: (Uri?) -> Unit)
    fun openBrowser(tabs: List<BrowserTabSpec>, selectId: String)
    fun launch(intent: Intent)
    fun requestNotificationPermission()
    fun onUiReady()
}

/**
 * The only door between the web UI and native code:
 *   ServerkitNative.call(requestId, "method.name", jsonArgs)  ->  window.__nativeResolve(requestId, {ok, data|error})
 * and native events (requests, status changes) arrive through window.__nativeEvent(type, payload).
 * Servers live in ServerManager (one per process), so closing the screen never stops them.
 */
class ServerkitBridge(private val context: Context, private val host: BridgeHost) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manager = ServerManager.get(context)

    init {
        manager.emitter = { type, payload ->
            host.runJs("window.__nativeEvent && window.__nativeEvent(${JSONObject.quote(type)}, $payload);")
        }
    }

    /** Detach the screen; servers keep running. */
    fun destroy() {
        manager.emitter = null
        scope.cancel()
    }

    @JavascriptInterface
    fun call(requestId: String, method: String, payloadJson: String) {
        scope.launch {
            try {
                val args = if (payloadJson.isBlank()) JSONObject() else JSONObject(payloadJson)
                dispatch(requestId, method, args)
            } catch (t: Throwable) {
                reject(requestId, t.message ?: "Something went wrong")
            }
        }
    }

    private fun dispatch(id: String, method: String, args: JSONObject) {
        when (method) {
            "app.info" -> resolve(id, JSONObject().put("servers", manager.list()).put("ips", JSONArray(manager.ips()))
                .put("autoStart", if (args.optBoolean("boot")) manager.takeAutoStart() else JSONArray()))
            "app.ready" -> { host.onUiReady(); resolve(id, ok()) }

            "server.add" -> resolve(id, manager.add())
            "server.save" -> { manager.save(args); resolve(id, ok()) }
            "server.remove" -> { manager.remove(args.optString("id")); resolve(id, ok()) }

            "server.pickFolder" -> {
                val sid = args.optString("id")
                host.pickFolder { uri ->
                    if (uri == null) { resolve(id, JSONObject().put("root", JSONObject.NULL)); return@pickFolder }
                    scope.launch {
                        try {
                            runCatching {
                                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            resolve(id, manager.setRootFolder(sid, uri, TreeSource.displayName(context, uri)))
                        } catch (t: Throwable) {
                            reject(id, t.message ?: "Could not open the folder")
                        }
                    }
                }
            }
            "server.pickFiles" -> {
                val sid = args.optString("id")
                host.pickFiles { uris ->
                    if (uris.isEmpty()) { resolve(id, JSONObject().put("root", JSONObject.NULL)); return@pickFiles }
                    scope.launch {
                        try {
                            uris.forEach { u ->
                                runCatching { context.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                            }
                            resolve(id, manager.setRootFiles(sid, uris))
                        } catch (t: Throwable) {
                            reject(id, t.message ?: "Could not open the files")
                        }
                    }
                }
            }
            "server.importZip" -> {
                val sid = args.optString("id")
                host.pickDocument(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) { uri ->
                    if (uri == null) { resolve(id, JSONObject().put("root", JSONObject.NULL)); return@pickDocument }
                    scope.launch {
                        try {
                            val (dir, label) = ProjectTools.extractZip(context, sid, uri)
                            resolve(id, manager.setRootLocal(sid, dir, label))
                        } catch (t: Throwable) {
                            reject(id, t.message ?: "Could not import the ZIP file")
                        }
                    }
                }
            }
            "server.clearRoot" -> { manager.clearRoot(args.optString("id")); resolve(id, ok()) }

            "script.start" -> {
                val path = args.optString("path")
                val file = ProjectTools.existingFile(root(args), path)
                require(file.extension.equals("py", ignoreCase = true)) { "Only .py files can be run" }
                host.requestNotificationPermission()
                ScriptRunner.start(context, args.optString("id"), path, file, args.optString("args"))
                resolve(id, ok())
            }
            "script.status" -> resolve(id, ScriptRunner.status(args.optInt("from")))
            "script.input" -> { ScriptRunner.send(args.optString("text")); resolve(id, ok()) }
            "script.stop" -> { ScriptRunner.stop(); resolve(id, ok()) }

            "pip.list" -> resolve(id, ScriptRunner.packages(context))
            "pip.install" -> {
                val spec = args.optString("spec").trim()
                require(spec.isNotEmpty()) { "Type a package name" }
                host.requestNotificationPermission()
                ScriptRunner.installPackages(context, spec)
                resolve(id, ok())
            }
            "pip.remove" -> { ScriptRunner.removePackage(context, args.optString("name")); resolve(id, ok()) }

            "project.list" -> resolve(id, JSONObject().put("items", ProjectTools.list(root(args), args.optString("path"))))
            "project.read" -> resolve(id, JSONObject().put("text", ProjectTools.read(root(args), args.optString("path"))))
            "project.write" -> { ProjectTools.write(root(args), args.optString("path"), args.optString("text")); resolve(id, ok()) }
            "project.delete" -> { ProjectTools.delete(root(args), args.optString("path")); resolve(id, ok()) }
            "project.folders" -> resolve(id, JSONObject().put("folders", ProjectTools.folders(root(args))))
            "project.preview" -> resolve(id, JSONObject().put("url", ProjectTools.preview(root(args), args.optString("path")) ?: JSONObject.NULL))
            "project.mkdir" -> { ProjectTools.makeFolder(root(args), args.optString("path")); resolve(id, ok()) }
            "project.move" -> { ProjectTools.move(root(args), args.optString("path"), args.optString("to")); resolve(id, ok()) }
            "project.import" -> {
                val dir = ProjectTools.folder(root(args), args.optString("path"))
                host.pickFiles { uris ->
                    if (uris.isEmpty()) { resolve(id, JSONObject().put("count", 0)); return@pickFiles }
                    host.runJs("toast('Copying…')")
                    scope.launch {
                        var count = 0
                        try {
                            uris.forEach { uri ->
                                openPicked(uri).use { ProjectTools.importFile(dir, ProjectTools.displayName(context, uri), it, context.cacheDir) }
                                count++
                            }
                            resolve(id, JSONObject().put("count", count))
                        } catch (t: Throwable) {
                            val added = if (count > 0) " ($count of ${uris.size} added)" else ""
                            reject(id, (t.message ?: "Could not import the file") + added)
                        }
                    }
                }
            }
            "project.replace" -> {
                val dir = root(args)
                val path = args.optString("path")
                ProjectTools.existingFile(dir, path)
                host.pickDocument(arrayOf("*/*")) { uri ->
                    if (uri == null) { resolve(id, JSONObject().put("replaced", false)); return@pickDocument }
                    scope.launch {
                        try {
                            openPicked(uri).use { ProjectTools.replaceFile(dir, path, it, context.cacheDir) }
                            resolve(id, JSONObject().put("replaced", true))
                        } catch (t: Throwable) {
                            reject(id, t.message ?: "Could not replace the file")
                        }
                    }
                }
            }
            "project.saveFile" -> {
                val file = ProjectTools.existingFile(root(args), args.optString("path"))
                saveTo(id, file.name, "application/octet-stream") { out -> file.inputStream().use { it.copyTo(out) } }
            }
            "project.export" -> {
                val dir = root(args)
                saveTo(id, "${dir.name}.zip", "application/zip") { out -> ProjectTools.exportZip(dir, out) }
            }

            "server.clearLog" -> { manager.clearLog(args.optString("id")); resolve(id, ok()) }
            "python.logs" -> resolve(id, JSONObject().put("text", PythonBackend.logs()))
            "python.clearLogs" -> { PythonBackend.clearLogs(); resolve(id, ok()) }

            "server.start" -> {
                host.requestNotificationPermission()       // optional; the server runs either way
                resolve(id, manager.start(args.optString("id")))
            }
            "server.cancelStart" -> resolve(id, ok().put("cancelled", manager.cancelStart(args.optString("id"))))
            "server.stop" -> { manager.stop(args.optString("id")); resolve(id, ok()) }

            "browser.open" -> {
                val arr = args.optJSONArray("tabs") ?: JSONArray()
                val tabs = List(arr.length()) {
                    val o = arr.getJSONObject(it)
                    BrowserTabSpec(o.getString("id"), o.optString("title", "Server"), o.getString("url"))
                }
                if (tabs.isEmpty()) return reject(id, "Start a server first.")
                host.openBrowser(tabs, args.optString("selectId", tabs.first().id))
                resolve(id, ok())
            }

            "qr.make" -> {
                val hints = mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
                val m = QRCodeWriter().encode(args.getString("text"), BarcodeFormat.QR_CODE, 0, 0, hints)
                val sb = StringBuilder(m.width * m.height)
                for (y in 0 until m.height) for (x in 0 until m.width) sb.append(if (m.get(x, y)) '1' else '0')
                resolve(id, JSONObject().put("size", m.width).put("data", sb.toString()))
            }

            "system.copy" -> {
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("Serverkit address", args.optString("text")))
                resolve(id, ok())
            }
            "system.open" -> {
                val url = args.optString("url")
                if (!url.startsWith("http://") && !url.startsWith("https://")) return reject(id, "Not a web address")
                host.launch(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                resolve(id, ok())
            }

            else -> reject(id, "Unknown method: $method")
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun ok() = JSONObject().put("ok", true)

    private fun root(args: JSONObject) = manager.localRoot(args.optString("id"))

    private fun openPicked(uri: Uri) = context.contentResolver.openInputStream(uri)
        ?: throw IllegalStateException("Could not read the selected file")

    /** Asks where to save, then writes there. Resolves with saved=false if the picker was cancelled. */
    private fun saveTo(id: String, name: String, mime: String, write: (java.io.OutputStream) -> Unit) {
        host.createDocument(name, mime) { uri ->
            if (uri == null) { resolve(id, JSONObject().put("saved", false)); return@createDocument }
            scope.launch {
                try {
                    context.contentResolver.openOutputStream(uri, "wt")?.use(write)
                        ?: throw IllegalStateException("Could not write the file")
                    resolve(id, JSONObject().put("saved", true))
                } catch (t: Throwable) {
                    reject(id, t.message ?: "Could not save")
                }
            }
        }
    }

    private fun resolve(id: String, data: JSONObject) {
        host.runJs("window.__nativeResolve && window.__nativeResolve(${JSONObject.quote(id)}, " +
            JSONObject().put("ok", true).put("data", data).toString() + ");")
    }

    private fun reject(id: String, message: String) {
        host.runJs("window.__nativeResolve && window.__nativeResolve(${JSONObject.quote(id)}, " +
            JSONObject().put("ok", false).put("error", message).toString() + ");")
    }
}
