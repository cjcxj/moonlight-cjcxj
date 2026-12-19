package local.crown.host

import android.content.*
import android.database.*
import android.net.Uri
import android.os.*
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as Doc
import java.io.*
import java.net.*
import java.util.concurrent.*
import org.json.*

class NetworkDocuments : ContentProvider() {
    private data class Request(val docId: String, val children: Boolean)
    private data class HostFile(val name: String, val size: Long, val modified: Long)
    @Volatile private var uploadHandler: Handler? = null
    @Volatile private var pending: CompletableFuture<Unit>? = null
    override fun onCreate() = true.also {
        uploadHandler = Handler(HandlerThread("NetworkDocuments-upload").apply { start() }.looper)
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val req = request(uri)
        val cols = projection?.toList()?.toTypedArray() ?: DEFAULT_PROJECTION
        val cursor = MatrixCursor(cols)
        if (req.children) {
            if (req.docId != ROOT) throw FileNotFoundException("Not a directory")
            awaitPending(); files().forEach { cursor.addRow(row(cols, it)) }
        } else {
            if (!validName(req.docId)) throw FileNotFoundException("Invalid document")
            awaitPending(); files().firstOrNull { it.name == req.docId }?.let { cursor.addRow(row(cols, it)) }
        }
        return cursor
    }
    override fun getType(uri: Uri): String? = runCatching {
        request(uri).let { if (it.children || it.docId == ROOT) MIME_DIR else if (validName(it.docId)) MIME_JSON else null }
    }.getOrNull()
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val req = request(uri)
        if (req.children || req.docId == ROOT || !validName(req.docId)) throw FileNotFoundException("Not a file")
        awaitPending()
        return when (mode) { "r" -> openRead(req.docId); "wt" -> openWrite(req.docId)
            else -> throw IllegalArgumentException("Unsupported mode: $mode") }
    }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_CREATE) return super.call(method, arg, extras)
        val parent = extras?.get("uri") as? Uri ?: throw FileNotFoundException("Missing parent URI")
        if (request(parent).docId != ROOT) throw FileNotFoundException("Not the test root")
        val name = extras?.getString(Doc.COLUMN_DISPLAY_NAME) ?: throw IllegalArgumentException("Missing display name")
        if (!validName(name)) throw IllegalArgumentException("Invalid document name")
        awaitPending(); http(filePath(name), "PUT", ByteArray(0))
        val tree = Uri.Builder().scheme("content").authority(parent.authority).appendPath("tree").appendPath(ROOT).build()
        return Bundle().apply { putParcelable("uri", DocumentsContract.buildDocumentUriUsingTree(tree, name)) }
    }
    private fun openRead(name: String): ParcelFileDescriptor {
        val bytes = http(filePath(name)); val temp = tempFile()
        return try {
            temp.writeBytes(bytes)
            ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY).also { temp.delete() }
        } catch (e: Exception) { temp.delete(); throw e }
    }
    private fun openWrite(name: String): ParcelFileDescriptor {
        val temp = tempFile(); val future = CompletableFuture<Unit>(); pending = future
        val handler = uploadHandler ?: throw IllegalStateException("Provider not created")
        val listener = ParcelFileDescriptor.OnCloseListener { closeError -> try {
            if (closeError != null) throw IOException("Close failed", closeError)
            http(filePath(name), "PUT", temp.readBytes()); future.complete(Unit)
        } catch (e: Exception) {
            future.completeExceptionally(if (e is IOException) e else IOException("Upload failed", e))
        } finally { temp.delete() } }
        return try {
            ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE, handler, listener)
        } catch (e: Exception) { future.completeExceptionally(e); temp.delete(); throw e }
    }
    private fun awaitPending() {
        val future = pending ?: return
        try { future.get(AWAIT_SECONDS, TimeUnit.SECONDS) } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            val cause = (e as? ExecutionException)?.cause ?: e
            throw if (cause is IOException) cause else IOException("Host write failed", cause)
        }
    }
    private fun files(): List<HostFile> {
        val arr = try { JSONArray(String(http("/files"), Charsets.UTF_8)) } catch (e: Exception) { throw IOException("Bad host listing", e) }
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = o.optString("name")
            if (!validName(name)) null else HostFile(name, o.optLong("size"), o.optLong("modified"))
        }
    }
    private fun row(cols: Array<String>, f: HostFile): Array<Any?> = Array(cols.size) { i ->
        when (cols[i]) {
            Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME -> f.name
            Doc.COLUMN_MIME_TYPE -> MIME_JSON; Doc.COLUMN_SIZE -> f.size
            Doc.COLUMN_LAST_MODIFIED -> f.modified; Doc.COLUMN_FLAGS -> Doc.FLAG_SUPPORTS_WRITE
            else -> null
        }
    }
    private fun http(path: String, method: String = "GET", body: ByteArray? = null): ByteArray {
        val c = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method; connectTimeout = 5_000; readTimeout = 15_000; useCaches = false
        }
        try {
            if (body != null) { c.doOutput = true; c.setFixedLengthStreamingMode(body.size); c.outputStream.use { it.write(body) } }
            val status = c.responseCode
            if (status == 404) throw FileNotFoundException("$method $path: HTTP 404")
            if (status !in 200..299) throw IOException("$method $path: HTTP $status")
            return if (method == "PUT" || status == 204) ByteArray(0) else c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }
    private fun request(uri: Uri): Request {
        val tree = DocumentsContract.getTreeDocumentId(uri)
        if (tree != ROOT) throw FileNotFoundException("Unknown tree")
        val segments = uri.pathSegments
        return Request(if (segments.size >= 4) DocumentsContract.getDocumentId(uri) else tree, segments.lastOrNull() == "children")
    }
    private fun tempFile() = File.createTempFile("netdoc-", ".tmp", requireNotNull(context).cacheDir.apply { if (!exists()) mkdirs() })
    private fun filePath(name: String): String = "/files/" + URLEncoder.encode(name, "UTF-8")
    private fun validName(n: String) = n.isNotEmpty() && n != ROOT && n != "." && n != ".." &&
        n.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '.' || it == '-' }
    private companion object {
        const val ROOT = "root"
        const val BASE = "http://127.0.0.1:49732"
        const val MIME_JSON = "application/json"
        const val MIME_DIR = Doc.MIME_TYPE_DIR
        const val METHOD_CREATE = "android:createDocument"
        const val AWAIT_SECONDS = 30L
        val DEFAULT_PROJECTION = arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME,
            Doc.COLUMN_MIME_TYPE, Doc.COLUMN_SIZE, Doc.COLUMN_LAST_MODIFIED, Doc.COLUMN_FLAGS)
    }
}
