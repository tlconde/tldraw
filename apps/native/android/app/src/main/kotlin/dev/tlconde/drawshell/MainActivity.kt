package dev.tlconde.drawshell

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.ByteArrayInputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * The one screen of the app: one WebView showing https://www.tldraw.com/ (SPEC.md sections 3, 5,
 * 6, 8, 9). Navigation goes through [NavigationPolicy]; files go through [FileImport] and
 * [ExportBridge]. No WebView exists, and nothing loads, until [McpNetworkBlock] has put the
 * network-level MCP block in place.
 *
 * Only [HandOffBridge] (authenticated by WebView as the trusted tldraw main frame) may hand a URL
 * to the system browser or the sign-in hand-off. Android's `shouldOverrideUrlLoading` and
 * `onCreateWindow` do not identify the initiating frame, so neither launches Custom Tabs or the
 * system browser: `shouldOverrideUrlLoading` only permits in-app `ALLOW` loads, and hidden popups
 * (`onCreateWindow`) only load an in-app `ALLOW` GET from a callback that reports URL and method
 * together. A page that is not allowed and is seen by a callback without a method
 * ([WebViewClient.onPageStarted], a restored state) is stopped and recovered locally ([recover]);
 * it is never opened elsewhere.
 *
 * Nothing here logs URLs, cookies, or page content.
 */
class MainActivity : ComponentActivity() {

    private lateinit var webContainer: FrameLayout
    private lateinit var errorView: View
    private lateinit var errorTitle: TextView
    private lateinit var errorBody: TextView
    private lateinit var errorRetry: Button
    private lateinit var notice: TextView
    private val handler = Handler(Looper.getMainLooper())

    private var webView: WebView? = null

    private lateinit var fileImport: FileImport
    private lateinit var exportBridge: ExportBridge
    private lateinit var handOffBridge: HandOffBridge

    /** Hidden popup WebViews that are still waiting for their first URL. */
    private val catchers = LinkedHashSet<PopupCatcher>()

    /** WebView state saved before a recreation, held until the WebView may be created. */
    private var pendingWebState: Bundle? = null

    /** The start page must be loaded instead of restoring [pendingWebState]. */
    private var startRequested = false

    /** False until the network-level MCP block is in place (SPEC.md section 5). */
    private var networkBlockReady = false
    private val onNetworkBlock: (Boolean) -> Unit = { ok -> onNetworkBlockResult(ok) }

    /** A Google sign-in was handed to the browser and has not come back yet (SPEC.md section 6.2). */
    private var authHandOffActive = false

    /** The return from the browser is tied to this launch; its result is the only completion. */
    private val authLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onAuthHandOffReturned()
    }

    /** The main-frame URL whose load failed; the error view stays up for it (SPEC.md section 8). */
    private var errorUrl: String? = null

    /** A main-frame non-GET request the interceptor refused and already showed a notice for. */
    @Volatile
    private var refusedPostUrl: String? = null

    /**
     * A page that is not allowed was stopped and the start page is loading in its place. Lasts
     * until an allowed page finishes loading or the user taps Retry. While it lasts, a second
     * rejection shows Retry instead of loading the start page again, and nothing is dispatched
     * outside the app.
     */
    private var recovering = false

    /** `CookieManager.flush()` blocks and may do I/O, so it runs here instead of on the main thread. */
    private val cookieFlusher: ExecutorService = Executors.newSingleThreadExecutor()

    private val hideNotice = Runnable { notice.visibility = View.GONE }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val view = webView
            if (view != null && view.canGoBack()) {
                view.goBack()
            } else {
                // Nothing left in the history: let the system handle Back, which leaves the app.
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Off unless the build was made with -Pdrawshell.webviewDebugging=true (SPEC.md section 9).
        WebView.setWebContentsDebuggingEnabled(BuildConfig.WEBVIEW_DEBUGGING)

        val root = findViewById<View>(R.id.root)
        webContainer = findViewById(R.id.web_container)
        errorView = findViewById(R.id.error_view)
        errorTitle = findViewById(R.id.error_title)
        errorBody = findViewById(R.id.error_body)
        errorRetry = findViewById(R.id.error_retry)
        notice = findViewById(R.id.notice)
        errorRetry.setOnClickListener { retry() }
        notice.setOnClickListener { hideNotice.run() }

        // Edge-to-edge: system bars, display cutout, and the keyboard become padding.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        // Activity Result launchers must be registered before the activity starts.
        fileImport = FileImport(this,
            onNoPicker = { showMessage(getString(R.string.no_file_picker)) },
            onImportFailed = { showMessage(getString(R.string.import_failed)) },
        )
        exportBridge = ExportBridge(this, ::showMessage)
        handOffBridge = HandOffBridge { decision, url ->
            if (!recovering) handOff(decision, url)
        }
        // A picker or save dialog opened before a recreation: its result is drained, not delivered.
        fileImport.restoreState(savedInstanceState)
        exportBridge.restoreState(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, backCallback)

        CookieManager.getInstance().setAcceptCookie(true)

        // Requests made by the site's service workers skip WebViewClient.shouldInterceptRequest,
        // so the request-level MCP block is applied to them here as well.
        ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                if (NavigationPolicy.shouldBlockRequest(request.url.toString())) forbidden() else null
        })
        ServiceWorkerController.getInstance().serviceWorkerWebSettings.apply {
            allowFileAccess = false
            allowContentAccess = false
        }

        authHandOffActive = savedInstanceState?.getBoolean(KEY_AUTH_HAND_OFF) ?: false
        pendingWebState = savedInstanceState?.getBundle(KEY_WEBVIEW_STATE)

        // Nothing is loaded until the network-level block is in place, also after a recreation.
        // When it already is (same process), this calls back at once.
        McpNetworkBlock.ensure(this, onNetworkBlock)
    }

    private fun onNetworkBlockResult(ok: Boolean) {
        if (isDestroyed) return
        if (!ok) {
            // Fail closed: no WebView, nothing loaded.
            pendingWebState = null
            showUnsafe()
            return
        }
        networkBlockReady = true
        if (webView == null) {
            val state = if (startRequested) null else pendingWebState
            pendingWebState = null
            startRequested = false
            createWebView(state)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(restoreFrom: Bundle?) {
        check(networkBlockReady) { "WebView created before the network block" }
        val view = WebView(this)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val importGuard = assets.open("import-limit.js").bufferedReader().use { it.readText() }
            val importNotice = assets.open("import-notice.js").bufferedReader().use { it.readText() }
            WebViewCompat.addDocumentStartJavaScript(view, "($importGuard)($importNotice)", setOf("*"))
            // Optional controls must not prevent the editor or its import guard loading.
            val drawPens = try {
                assets.open("draw-pens.js").bufferedReader().use { it.readText() }
            } catch (_: java.io.IOException) {
                null
            }
            if (drawPens != null) {
                // The shared script also checks the exact origin and refuses child frames.
                WebViewCompat.addDocumentStartJavaScript(
                    view, drawPens, setOf("https://www.tldraw.com", "https://tldraw.com")
                )
            }
        } else {
            view.destroy()
            showUnsafe()
            return
        }
        view.overScrollMode = View.OVER_SCROLL_NEVER
        view.isHorizontalScrollBarEnabled = false
        view.isVerticalScrollBarEnabled = false

        with(view.settings) {
            javaScriptEnabled = true // tldraw.com is a JavaScript app.
            domStorageEnabled = true // Local storage and IndexedDB hold the session and boards.
            allowFileAccess = false
            // The page never loads content:// itself. Files picked through the file chooser are
            // read by the WebView's upload path, which does not depend on this setting.
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            safeBrowsingEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setGeolocationEnabled(false)
            // tldraw does its own pinch zoom with pointer events.
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL // no text autosizing
            // window.open and target=_blank reach onCreateWindow, which never shows a second view.
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            // The user agent is never changed (SPEC.md section 6.2).
        }

        view.webViewClient = ShellWebViewClient()
        view.webChromeClient = ShellChromeClient()
        // Exports are taken over by the page script before the browser downloads anything; a
        // download that still reaches the WebView is never started (SPEC.md section 7.2).
        view.setDownloadListener { _, _, _, _, _ -> exportBridge.onBrowserDownload() }
        // Must happen before the first load so the page sees the bridges from the start.
        exportBridge.attach(view)
        handOffBridge.attach(view)

        webContainer.addView(
            view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        webView = view

        val restored = restoreFrom != null && view.restoreState(restoreFrom) != null
        if (!restored) {
            view.loadUrl(NavigationPolicy.START_URL)
            return
        }
        // The restored page obeys the policy too (SPEC.md section 5). A restore reports no
        // request method, so a page that is not allowed is only recovered locally.
        val current = view.copyBackForwardList().currentItem?.url
        if (current == null || NavigationPolicy.decide(current, true) != Decision.ALLOW) {
            recover(view, current)
        }
    }

    private fun destroyWebView(view: WebView) {
        if (webView === view) webView = null
        fileImport.ownerGone(view)
        exportBridge.detach(view)
        handOffBridge.detach(view)
        (view.parent as? ViewGroup)?.removeView(view)
        view.stopLoading()
        view.destroy()
    }

    override fun onResume() {
        super.onResume()
        webView?.onResume()
    }

    override fun onPause() {
        webView?.onPause()
        val cookies = CookieManager.getInstance()
        try {
            cookieFlusher.execute { cookies.flush() }
        } catch (_: RejectedExecutionException) {
            // Destroyed already; nothing more to save.
        }
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_AUTH_HAND_OFF, authHandOffActive)
        fileImport.saveState(outState)
        exportBridge.saveState(outState)
        val view = webView
        if (view != null) {
            val state = Bundle()
            if (view.saveState(state) != null) outState.putBundle(KEY_WEBVIEW_STATE, state)
        } else if (!startRequested) {
            pendingWebState?.let { outState.putBundle(KEY_WEBVIEW_STATE, it) }
        }
    }

    override fun onDestroy() {
        McpNetworkBlock.forget(onNetworkBlock)
        handler.removeCallbacksAndMessages(null)
        catchers.toList().forEach { it.destroyNow() }
        catchers.clear()
        fileImport.dispose()
        exportBridge.dispose()
        webView?.let(::destroyWebView)
        // Queued flushes still run; nothing new is accepted.
        cookieFlusher.shutdown()
        super.onDestroy()
    }

    // ---- Navigation policy glue (SPEC.md section 5) ----

    /**
     * Hands a trusted main-frame navigation certified by [HandOffBridge] off outside the app.
     */
    private fun handOff(decision: Decision, url: String) {
        when (decision) {
            Decision.AUTH_SESSION -> startAuthSession(url)
            Decision.EXTERNAL -> openExternal(url)
            Decision.ALLOW, Decision.BLOCK -> Unit
        }
    }

    /**
     * A main-frame page that is not ALLOW was reported by a callback that does not say which
     * method loaded it (it got as far as starting, or was restored). It is stopped and the start
     * page is loaded in its place, with a notice; it is never handed to the browser, which would
     * replay a POST as a GET. If this happens again before an allowed page has finished loading,
     * the start page itself leads somewhere not allowed: stay stopped and show Retry.
     */
    private fun recover(view: WebView, url: String?) {
        view.stopLoading()
        if (url == null || url != refusedPostUrl) showMessage(getString(R.string.page_not_allowed))
        refusedPostUrl = null
        handler.post {
            if (view !== webView) return@post
            if (recovering) {
                showLoadError(NavigationPolicy.START_URL)
                return@post
            }
            recovering = true
            view.loadUrl(NavigationPolicy.START_URL)
        }
    }

    private fun startAuthSession(url: String) {
        // One hand-off at a time: its result is the only completion (SPEC.md section 6.2).
        if (authHandOffActive) return
        val uri = url.toUri()
        val browser = CustomTabsClient.getPackageName(this, emptyList())
        val customTab = browser?.let {
            CustomTabsIntent.Builder().setShowTitle(true).build().intent.apply {
                setPackage(it)
                data = uri
            }
        }
        val plain = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        for (intent in listOfNotNull(customTab, plain)) {
            try {
                authLauncher.launch(intent)
                authHandOffActive = true
                return
            } catch (_: ActivityNotFoundException) {
                // Try the next one.
            } catch (_: SecurityException) {
                // Try the next one.
            }
        }
        showMessage(getString(R.string.no_app_for_link))
    }

    /**
     * The only completion of a sign-in hand-off: the browser launched by [startAuthSession] has
     * returned. Reloads the start page and shows the notice, once per hand-off.
     */
    private fun onAuthHandOffReturned() {
        if (!authHandOffActive) return
        authHandOffActive = false
        loadStartPage()
        showNotice(getString(R.string.auth_notice))
    }

    /** Loads the start page now, or as soon as the WebView may be created. */
    private fun loadStartPage() {
        errorUrl = null
        if (errorMode == ErrorMode.NETWORK) hideError()
        val view = webView
        if (view != null) {
            view.loadUrl(NavigationPolicy.START_URL)
        } else {
            startRequested = true
            pendingWebState = null
        }
    }

    private fun openExternal(url: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        return try {
            startActivity(intent)
            true
        } catch (_: RuntimeException) {
            // ActivityNotFoundException, SecurityException, or any other launch failure.
            showMessage(getString(R.string.no_app_for_link))
            false
        }
    }

    // ---- Error view, notice, messages ----

    private enum class ErrorMode { NONE, NETWORK, UNSAFE }

    private var errorMode = ErrorMode.NONE

    /** The main-frame load of [url] failed. The error stays up until another page starts or Retry. */
    private fun showLoadError(url: String) {
        if (errorMode == ErrorMode.UNSAFE) return
        errorUrl = url
        errorMode = ErrorMode.NETWORK
        errorTitle.setText(R.string.error_title)
        errorBody.setText(R.string.error_body)
        errorRetry.visibility = View.VISIBLE
        errorView.visibility = View.VISIBLE
    }

    /** The app cannot block the MCP host, so it loads nothing. There is no Retry. */
    private fun showUnsafe() {
        errorMode = ErrorMode.UNSAFE
        errorTitle.setText(R.string.unsafe_title)
        errorBody.setText(R.string.unsafe_body)
        errorRetry.visibility = View.GONE
        errorView.visibility = View.VISIBLE
    }

    private fun hideError() {
        if (errorMode != ErrorMode.NETWORK) return
        errorMode = ErrorMode.NONE
        errorView.visibility = View.GONE
    }

    /**
     * Ends any recovery. During recovery, or when the current page is not a tldraw page, the start
     * page is loaded explicitly; reloading would load the rejected page again.
     */
    private fun retry() {
        if (errorMode != ErrorMode.NETWORK) return
        errorUrl = null
        hideError()
        val wasRecovering = recovering
        recovering = false
        val view = webView
        val current = view?.url
        when {
            view == null -> if (networkBlockReady) createWebView(null)
            wasRecovering || current == null || !NavigationPolicy.isSiteHttpsUrl(current) ->
                view.loadUrl(NavigationPolicy.START_URL)
            else -> view.reload()
        }
    }

    private fun showNotice(text: String) {
        handler.removeCallbacks(hideNotice)
        notice.text = text
        notice.visibility = View.VISIBLE
        handler.postDelayed(hideNotice, NOTICE_MILLIS)
    }

    /** Short messages use the in-app notice bar, which replaces its text instead of queueing. */
    private fun showMessage(text: String) = showNotice(text)

    private inner class ShellWebViewClient : WebViewClient() {

        /**
         * Main-frame policy gate. Android's `WebResourceRequest` does not report which frame
         * initiated a top-frame navigation (an iframe targeting `_top` also arrives with
         * `isForMainFrame == true`), so this callback never starts a Custom Tab or system-browser
         * hand-off. Trusted main-frame hand-offs go exclusively through [HandOffBridge].
         */
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            val mainFrame = request.isForMainFrame
            val decision = NavigationPolicy.decide(url, mainFrame)
            if (!mainFrame || decision == Decision.ALLOW) return decision != Decision.ALLOW
            if (recovering) {
                // The start page, loaded to recover, leads somewhere not allowed: stay stopped.
                showLoadError(NavigationPolicy.START_URL)
                return true
            }
            if (request.method != "GET") {
                showMessage(getString(R.string.post_unsupported))
                return true
            }
            when (decision) {
                Decision.AUTH_SESSION -> showNotice(getString(R.string.auth_notice))
                Decision.EXTERNAL -> showMessage(getString(R.string.page_not_allowed))
                Decision.BLOCK, Decision.ALLOW -> Unit
            }
            return true
        }

        /** Runs on a background thread. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url.toString()
            // The MCP host, and any network URL the parser cannot read, is never fetched.
            if (NavigationPolicy.shouldBlockRequest(url)) return forbidden()
            // Main-frame loads that skipped shouldOverrideUrlLoading (for example POST form
            // submissions) still obey the policy: anything not ALLOW is not fetched.
            if (request.isForMainFrame) {
                val decision = NavigationPolicy.decide(url, true)
                if (decision != Decision.ALLOW) {
                    // A missing method counts as not GET.
                    val isGet = request.method == "GET"
                    if (!isGet && (decision == Decision.EXTERNAL || decision == Decision.AUTH_SESSION)) {
                        // Never handed to the browser: it would turn the POST into a GET.
                        refusedPostUrl = url
                        handler.post { showMessage(getString(R.string.post_unsupported)) }
                    }
                    return forbidden()
                }
            }
            return null
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (view !== webView) return
            // A new top document: an export the old one was sending ends here.
            exportBridge.onTopDocumentReplaced(view)
            if (url == null) return
            // The final URL of every main-frame load, after any redirect (SPEC.md section 5).
            // This callback does not report the method, so it never dispatches the URL.
            if (NavigationPolicy.decide(url, true) != Decision.ALLOW) {
                recover(view, url)
                return
            }
            // A different page started: an error shown for an earlier one no longer applies.
            if (errorUrl != null && errorUrl != url) {
                errorUrl = null
                hideError()
            }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (view !== webView) return
            // An allowed page has loaded: recovery is over.
            if (url != null && NavigationPolicy.isSiteHttpsUrl(url)) recovering = false
            // An older page finishing cannot hide the error of the current one.
            if (errorUrl == null) hideError()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (view === webView && request.isForMainFrame) showLoadError(request.url.toString())
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (view === webView && request.isForMainFrame && errorResponse.statusCode >= 500) {
                showLoadError(request.url.toString())
            }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (view === webView) backCallback.isEnabled = view.canGoBack()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            // The renderer crashed or was killed for memory. This WebView is unusable now:
            // replace it and load the site again.
            val wasCurrent = view === webView
            destroyWebView(view)
            if (wasCurrent && !isFinishing && !isDestroyed) {
                backCallback.isEnabled = false
                recovering = false
                createWebView(null)
            }
            return true
        }
    }

    private inner class ShellChromeClient : WebChromeClient() {

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean = fileImport.show(webView, filePathCallback, fileChooserParams)

        // JavaScript dialogs: Android does not say which frame asked, so no native dialog is
        // ever shown (SPEC.md section 5). tldraw.com draws its own dialogs.

        override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            result.confirm()
            return true
        }

        override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            result.cancel()
            return true
        }

        override fun onJsPrompt(
            view: WebView,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult,
        ): Boolean {
            result.cancel()
            return true
        }

        override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            result.confirm()
            return true
        }

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            if (!isUserGesture) return false
            val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
            // onCreateWindow cannot tell which frame opened the popup, so a popup may only load an
            // in-app ALLOW GET in the one WebView — never start Custom Tabs or external hand-off.
            // Trusted main-frame new-window hand-offs go through HandOffBridge instead.
            val catcher = PopupCatcher(view) { url, method ->
                val decision = NavigationPolicy.decide(url, true)
                if (NavigationPolicy.isPopupNavigable(decision, method)) {
                    webView?.loadUrl(url)
                } else if (decision != Decision.BLOCK) {
                    showMessage(getString(R.string.popup_unsupported))
                }
            }
            catchers.add(catcher)
            transport.webView = catcher.webView
            resultMsg.sendToTarget()
            return true
        }
    }

    /**
     * A hidden, short-lived WebView handed to the page as the "new window". It is never attached
     * to the screen and never loads from the network. It catches the first main-frame URL the
     * popup heads to and hands `(url, method)` to [onRequest] only from callbacks that carry both
     * URL and method together (`shouldOverrideUrlLoading`, `shouldInterceptRequest`). Anything
     * seen only by `onPageStarted`, which carries no method, is finished with `method = null` and
     * refused, so a GET for one navigation can never authorize a different URL. Then it destroys
     * itself (SPEC.md section 5). [onDestroy] destroys any that are still alive.
     */
    private inner class PopupCatcher(opener: WebView, private val onRequest: (String, String?) -> Unit) {
        val webView = WebView(opener.context)
        private var done = false
        private val timeout = Runnable { finish(null, null) }

        init {
            webView.settings.javaScriptEnabled = false
            webView.settings.allowFileAccess = false
            webView.settings.allowContentAccess = false
            webView.settings.safeBrowsingEnabled = true
            webView.webViewClient = object : WebViewClient() {
                // Reports URL and method together in one WebResourceRequest.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame) return true
                    val url = request.url.toString()
                    if (url.startsWith("about:", ignoreCase = true)) return false
                    finish(url, request.method)
                    return true
                }

                /** Runs on a background thread. Reports URL and method together; nothing is fetched. */
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    if (request.isForMainFrame) {
                        val url = request.url.toString()
                        if (!url.startsWith("about:", ignoreCase = true)) {
                            val method: String? = request.method
                            handler.post { finish(url, method) }
                        }
                    }
                    return forbidden()
                }

                /**
                 * Carries no method, so it never authorizes a navigation. Posting lets any matched
                 * `(url, method)` runnable already queued by `shouldInterceptRequest` finish first.
                 */
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    if (url != null && !url.startsWith("about:", ignoreCase = true)) {
                        handler.post { finish(url, null) }
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    finish(null, null)
                    return true
                }
            }
            webView.webChromeClient = object : WebChromeClient() {
                override fun onCloseWindow(window: WebView) = finish(null, null)
            }
            handler.postDelayed(timeout, POPUP_TIMEOUT_MILLIS)
        }

        private fun finish(url: String?, method: String?) {
            if (done) return
            done = true
            handler.removeCallbacks(timeout)
            if (url != null) {
                onRequest(url, method)
            }
            // Never destroy a WebView from inside its own callback.
            handler.post { destroyNow() }
        }

        fun destroyNow() {
            done = true
            handler.removeCallbacks(timeout)
            if (catchers.remove(this)) {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    private companion object {
        const val KEY_AUTH_HAND_OFF = "drawshell.authHandOff"
        const val KEY_WEBVIEW_STATE = "drawshell.webViewState"
        const val NOTICE_MILLIS = 10_000L
        const val POPUP_TIMEOUT_MILLIS = 10_000L

        fun forbidden() = WebResourceResponse(
            "text/plain",
            "utf-8",
            403,
            "Forbidden",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )
    }
}
