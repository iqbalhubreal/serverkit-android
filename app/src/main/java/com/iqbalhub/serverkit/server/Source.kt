package com.iqbalhub.serverkit.server

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/** One file or folder that can be served. */
class Node(
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val lastModified: Long,
    val mime: String,
    val uri: Uri?,        // files: where to read the bytes
    val docId: String?    // tree folders: id used to list children; local folders: absolute path
)

/** Something a server can serve: a picked folder tree, a handful of picked files, or a local app folder. */
interface Source {
    val label: String
    val root: Node
    fun resolve(segments: List<String>): Node?
    fun children(dir: Node): List<Node>
    fun open(node: Node, start: Long, length: Long): InputStream

    /** A number that changes when something in the source changes (used by live reload). */
    fun signature(limit: Int = 3000): Long
}

object Mime {
    private val textual = setOf("html", "htm", "css", "js", "mjs", "jsx", "json", "txt", "md", "svg", "xml", "csv", "webmanifest", "map")
    private val known = mapOf(
        "html" to "text/html", "htm" to "text/html", "css" to "text/css",
        "js" to "text/javascript", "mjs" to "text/javascript", "jsx" to "text/javascript", "json" to "application/json",
        "map" to "application/json", "webmanifest" to "application/manifest+json",
        "wasm" to "application/wasm", "glb" to "model/gltf-binary", "gltf" to "model/gltf+json", "svg" to "image/svg+xml", "ico" to "image/x-icon",
        "txt" to "text/plain", "md" to "text/markdown", "xml" to "application/xml", "csv" to "text/csv",
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif",
        "webp" to "image/webp", "avif" to "image/avif",
        "woff" to "font/woff", "woff2" to "font/woff2", "ttf" to "font/ttf", "otf" to "font/otf",
        "mp4" to "video/mp4", "webm" to "video/webm", "mp3" to "audio/mpeg", "wav" to "audio/wav",
        "ogg" to "audio/ogg", "pdf" to "application/pdf", "zip" to "application/zip"
    )

    fun forName(name: String, providerMime: String = ""): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        val base = known[ext]
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: providerMime.takeIf { it.contains('/') && it != "application/octet-stream" }
            ?: "application/octet-stream"
        return if (ext in textual && !base.contains("charset")) "$base; charset=utf-8" else base
    }
}

/** Opens [length] bytes of [uri] starting at [start]; closing the stream closes the file. */
fun openRange(resolver: ContentResolver, uri: Uri, start: Long, length: Long): InputStream {
    val pfd = resolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException(uri.toString())
    val fis = FileInputStream(pfd.fileDescriptor)
    try {
        if (start > 0) {
            try {
                fis.channel.position(start)
            } catch (e: Exception) {
                // Not seekable: skip forward instead.
                var left = start
                while (left > 0) {
                    val n = fis.skip(left)
                    if (n <= 0) break
                    left -= n
                }
            }
        }
    } catch (e: Throwable) {
        runCatching { pfd.close() }
        throw e
    }
    return object : InputStream() {
        private var remaining = length

        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = fis.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = fis.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() {
            try { fis.close() } finally { runCatching { pfd.close() } }
        }
    }
}

// ---------------------------------------------------------------------------------------------

/**
 * A folder picked with the system folder picker. Android only gives us content:// URIs for it,
 * so we list children through DocumentsContract (one query per folder, cached for a moment)
 * and stream files straight from their URIs.
 */
class TreeSource(
    private val context: Context,
    private val treeUri: Uri,
    override val label: String
) : Source {
    private val resolver = context.contentResolver
    private val rootId = DocumentsContract.getTreeDocumentId(treeUri)
    override val root = Node(label, true, 0, 0, "", null, rootId)

    private class Cached(val at: Long, val items: List<Node>)

    private val cache = ConcurrentHashMap<String, Cached>()

    override fun children(dir: Node): List<Node> {
        val id = dir.docId ?: return emptyList()
        val now = System.currentTimeMillis()
        cache[id]?.let { if (now - it.at < TTL_MS) return it.items }
        val items = query(id)
        if (cache.size > 400) cache.clear()
        cache[id] = Cached(now, items)
        return items
    }

    override fun resolve(segments: List<String>): Node? {
        var cur = root
        for (seg in segments) {
            if (!cur.isDir) return null
            cur = children(cur).firstOrNull { it.name == seg } ?: return null
        }
        return cur
    }

    override fun open(node: Node, start: Long, length: Long): InputStream =
        openRange(resolver, node.uri ?: throw FileNotFoundException(node.name), start, length)

    override fun signature(limit: Int): Long {
        var h = 1125899906842597L
        var count = 0
        val queue = ArrayDeque<Node>()
        queue.add(root)
        while (queue.isNotEmpty() && count < limit) {
            val dir = queue.removeFirst()
            for (n in query(dir.docId ?: continue)) {      // fresh listing, not the cache
                if (n.isDir && n.name in SKIP_DIRS) continue
                h = 31 * h + n.name.hashCode()
                h = 31 * h + n.size
                h = 31 * h + n.lastModified
                if (n.isDir) queue.add(n)
                if (++count >= limit) break
            }
        }
        return h
    }

    private fun query(parentId: String): List<Node> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val out = ArrayList<Node>()
        try {
            resolver.query(childrenUri, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val providerMime = c.getString(2) ?: ""
                    val isDir = providerMime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    val modified = if (c.isNull(4)) 0L else c.getLong(4)
                    out.add(
                        Node(
                            name, isDir, size, modified,
                            if (isDir) "" else Mime.forName(name, providerMime),
                            if (isDir) null else DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
                            if (isDir) id else null
                        )
                    )
                }
            }
        } catch (e: Exception) {
            // Folder deleted or access revoked: behave as an empty folder.
        }
        return out
    }

    companion object {
        private const val TTL_MS = 1500L
        private val SKIP_DIRS = setOf(".git", "node_modules", ".idea", ".gradle")

        /** Name of the folder the user picked, for display. */
        fun displayName(context: Context, treeUri: Uri): String {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
            return runCatching {
                context.contentResolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Folder"
        }
    }
}

// ---------------------------------------------------------------------------------------------

/** A few individually picked files, shown as one flat folder. */
class FilesSource(
    private val context: Context,
    uris: List<Uri>,
    override val label: String
) : Source {
    private val resolver = context.contentResolver
    private val files: List<Node>
    override val root = Node(label, true, 0, 0, "", null, null)

    init {
        val used = HashSet<String>()
        val list = ArrayList<Node>()
        for (uri in uris) {
            var name = "file"
            var size = 0L
            var modified = 0L
            runCatching {
                resolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (ni >= 0) c.getString(ni)?.takeIf { it.isNotBlank() }?.let { name = it }
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                        val mi = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                        if (mi >= 0 && !c.isNull(mi)) modified = c.getLong(mi)
                    }
                }
            }
            name = name.substringAfterLast('/').ifBlank { "file" }
            var unique = name
            var n = 1
            while (!used.add(unique)) {
                val dot = name.lastIndexOf('.')
                unique = if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
                n++
            }
            list.add(Node(unique, false, size, modified, Mime.forName(unique, resolver.getType(uri) ?: ""), uri, null))
        }
        files = list
    }

    override fun children(dir: Node): List<Node> = if (dir === root) files else emptyList()

    override fun resolve(segments: List<String>): Node? = when (segments.size) {
        0 -> root
        1 -> files.firstOrNull { it.name == segments[0] }
        else -> null
    }

    override fun open(node: Node, start: Long, length: Long): InputStream =
        openRange(resolver, node.uri ?: throw FileNotFoundException(node.name), start, length)

    override fun signature(limit: Int): Long {
        var h = 7L
        files.forEach { h = 31 * h + it.name.hashCode(); h = 31 * h + it.size; h = 31 * h + it.lastModified }
        return h
    }
}

// ---------------------------------------------------------------------------------------------

/** A real directory inside app storage (used for imported ZIP projects). */
class LocalDirSource(
    private val baseDir: File,
    override val label: String
) : Source {
    private val rootCanonical = baseDir.canonicalPath + File.separator
    override val root = Node(label, true, 0, baseDir.lastModified(), "", null, baseDir.absolutePath)

    private fun toNode(f: File): Node = Node(
        name = f.name,
        isDir = f.isDirectory,
        size = if (f.isFile) f.length() else 0L,
        lastModified = f.lastModified(),
        mime = if (f.isDirectory) "" else Mime.forName(f.name),
        uri = null,
        docId = f.absolutePath
    )

    override fun children(dir: Node): List<Node> {
        val f = dir.docId?.let { File(it) } ?: return emptyList()
        if (!f.isDirectory) return emptyList()
        return f.listFiles()?.map { toNode(it) } ?: emptyList()
    }

    override fun resolve(segments: List<String>): Node? {
        if (segments.isEmpty()) return root
        var cur = baseDir
        for (seg in segments) cur = File(cur, seg)
        val canon = cur.canonicalPath
        if (canon != baseDir.canonicalPath && !canon.startsWith(rootCanonical)) return null
        if (!cur.exists()) return null
        return toNode(cur)
    }

    override fun open(node: Node, start: Long, length: Long): InputStream {
        val f = node.docId?.let { File(it) } ?: throw FileNotFoundException(node.name)
        val canon = f.canonicalPath
        if (!canon.startsWith(rootCanonical) || !f.isFile) throw FileNotFoundException(node.name)
        val fis = FileInputStream(f)
        try {
            if (start > 0) fis.channel.position(start)
        } catch (t: Throwable) {
            runCatching { fis.close() }
            throw t
        }
        return object : InputStream() {
            private var remaining = length

            override fun read(): Int {
                if (remaining <= 0) return -1
                val b = fis.read()
                if (b >= 0) remaining--
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = fis.read(b, off, minOf(len.toLong(), remaining).toInt())
                if (n > 0) remaining -= n
                return n
            }

            override fun close() {
                fis.close()
            }
        }
    }

    override fun signature(limit: Int): Long {
        var h = 1125899906842597L
        var count = 0
        val queue = ArrayDeque<File>()
        queue.add(baseDir)
        while (queue.isNotEmpty() && count < limit) {
            val d = queue.removeFirst()
            for (f in d.listFiles() ?: emptyArray()) {
                if (f.isDirectory && f.name in SKIP_DIRS) continue
                h = 31 * h + f.name.hashCode()
                h = 31 * h + (if (f.isFile) f.length() else 0L)
                h = 31 * h + f.lastModified()
                if (f.isDirectory) queue.add(f)
                if (++count >= limit) break
            }
        }
        return h
    }

    companion object {
        private val SKIP_DIRS = setOf(".git", "node_modules", ".idea", ".gradle", "__pycache__")
    }
}
