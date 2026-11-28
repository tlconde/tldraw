package dev.tlconde.drawshell

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient.FileChooserParams
import android.webkit.WebView
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * `<input type="file">` through the system picker (SPEC.md section 7.1). Multiple selection and
 * MIME filters follow the page's request.
 *
 * One picker at a time. A request that arrives while a picker is open is answered with null at
 * once and does not replace the first, so a result can only ever reach the request that opened
 * its picker. When the WebView that asked is destroyed or replaced, its request is completed with
 * null and the picker's late result is ignored. "A picker is open" is kept in the activity's saved
 * state ([saveState], [restoreState]): after a recreation the first picker result belongs to the
 * old instance's request, so it is drained and ignored, and no new picker opens before it arrives.
 * Every WebView callback is completed exactly once. Only `content:` URIs are passed to the page;
 * any other result counts as a cancel. If the picker cannot be launched for any reason, the
 * callback gets null and [onNoPicker] shows a notice.
 */
class FileImport(
    private val activity: ComponentActivity,
    private val onNoPicker: () -> Unit,
    private val onImportFailed: () -> Unit,
) {

    private class Pending(val owner: WebView, val callback: ValueCallback<Array<Uri>>, val allowMultiple: Boolean)

    private val io = Executors.newSingleThreadExecutor()
    private val session by lazy { File(processDirectory(activity), UUID.randomUUID().toString()) }
    private var pending: Pending? = null

    /**
     * The system picker is on screen; stays true until its result arrives, even if [pending] was
     * cancelled or belongs to an earlier instance of the activity.
     */
    private var pickerOpen = false

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result -> deliver(result.resultCode, result.data) }

    fun show(owner: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
        if (pickerOpen || pending != null) {
            callback.onReceiveValue(null)
            return true
        }
        val allowMultiple = params.mode == FileChooserParams.MODE_OPEN_MULTIPLE
        val filter = FileRules.pickerFilter(params.acceptTypes) { extension ->
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = filter.type
            if (filter.extraMimeTypes.isNotEmpty()) {
                putExtra(Intent.EXTRA_MIME_TYPES, filter.extraMimeTypes.toTypedArray())
            }
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
        }
        pending = Pending(owner, callback, allowMultiple)
        try {
            launcher.launch(intent)
            pickerOpen = true
        } catch (_: RuntimeException) {
            // ActivityNotFoundException, SecurityException, or any other launch failure.
            complete(null)
            onNoPicker()
        }
        return true
    }

    fun saveState(out: Bundle) {
        out.putBoolean(KEY_PICKER_OPEN, pickerOpen)
    }

    /** Call from onCreate. A picker the old instance opened is still outstanding: drain its result. */
    fun restoreState(state: Bundle?) {
        if (state?.getBoolean(KEY_PICKER_OPEN) == true) pickerOpen = true
    }

    /** [view] is being destroyed or replaced: its request, if any, is answered with null now. */
    fun ownerGone(view: WebView) {
        if (pending?.owner === view) complete(null)
    }

    /** Release callbacks and snapshots owned by this activity. */
    fun dispose() {
        complete(null)
        io.execute { session.deleteRecursively() }
        io.shutdown()
    }

    private fun complete(result: Array<Uri>?) {
        val p = pending ?: return
        pending = null
        p.callback.onReceiveValue(result)
    }

    private fun deliver(resultCode: Int, data: Intent?) {
        pickerOpen = false
        val p = pending ?: return // cancelled, or opened by an earlier instance: drained and ignored
        if (resultCode != Activity.RESULT_OK || data == null) return complete(null)
        val uris = ArrayList<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add)
        }
        if (uris.isEmpty()) data.data?.let(uris::add)
        if (uris.any { it.scheme != "content" }) return complete(null)
        val result = if (p.allowMultiple) uris else uris.take(1)
        if (result.isEmpty()) return complete(null)
        io.execute {
            val selection = File(session, UUID.randomUUID().toString())
            val snapshots = try {
                result.mapIndexed { index, uri -> snapshot(uri, File(selection, index.toString())) }.toTypedArray()
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            }
            activity.runOnUiThread {
                if (pending !== p || snapshots == null) {
                    if (!io.isShutdown) io.execute { selection.deleteRecursively() }
                    if (pending === p) {
                        complete(null)
                        onImportFailed()
                    }
                } else {
                    complete(snapshots)
                }
            }
        }
    }

    // Providers can omit size, return stale metadata or change content on a second open.
    // Give WebView the bounded snapshot whose bytes we actually inspected.
    private fun snapshot(uri: Uri, directory: File): Uri {
        val resolver = activity.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (!directory.mkdirs()) throw IOException()
        val file = File(directory, FileRules.sanitizeFileName(name))
        resolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { output -> FileRules.copyImport(input, output) }
        } ?: throw IOException()
        return FileProvider.getUriForFile(activity, "${activity.packageName}.imports", file)
    }

    private companion object {
        private var root: File? = null

        @Synchronized
        fun processDirectory(activity: ComponentActivity): File {
            return root ?: File(activity.cacheDir, "imports").also {
                // Drop snapshots left by a previous process before creating the first session.
                it.deleteRecursively()
                root = it
            }
        }

        const val KEY_PICKER_OPEN = "drawshell.pickerOpen"
    }
}
