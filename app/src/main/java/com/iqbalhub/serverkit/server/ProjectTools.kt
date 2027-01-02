package com.iqbalhub.serverkit.server

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipInputStream

/**
 * Helpers for creating local project folders inside app storage:
 * - Importing a .zip archive safely (Zip Slip protected, size/file capped, unwraps single root dir)
 * - The file manager's operations on those folders
 */
object ProjectTools {

    private const val MAX_FILES = 5000
    private const val MAX_BYTES = 200L * 1024 * 1024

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

    // ------------------------------------------------------------------ file manager

    private const val MAX_IMPORT_BYTES = 500L * 1024 * 1024
    private const val MAX_PREVIEW_BYTES = 4L * 1024 * 1024
    private val PREVIEW_TYPES = mapOf(
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif",
        "webp" to "image/webp", "bmp" to "image/bmp", "ico" to "image/x-icon", "svg" to "image/svg+xml"
    )

    private fun validName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && name.length <= 200 &&
            name.none { it == '/' || it == '\\' || it < ' ' }

    /** Turns a name reported by another app into a safe file name. */
    private fun cleanName(raw: String): String {
        val name = raw.substringAfterLast('/').substringAfterLast('\\').filter { it >= ' ' }.trim().takeLast(200)
        return if (validName(name)) name else "file"
    }

    /** "cat.png", then "cat (2).png", ... so importing never overwrites anything. */
    private fun unusedName(dir: File, name: String): File {
        var file = File(dir, name)
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (file.exists()) file = File(dir, "$stem (${n++})$ext")
        return file
    }

    /** Copies to a temporary file first, so a failed or cancelled copy leaves the project untouched. */
    private fun copyInto(target: File, input: InputStream, tmpDir: File) {
        val tmp = File.createTempFile("import", ".part", tmpDir)
        try {
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    require(total <= MAX_IMPORT_BYTES) { "That file is over ${MAX_IMPORT_BYTES / 1048576} MB." }
                    out.write(buf, 0, n)
                }
            }
            if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true)
        } finally {
            tmp.delete()
        }
    }

    fun folder(root: File, rel: String): File =
        inside(root, rel).also { require(it.isDirectory) { "Folder not found" } }

    fun existingFile(root: File, rel: String): File =
        inside(root, rel).also { require(it.isFile) { "File not found" } }

    /** Adds a file to the folder and returns the name it was saved under. */
    fun importFile(dir: File, displayName: String, input: InputStream, tmpDir: File): String {
        val target = unusedName(dir, cleanName(displayName))
        copyInto(target, input, tmpDir)
        return target.name
    }

    /** Gives an existing file new contents and keeps its name, so links to it still work. */
    fun replaceFile(root: File, rel: String, input: InputStream, tmpDir: File) =
        copyInto(existingFile(root, rel), input, tmpDir)

    fun makeFolder(root: File, rel: String) {
        val dir = inside(root, rel)
        require(validName(rel.substringAfterLast('/'))) { "That name is not allowed" }
        require(!dir.exists()) { "Something with that name already exists" }
        require(dir.mkdirs()) { "Could not create the folder" }
    }

    /** Renames or moves a file or folder. Never overwrites. */
    fun move(root: File, from: String, to: String) {
        val source = inside(root, from)
        val target = inside(root, to)
        require(source.exists() && source.canonicalPath != root.canonicalPath) { "File not found" }
        require(validName(to.substringAfterLast('/'))) { "That name is not allowed" }
        require(!target.canonicalPath.startsWith(source.canonicalPath + File.separator)) { "A folder cannot go inside itself" }
        require(!target.exists()) { "Something with that name already exists there" }
        require(target.parentFile?.isDirectory == true) { "Folder not found" }
        require(source.renameTo(target)) { "Could not move it" }
    }

    /** Every folder in the project as a relative path; "" is the top. */
    fun folders(root: File): JSONArray {
        val out = JSONArray()
        root.walkTopDown().filter { it.isDirectory }.take(500)
            .map { it.relativeTo(root).invariantSeparatorsPath }.sorted().forEach { out.put(it) }
        return out
    }

    /** A data: URL for showing an image in the app, or null if it is not a small image. */
    fun preview(root: File, rel: String): String? {
        val file = existingFile(root, rel)
        val type = PREVIEW_TYPES[file.extension.lowercase()] ?: return null
        if (file.length() > MAX_PREVIEW_BYTES) return null
        return "data:$type;base64," + Base64.getEncoder().encodeToString(file.readBytes())
    }

    fun displayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "file"

    fun delete(root: File, rel: String) {
        val file = inside(root, rel)
        require(file.canonicalPath != root.canonicalPath) { "Bad file path" }
        file.deleteRecursively()
    }

    fun exportZip(root: File, out: OutputStream) {
        ZipOutputStream(out).use { zip ->
            root.walkTopDown().filter { it != root }.forEach { file ->
                val path = file.relativeTo(root).invariantSeparatorsPath
                if (file.isFile) {
                    zip.putNextEntry(ZipEntry(path))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                } else if (file.list().isNullOrEmpty()) {
                    zip.putNextEntry(ZipEntry("$path/"))      // keep empty folders
                    zip.closeEntry()
                }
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
}
