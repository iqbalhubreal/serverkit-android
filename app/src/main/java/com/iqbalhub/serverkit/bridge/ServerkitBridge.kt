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
    fun pickZip(callback: (Uri?) -> Unit)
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
            "app.info" -> resolve(id, JSONObject().put("servers", manager.list()).put("ips", JSONArray(manager.ips())))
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
                host.pickZip { uri ->
                    if (uri == null) { resolve(id, JSONObject().put("root", JSONObject.NULL)); return@pickZip }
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
            "server.createTemplate" -> {
                val sid = args.optString("id")
                val tpl = args.optString("template")
                val (dir, label, enablePython) = ProjectTools.createTemplate(context, sid, tpl)
                resolve(id, manager.setRootLocal(sid, dir, label, enablePython))
            }
            "server.clearRoot" -> { manager.clearRoot(args.optString("id")); resolve(id, ok()) }

            "config.export" -> resolve(id, JSONObject().put("json", manager.exportConfigs()))
            "config.import" -> {
                val count = manager.importConfigs(args.optString("json"))
                resolve(id, JSONObject().put("count", count).put("servers", manager.list()))
            }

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

    private fun resolve(id: String, data: JSONObject) {
        host.runJs("window.__nativeResolve && window.__nativeResolve(${JSONObject.quote(id)}, " +
            JSONObject().put("ok", true).put("data", data).toString() + ");")
    }

    private fun reject(id: String, message: String) {
        host.runJs("window.__nativeResolve && window.__nativeResolve(${JSONObject.quote(id)}, " +
            JSONObject().put("ok", false).put("error", message).toString() + ");")
    }
}
