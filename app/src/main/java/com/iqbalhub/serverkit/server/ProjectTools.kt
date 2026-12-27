package com.iqbalhub.serverkit.server

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipInputStream

/**
 * Helpers for creating local project folders inside app storage:
 * - Importing a .zip archive safely (Zip Slip protected, size/file capped, unwraps single root dir)
 * - Generating ready-to-run starter templates: small ones live here as strings, the framework
 *   templates live in assets/templates/<id>/ with their libraries bundled, so all work offline
 */
object ProjectTools {

    private const val MAX_FILES = 5000
    private const val MAX_BYTES = 200L * 1024 * 1024

    // Minimal valid WebAssembly module exporting add(i32, i32) -> i32 (41 bytes)
    private val ADD_WASM = byteArrayOf(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
        0x01, 0x07, 0x01, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f,
        0x03, 0x02, 0x01, 0x00,
        0x07, 0x07, 0x01, 0x03, 0x61, 0x64, 0x64, 0x00, 0x00,
        0x0a, 0x09, 0x01, 0x07, 0x00, 0x20, 0x00, 0x20, 0x01, 0x6a, 0x0b
    )

    private class Bundled(val label: String, val python: Boolean, val libs: List<String> = emptyList())

    /** Templates stored in assets/templates/<id>/; `libs` are copied from assets/templates/lib/ into lib/. */
    private val BUNDLED = mapOf(
        "react" to Bundled("React Starter", false,
            listOf("react.js", "react.LICENSE.txt", "babel.js", "babel.LICENSE.txt")),
        "vue" to Bundled("Vue Starter", false, listOf("vue.js", "vue.LICENSE.txt")),
        "tailwind" to Bundled("Tailwind Starter", false, listOf("tailwind.js", "tailwind.LICENSE.txt")),
        "pwa" to Bundled("PWA Starter", false),
        "sqlite" to Bundled("SQLite WASM Starter", false, listOf("sqlite3.mjs", "sqlite3.wasm", "sqlite3.LICENSE.txt")),
        "htmx" to Bundled("HTMX Starter", true, listOf("htmx.js", "htmx.LICENSE.txt")),
        "bottle" to Bundled("Bottle Starter", true)
    )

    private fun copyAsset(context: Context, path: String, target: File) {
        target.parentFile?.mkdirs()
        context.assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } }
    }

    private fun projectDir(context: Context, serverId: String): File =
        File(context.filesDir, "projects/$serverId")

    private const val MAX_EDIT_BYTES = 512 * 1024

    /** Builds the new project next to the old one and only replaces it once that fully worked. */
    private fun <T> replaceProject(context: Context, serverId: String, build: (File) -> T): File {
        val target = projectDir(context, serverId)
        val staging = File(target.path + ".new")
        val old = File(target.path + ".old")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            build(staging)
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }
        old.deleteRecursively()
        if (target.exists() && !target.renameTo(old)) throw IllegalStateException("Could not replace the project.")
        if (!staging.renameTo(target)) {
            old.renameTo(target)
            throw IllegalStateException("Could not save the project.")
        }
        old.deleteRecursively()
        return target
    }

    // ------------------------------------------------------------------ built-in editor

    private fun inside(root: File, rel: String): File {
        val file = if (rel.isEmpty()) root else File(root, rel)
        val canonical = file.canonicalPath
        val base = root.canonicalPath
        require(canonical == base || canonical.startsWith(base + File.separator)) { "Bad file path" }
        return file
    }

    fun list(root: File, rel: String): JSONArray {
        val items = inside(root, rel).listFiles().orEmpty()
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
        val out = JSONArray()
        items.forEach { out.put(JSONObject().put("name", it.name).put("dir", it.isDirectory).put("size", it.length())) }
        return out
    }

    fun read(root: File, rel: String): String {
        val file = inside(root, rel)
        require(file.isFile) { "File not found" }
        require(file.length() <= MAX_EDIT_BYTES) { "Too large to edit (over 512 KB)." }
        val bytes = file.readBytes()
        require(bytes.none { it == 0.toByte() }) { "This is not a text file." }
        return bytes.toString(Charsets.UTF_8)
    }

    fun write(root: File, rel: String, text: String) {
        require(rel.isNotBlank()) { "Enter a file name" }
        val file = inside(root, rel)
        require(!file.isDirectory) { "That name is a folder" }
        file.parentFile?.mkdirs()
        file.writeText(text, Charsets.UTF_8)
    }

    fun delete(root: File, rel: String) {
        val file = inside(root, rel)
        require(file.canonicalPath != root.canonicalPath) { "Bad file path" }
        file.deleteRecursively()
    }

    fun exportZip(root: File, out: OutputStream) {
        ZipOutputStream(out).use { zip ->
            root.walkTopDown().filter { it.isFile }.forEach { file ->
                zip.putNextEntry(ZipEntry(file.relativeTo(root).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    /** Extracts a ZIP file URI into app storage and returns (servingDir, displayName). */
    fun extractZip(context: Context, serverId: String, uri: Uri): Pair<File, String> {
        val target = replaceProject(context, serverId) { target ->
        val rootPrefix = target.canonicalPath + File.separator
        var files = 0
        var totalBytes = 0L

        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not read the selected ZIP file.")

        input.use { stream ->
            ZipInputStream(stream).use { zis ->
                val buf = ByteArray(8192)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name.replace('\\', '/')
                    if (name.isBlank() || name.startsWith("/") || name.split('/').any { it == ".." }) {
                        zis.closeEntry()
                        continue
                    }
                    val out = File(target, name)
                    if (!out.canonicalPath.startsWith(rootPrefix)) {
                        zis.closeEntry()
                        continue
                    }
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        if (++files > MAX_FILES) {
                            throw IllegalStateException("ZIP has too many files (limit $MAX_FILES).")
                        }
                        out.parentFile?.mkdirs()
                        out.outputStream().use { fos ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                totalBytes += n
                                if (totalBytes > MAX_BYTES) {
                                    throw IllegalStateException("ZIP is too large when extracted (limit ${MAX_BYTES / 1048576} MB).")
                                }
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
        }

        if (files == 0) {
            throw IllegalStateException("The selected ZIP file is empty.")
        }
        }

        // If the ZIP wraps everything in a single top-level folder (like GitHub downloads), serve that folder directly.
        val top = target.listFiles()?.filter { it.name != "__MACOSX" } ?: emptyList()
        val serveDir = if (top.size == 1 && top[0].isDirectory) top[0] else target
        val displayName = zipDisplayName(context, uri)
        return serveDir to displayName
    }

    private fun zipDisplayName(context: Context, uri: Uri): String {
        val raw = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: "Imported ZIP"
        return raw.removeSuffix(".zip").ifBlank { "Imported ZIP" }
    }

    /** Creates a ready-to-serve starter template and returns (dir, label, enablePython). */
    fun createTemplate(context: Context, serverId: String, templateId: String): Triple<File, String, Boolean> {
        val bundled = BUNDLED[templateId]
        val (label, python) = if (bundled != null) bundled.label to bundled.python else when (templateId) {
            "html" -> "HTML Starter" to false
            "wasm" -> "WASM Demo" to false
            "flask" -> "Flask API Demo" to true
            else -> throw IllegalArgumentException("Unknown template: $templateId")
        }
        val target = replaceProject(context, serverId) { dir ->
            if (bundled != null) {
                val folder = "templates/$templateId"
                context.assets.list(folder).orEmpty().forEach { copyAsset(context, "$folder/$it", File(dir, it)) }
                bundled.libs.forEach { copyAsset(context, "templates/lib/$it", File(dir, "lib/$it")) }
            } else when (templateId) {
                "html" -> File(dir, "index.html").writeText(HTML_TEMPLATE, Charsets.UTF_8)
                "wasm" -> {
                    File(dir, "add.wasm").writeBytes(ADD_WASM)
                    File(dir, "serverkit.json").writeText("{\n  \"coi\": true\n}\n", Charsets.UTF_8)
                    File(dir, "index.html").writeText(WASM_TEMPLATE, Charsets.UTF_8)
                }
                else -> {
                    File(dir, "app.py").writeText(FLASK_APP_TEMPLATE, Charsets.UTF_8)
                    File(dir, "index.html").writeText(FLASK_HTML_TEMPLATE, Charsets.UTF_8)
                }
            }
        }
        return Triple(target, label, python)
    }

    private const val HTML_TEMPLATE = """<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <link rel="icon" href="data:," />
  <title>Serverkit HTML Starter</title>
  <style>
    :root { color-scheme: light dark; font-family: system-ui, sans-serif; }
    body { margin: 0; padding: 28px; max-width: 680px; line-height: 1.5; }
    .card { padding: 20px; border-radius: 14px; border: 1px solid #8884; margin-top: 16px; }
    button { background: #0F766E; color: #fff; border: 0; padding: 10px 16px; border-radius: 10px; font-weight: 600; cursor: pointer; }
  </style>
</head>
<body>
  <h1>Serverkit HTML Starter</h1>
  <p>Tap <b>Edit files</b> in Serverkit, change this page and save to see live reload.</p>
  <div class="card">
    <p id="clock">Loading clock…</p>
    <button id="btn">Clicked 0 times</button>
  </div>
  <script>
    let count = 0;
    const btn = document.getElementById('btn');
    btn.onclick = () => { count++; btn.textContent = 'Clicked ' + count + ' times'; console.log('Button click:', count); };
    const tick = () => document.getElementById('clock').textContent = 'Local time: ' + new Date().toLocaleTimeString();
    tick(); setInterval(tick, 1000);
  </script>
</body>
</html>
"""

    private const val WASM_TEMPLATE = """<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <link rel="icon" href="data:," />
  <title>Serverkit WASM Demo</title>
  <style>
    :root { color-scheme: light dark; font-family: system-ui, sans-serif; }
    body { margin: 0; padding: 28px; max-width: 680px; line-height: 1.5; }
    .card { padding: 20px; border-radius: 14px; border: 1px solid #8884; margin-top: 16px; display: grid; gap: 12px; }
    .row { display: flex; gap: 8px; align-items: center; }
    input { width: 84px; padding: 8px 10px; border-radius: 8px; border: 1px solid #8886; font-size: 16px; }
    button { background: #0F766E; color: #fff; border: 0; padding: 9px 14px; border-radius: 10px; font-weight: 600; cursor: pointer; }
    code { padding: 2px 6px; border-radius: 6px; background: #8882; }
  </style>
</head>
<body>
  <h1>WebAssembly Demo</h1>
  <p>Running <code>add.wasm</code> via <code>WebAssembly.instantiateStreaming</code>.</p>
  <div class="card">
    <div>Cross-origin isolated (<code>SharedArrayBuffer</code>): <strong id="coi">checking…</strong></div>
    <div class="row">
      <input id="a" type="number" value="19" />
      <span>+</span>
      <input id="b" type="number" value="23" />
      <button id="calc">Compute</button>
    </div>
    <div id="out">Loading WASM module…</div>
  </div>
  <script>
    document.getElementById('coi').textContent = window.crossOriginIsolated ? 'Enabled ✓' : 'Disabled';
    WebAssembly.instantiateStreaming(fetch('/add.wasm'))
      .then(({ instance }) => {
        const add = instance.exports.add;
        const run = () => {
          const a = parseInt(document.getElementById('a').value, 10) || 0;
          const b = parseInt(document.getElementById('b').value, 10) || 0;
          const r = add(a, b);
          document.getElementById('out').textContent = 'WASM result: ' + a + ' + ' + b + ' = ' + r;
          console.log('add.wasm:', a, '+', b, '=', r);
        };
        document.getElementById('calc').onclick = run;
        run();
      })
      .catch(err => {
        console.error(err);
        document.getElementById('out').textContent = 'Error: ' + err.message;
      });
  </script>
</body>
</html>
"""

    private const val FLASK_APP_TEMPLATE = """from flask import Flask, jsonify, request
import sys

app = Flask(__name__)

@app.get("/api/hello")
def hello():
    return jsonify(msg="Hello from Flask inside Serverkit!", python=sys.version.split()[0])

@app.post("/api/echo")
def echo():
    return jsonify(received=request.get_json(silent=True) or {})

if __name__ == "__main__":
    app.run(port=5000)
"""

    private const val FLASK_HTML_TEMPLATE = """<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <link rel="icon" href="data:," />
  <title>Serverkit Flask Demo</title>
  <style>
    :root { color-scheme: light dark; font-family: system-ui, sans-serif; }
    body { margin: 0; padding: 28px; max-width: 680px; line-height: 1.5; }
    button { background: #0F766E; color: #fff; border: 0; padding: 10px 16px; border-radius: 10px; font-weight: 600; cursor: pointer; margin-right: 8px; }
    pre { padding: 14px; border-radius: 10px; background: #8882; overflow-x: auto; }
  </style>
</head>
<body>
  <h1>Flask API Demo</h1>
  <p>Both this page and <code>/api/*</code> live on the same origin.</p>
  <button id="hello">GET /api/hello</button>
  <button id="echo">POST /api/echo</button>
  <pre id="out">Tap a button to call Flask.</pre>
  <script>
    const out = document.getElementById('out');
    document.getElementById('hello').onclick = async () => {
      const r = await fetch('/api/hello');
      out.textContent = JSON.stringify(await r.json(), null, 2);
    };
    document.getElementById('echo').onclick = async () => {
      const r = await fetch('/api/echo', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ from: 'Serverkit browser', ts: Date.now() })
      });
      out.textContent = JSON.stringify(await r.json(), null, 2);
    };
  </script>
</body>
</html>
"""
}
