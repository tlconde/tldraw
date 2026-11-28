package dev.tlconde.drawshell

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.MimeTypeMap
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.tlconde.drawshell.ExportWire.PageMessage
import dev.tlconde.drawshell.ExportWire.Reply
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Saves exports from tldraw.com (SPEC.md section 7.2). The page side is [ExportScript], which owns
 * every export from the click to the last byte; the wire format is [ExportWire].
 *
 * The page sends the bytes base64 in chunks through [WebViewCompat.addWebMessageListener], which is
 * limited to the origin `https://www.tldraw.com`, and only messages from the main frame are read.
 * There is no `addJavascriptInterface`, and the system download service is never used. The
 * WebView's own `DownloadListener` never starts an export: [onBrowserDownload] only tells the user
 * that a download was blocked.
 *
 * One export at a time, from the page's `open` until the save dialog has closed and the file is
 * written. Every message must be well formed and carry the id of that one operation, or it is
 * dropped without touching any state. Decoding and file writes run on one background thread; a
 * chunk is acknowledged only after it is on disk, and the byte count is capped at
 * [FileRules.MAX_EXPORT_BYTES]. The export is cancelled when the top document is replaced or the
 * WebView is destroyed. On any failure only the app's own temporary file is deleted: a document the
 * save dialog returned is never deleted.
 *
 * Nothing here logs URLs, file names, or page content.
 */
class ExportBridge(private val activity: ComponentActivity, private val showMessage: (String) -> Unit) {

    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val exportDir = File(activity.cacheDir, "exports")

    /** The one WebView the bridge is installed on. Replaced after a renderer crash. */
    private var webView: WebView? = null
    private var scriptHandler: ScriptHandler? = null

    /** The one export in progress. */
    private var operation: Operation? = null

    /**
     * A save dialog opened by an earlier instance of the activity is still outstanding. Its result
     * arrives here after a recreation, but the bytes are gone; it is drained and ignored, and no new
     * export starts until it has arrived.
     */
    private var drainSaveResult = false

    /** Set in [dispose]; late callbacks after the activity is destroyed do nothing. */
    private var disposed = false

    private val saveLauncher = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result -> onSaveResult(result.resultCode, result.data?.data) }

    private val idleTimeout = Runnable {
        operation?.takeIf { it.stage == Stage.RECEIVING }?.let { fail(it, R.string.export_failed) }
    }

    init {
        // Leftovers from a process that died mid-export. Files of a live export are kept.
        io.execute {
            exportDir.listFiles()?.forEach { file -> if (file.name !in liveFiles) file.delete() }
        }
    }

    private enum class Stage { RECEIVING, FINISHING, AWAITING_SAVE, WRITING }

    private class Operation(
        val id: String,
        /** The main frame that opened this export; every reply goes there. */
        val reply: JavaScriptReplyProxy,
        val file: File,
    ) {
        var stage = Stage.RECEIVING

        /** A page message is being handled on the io thread; the page must wait for the reply. */
        var busy = false
        var name: String? = null
        var mimeType = GENERIC_MIME

        // Touched only on the io thread.
        var out: OutputStream? = null
        var written = 0L
    }

    private fun isSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    /** Installs the bridge on [webView]. Call before the first load. */
    fun attach(webView: WebView) {
        this.webView = webView
        // onBrowserDownload says which feature is missing when either is absent.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addWebMessageListener(webView, BRIDGE_NAME, setOf(ALLOWED_ORIGIN)) {
                        view, message, sourceOrigin, isMainFrame, replyProxy ->
                    if (isMainFrame && sourceOrigin.toString() == ALLOWED_ORIGIN) {
                        onPageMessage(view, message, replyProxy)
                    }
                }
                scriptHandler = WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    ExportScript.source(BRIDGE_NAME),
                    setOf(ALLOWED_ORIGIN),
                )
            }
        }
    }

    /** The WebView is being destroyed or replaced: the export its page was sending ends now. */
    fun detach(webView: WebView) {
        if (this.webView !== webView) return
        scriptHandler?.remove()
        scriptHandler = null
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.removeWebMessageListener(webView, BRIDGE_NAME)
        }
        this.webView = null
        operation?.takeIf { it.stage == Stage.RECEIVING }?.let { fail(it, R.string.export_interrupted) }
    }

    /**
     * A new main-frame document is starting in [webView]: the page that was sending an export is
     * gone, so that export ends. Bytes already complete on disk (save dialog open) are kept.
     */
    fun onTopDocumentReplaced(webView: WebView) {
        if (this.webView !== webView) return
        operation?.takeIf { it.stage == Stage.RECEIVING }?.let { fail(it, R.string.export_interrupted) }
    }

    fun dispose() {
        disposed = true
        handler.removeCallbacksAndMessages(null)
        operation?.let { discard(it) }
        operation = null
        io.shutdown()
    }

    fun saveState(out: Bundle) {
        out.putBoolean(KEY_SAVE_OUTSTANDING, drainSaveResult || operation?.stage == Stage.AWAITING_SAVE)
    }

    fun restoreState(state: Bundle?) {
        drainSaveResult = state?.getBoolean(KEY_SAVE_OUTSTANDING) ?: false
    }

    // ---- Download listener ----

    /**
     * Called by the WebView's `DownloadListener`, on the main thread. It never starts an export.
     * The page script stops the browser's own download for every link it takes over, so whatever
     * still reaches this callback was not taken over, and each one is reported as blocked.
     */
    fun onBrowserDownload() {
        if (disposed) return
        if (!isSupported()) {
            showMessage(activity.getString(R.string.webview_missing_feature, "WEB_MESSAGE_LISTENER, DOCUMENT_START_SCRIPT"))
            return
        }
        showMessage(activity.getString(R.string.download_blocked))
    }

    // ---- Messages from the page ----

    private fun onPageMessage(view: WebView, message: WebMessageCompat, reply: JavaScriptReplyProxy) {
        if (disposed || view !== webView) return
        // Check the type before reading anything. getData() throws for array buffers.
        if (message.type != WebMessageCompat.TYPE_STRING) return
        val text = message.data ?: return
        // Length, field count, id, then fields. Malformed input is dropped right here.
        when (val msg = ExportWire.parse(text) ?: return) {
            is PageMessage.Busy -> showMessage(activity.getString(R.string.export_busy))
            is PageMessage.Open -> onOpen(msg.id, reply)
            is PageMessage.Chunk -> forActive(msg.id)?.let { onChunk(it, msg.base64) }
            is PageMessage.End -> forActive(msg.id)?.let { onEnd(it, msg) }
            is PageMessage.Fail -> forActive(msg.id)?.takeIf { it.stage == Stage.RECEIVING }?.let {
                fail(
                    it,
                    when (msg.reason) {
                        ExportWire.FailReason.TOO_LARGE -> R.string.export_too_large
                        ExportWire.FailReason.NETWORK -> R.string.download_failed
                        ExportWire.FailReason.OTHER -> R.string.export_failed
                    },
                )
            }
        }
    }

    /** The active operation when [id] is its id, else null (the message is not for it). */
    private fun forActive(id: String): Operation? = operation?.takeIf { it.id == id }

    private fun onOpen(id: String, reply: JavaScriptReplyProxy) {
        val current = operation
        if (current?.id == id) return // A repeated open; the first one is being served.
        if (current != null || drainSaveResult) {
            post(reply, Reply.ABORT, id)
            showMessage(activity.getString(R.string.export_busy))
            return
        }
        val file = File(exportDir, "export-$id.bin")
        liveFiles.add(file.name)
        val op = Operation(id, reply, file)
        operation = op
        op.busy = true
        armIdleTimeout()
        runOnIo {
            val ok = try {
                if (!exportDir.isDirectory && !exportDir.mkdirs()) throw IOException("no export dir")
                op.out = FileOutputStream(op.file)
                true
            } catch (_: IOException) {
                false
            }
            handler.post {
                if (operation !== op) return@post
                op.busy = false
                if (ok) post(op, Reply.ACK) else fail(op, R.string.export_failed)
            }
        }
    }

    private fun onChunk(op: Operation, data: String) {
        // Once the transfer has ended, a late chunk or a repeated end changes nothing: the bytes
        // on disk and the save dialog that may be open stay with this operation.
        if (op.stage != Stage.RECEIVING) return
        if (op.busy) return fail(op, R.string.export_failed)
        op.busy = true
        armIdleTimeout()
        runOnIo {
            val outcome = writeChunk(op, data)
            handler.post {
                if (operation !== op) return@post
                op.busy = false
                when (outcome) {
                    ChunkOutcome.WRITTEN -> post(op, Reply.ACK)
                    ChunkOutcome.TOO_LARGE -> fail(op, R.string.export_too_large)
                    ChunkOutcome.FAILED -> fail(op, R.string.export_failed)
                }
            }
        }
    }

    private enum class ChunkOutcome { WRITTEN, TOO_LARGE, FAILED }

    /** On the io thread. [data] is already checked to be at most one chunk of base64. */
    private fun writeChunk(op: Operation, data: String): ChunkOutcome {
        val out = op.out ?: return ChunkOutcome.FAILED
        val bytes = try {
            Base64.getDecoder().decode(data)
        } catch (_: IllegalArgumentException) {
            return ChunkOutcome.FAILED
        }
        val total = op.written + bytes.size
        if (total > FileRules.MAX_EXPORT_BYTES) return ChunkOutcome.TOO_LARGE
        return try {
            out.write(bytes)
            op.written = total
            ChunkOutcome.WRITTEN
        } catch (_: IOException) {
            ChunkOutcome.FAILED
        }
    }

    private fun onEnd(op: Operation, end: PageMessage.End) {
        if (op.stage != Stage.RECEIVING) return
        if (op.busy) return fail(op, R.string.export_failed)
        op.stage = Stage.FINISHING
        op.name = end.name.take(ExportWire.MAX_NAME_CHARS).ifBlank { null }
        op.mimeType = chooseMime(end.mime)
        handler.removeCallbacks(idleTimeout)
        runOnIo {
            val complete = try {
                op.out?.close()
                op.out = null
                op.written == end.byteCount
            } catch (_: IOException) {
                false
            }
            handler.post {
                if (operation !== op) return@post
                if (complete) {
                    post(op, Reply.DONE)
                    askWhereToSave(op)
                } else {
                    // Not RECEIVING any more, so fail() does not answer; the page must still stop.
                    post(op, Reply.ABORT)
                    fail(op, R.string.export_failed)
                }
            }
        }
    }

    // ---- Save dialog ----

    private fun askWhereToSave(op: Operation) {
        if (disposed || operation !== op) return
        op.stage = Stage.AWAITING_SAVE
        val name = finalName(op)
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = saveDialogMime(name, op.mimeType)
            putExtra(Intent.EXTRA_TITLE, name)
        }
        try {
            saveLauncher.launch(intent)
        } catch (_: RuntimeException) {
            // ActivityNotFoundException, SecurityException, or any other launch failure.
            // No dialog opened, so there is no result to wait for.
            op.stage = Stage.FINISHING
            fail(op, R.string.no_file_picker)
        }
    }

    private fun onSaveResult(resultCode: Int, target: Uri?) {
        if (disposed) return
        if (drainSaveResult) {
            // The dialog was opened by an earlier instance of the activity; its bytes are gone.
            // Whatever the dialog created is left as it is: a provider's document is never deleted.
            drainSaveResult = false
            if (resultCode == Activity.RESULT_OK) showMessage(activity.getString(R.string.export_interrupted))
            return
        }
        val op = operation
        if (op == null || op.stage != Stage.AWAITING_SAVE) return
        // Only a document from a content provider is a save target; anything else is a cancel.
        if (resultCode != Activity.RESULT_OK || target == null || target.scheme != "content") {
            operation = null
            discard(op)
            return
        }
        op.stage = Stage.WRITING
        val resolver = activity.contentResolver
        runOnIo {
            val ok = try {
                // "wt": truncate, so replacing a longer document cannot leave its old tail behind.
                resolver.openOutputStream(target, "wt")?.use { out ->
                    op.file.inputStream().use { it.copyTo(out) }
                    true
                } ?: false
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            } finally {
                op.file.delete()
                liveFiles.remove(op.file.name)
            }
            handler.post {
                if (operation === op) operation = null
                if (!disposed) showMessage(activity.getString(if (ok) R.string.export_saved else R.string.export_failed))
            }
        }
    }

    // ---- Ending an operation ----

    /** Ends [op] with a visible message, tells the page to stop, and deletes its temporary file. */
    private fun fail(op: Operation, message: Int?) {
        if (op.stage == Stage.RECEIVING) post(op, Reply.ABORT)
        // If a save dialog is open for this operation, its result must not reach a later one.
        if (op.stage == Stage.AWAITING_SAVE) drainSaveResult = true
        if (operation === op) operation = null
        handler.removeCallbacks(idleTimeout)
        discard(op)
        if (message != null && !disposed) showMessage(activity.getString(message))
    }

    /** Closes and deletes the temporary file of [op] on the io thread (after any write in flight). */
    private fun discard(op: Operation) {
        val cleanup = Runnable {
            try {
                op.out?.close()
            } catch (_: IOException) {
                // Deleted next anyway.
            }
            op.out = null
            op.file.delete()
            liveFiles.remove(op.file.name)
        }
        try {
            io.execute(cleanup)
        } catch (_: RejectedExecutionException) {
            cleanup.run()
        }
    }

    // ---- Helpers ----

    private fun armIdleTimeout() {
        handler.removeCallbacks(idleTimeout)
        handler.postDelayed(idleTimeout, IDLE_TIMEOUT_MILLIS)
    }

    private fun runOnIo(task: () -> Unit) {
        try {
            io.execute(task)
        } catch (_: RejectedExecutionException) {
            // Disposed: nothing more to do.
        }
    }

    private fun post(op: Operation, reply: Reply) = post(op.reply, reply, op.id)

    /** Replies exist only through the message listener's reply proxy. */
    private fun post(proxy: JavaScriptReplyProxy, reply: Reply, id: String) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        try {
            proxy.postMessage(ExportWire.reply(reply, id))
        } catch (_: RuntimeException) {
            // The frame is gone; the idle timeout ends the operation.
        }
    }

    private fun chooseMime(fromPage: String): String =
        fromPage.substringBefore(';').trim().lowercase().takeIf(MIME::matches) ?: GENERIC_MIME

    /**
     * The MIME type handed to the system save dialog. The dialog appends the type's own extension
     * to a name that ends in a different one: a board saved as "Untitled file.tldr" with the
     * page's type `application/json` came out as "Untitled file.tldr.json" on an emulator run.
     * When the name's extension and the type disagree, the generic type keeps the name as it is.
     */
    private fun saveDialogMime(name: String, mime: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension.isEmpty()) return mime
        val expected = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        return if (expected == mime) mime else GENERIC_MIME
    }

    /** Sanitised name, with an extension added from the MIME type when the page gave none. */
    private fun finalName(op: Operation): String {
        val name = FileRules.sanitizeFileName(op.name)
        if (name.contains('.')) return name
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(op.mimeType) ?: return name
        return FileRules.sanitizeFileName("$name.$extension")
    }

    private companion object {
        const val BRIDGE_NAME = "drawshellExport"
        const val ALLOWED_ORIGIN = "https://www.tldraw.com"
        const val KEY_SAVE_OUTSTANDING = "drawshell.exportSaveOutstanding"

        /** How long the page may stay silent during a transfer. */
        const val IDLE_TIMEOUT_MILLIS = 60_000L

        const val GENERIC_MIME = "application/octet-stream"

        val MIME = Regex("^[a-z0-9][a-z0-9!#$&^_.+-]{0,126}/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}$")

        /**
         * Temporary files of live exports in this process, so that cleanup by a new instance
         * (after the activity is recreated) deletes only orphans.
         */
        val liveFiles: MutableSet<String> = Collections.synchronizedSet(HashSet())
    }
}
