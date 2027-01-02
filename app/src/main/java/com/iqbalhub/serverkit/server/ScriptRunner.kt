package com.iqbalhub.serverkit.server

import android.content.Context
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Runs one Python script from a project, without a web server (serverkit_run.py does the work).
 * It lives for as long as the process, so a long render carries on while the screen is closed.
 */
object ScriptRunner {

    /** The file name of the script that is running, or null. */
    @Volatile var runningName: String? = null
        private set

    /** Set by ServerManager, which keeps the foreground service alive while a script runs. */
    @Volatile var onChange: (() -> Unit)? = null

    private var projectId = ""
    private var path = ""
    private var name = ""
    private var generation = 0

    /** Starts the Python runtime once, whoever asks first. */
    @Synchronized
    fun python(context: Context): Python {
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(context.applicationContext))
            // Packages installed on the phone become importable for scripts and servers alike.
            runCatching { Python.getInstance().getModule("serverkit_pip").callAttr("activate", packageDir(context)) }
        }
        return Python.getInstance()
    }

    private fun module(): PyObject = Python.getInstance().getModule("serverkit_run")

    private fun packageDir(context: Context) = File(context.filesDir, "pylibs").absolutePath

    fun start(context: Context, serverId: String, rel: String, file: File, args: String) =
        begin(context, serverId, rel, file.name) { it.callAttr("start", file.absolutePath, args) }

    fun installPackages(context: Context, spec: String) =
        begin(context, "", "", "pip install $spec") { it.callAttr("install_packages", spec, packageDir(context)) }

    fun packages(context: Context): JSONObject =
        JSONObject(python(context).getModule("serverkit_pip").callAttr("installed", packageDir(context)).toString())

    fun removePackage(context: Context, name: String) {
        require(runningName == null) { "Wait until the running job has finished." }
        python(context).getModule("serverkit_pip").callAttr("remove", name, packageDir(context))
    }

    /** `launch` starts the job in Python and throws if one is already running. */
    private fun begin(context: Context, serverId: String, rel: String, label: String, launch: (PyObject) -> Unit) {
        val module = python(context).getModule("serverkit_run")
        val mine = synchronized(this) {
            launch(module)
            projectId = serverId
            path = rel
            name = label
            runningName = label
            ++generation
        }
        onChange?.invoke()
        thread(name = "script-watch") {
            runCatching { module.callAttr("wait") }
            val latest = synchronized(this) { (mine == generation).also { if (it) runningName = null } }
            if (latest) onChange?.invoke()
        }
    }

    fun status(from: Int): JSONObject {
        if (!Python.isStarted()) return JSONObject().put("running", false).put("text", "").put("next", 0)
        val out = JSONObject(module().callAttr("status", from).toString())
        synchronized(this) { if (name.isNotEmpty()) out.put("id", projectId).put("path", path).put("name", name) }
        return out
    }

    fun send(text: String) { if (Python.isStarted()) module().callAttr("send", text) }

    fun stop() { if (runningName != null) runCatching { module().callAttr("stop") } }
}
