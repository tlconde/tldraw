package dev.tlconde.drawshell

import android.content.Context
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature

/**
 * The network-level MCP block (SPEC.md section 5). [ProxyController.setProxyOverride] with reverse
 * bypass sends only `mcp.tldraw.com` and its subdomains ([NavigationPolicy.MCP_PROXY_HOST_PATTERNS])
 * to [DEAD_PROXY], a loopback address where nothing listens, and every other host connects
 * directly. There is no direct fallback, so those connections fail. This covers what request
 * callbacks never see: subresource redirects, WebSockets, and workers.
 *
 * The override is process-wide and lasts as long as the process, so it is set once per process.
 * Nothing may be loaded before [ensure] has reported success: the activity creates no WebView
 * until then. If the WebView lacks [WebViewFeature.PROXY_OVERRIDE] or
 * [WebViewFeature.PROXY_OVERRIDE_REVERSE_BYPASS], or the call fails, [ensure] reports failure and
 * the app loads nothing (fail closed). A later activity tries again.
 */
internal object McpNetworkBlock {

    /** The discard port on loopback. A refused connection there fails the request. */
    private const val DEAD_PROXY = "127.0.0.1:9"

    private enum class State { IDLE, PENDING, READY }

    private var state = State.IDLE
    private val waiters = ArrayList<(Boolean) -> Unit>()

    /**
     * Calls [onResult] on the main thread once the override is in place (true) or cannot be set
     * (false). Calls it at once when the outcome is already known.
     */
    @MainThread
    fun ensure(context: Context, onResult: (Boolean) -> Unit) {
        when (state) {
            State.READY -> onResult(true)
            State.PENDING -> waiters.add(onResult)
            State.IDLE -> {
                // Positive, nested feature checks around the calls, as lint expects them.
                if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE_REVERSE_BYPASS)) {
                        state = State.PENDING
                        waiters.add(onResult)
                        try {
                            val builder = ProxyConfig.Builder().addProxyRule(DEAD_PROXY)
                            NavigationPolicy.MCP_PROXY_HOST_PATTERNS.forEach { builder.addBypassRule(it) }
                            val config = builder.setReverseBypassEnabled(true).build()
                            val main = ContextCompat.getMainExecutor(context.applicationContext)
                            ProxyController.getInstance().setProxyOverride(config, main) { finish(true) }
                        } catch (_: RuntimeException) {
                            // UnsupportedOperationException or IllegalArgumentException from the WebView.
                            finish(false)
                        }
                        return
                    }
                }
                onResult(false)
            }
        }
    }

    /** Stops waiting for a result, for an activity that is going away. */
    @MainThread
    fun forget(onResult: (Boolean) -> Unit) {
        waiters.remove(onResult)
    }

    private fun finish(ok: Boolean) {
        state = if (ok) State.READY else State.IDLE
        val toCall = waiters.toList()
        waiters.clear()
        toCall.forEach { it(ok) }
    }
}
