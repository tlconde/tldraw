package dev.tlconde.drawshell

import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Trusted main-frame hand-off bridge for links (`<a href>` without `download`) and
 * `window.open(url, ...)` (SPEC.md section 5).
 *
 * Neither Android's `WebViewClient.shouldOverrideUrlLoading` nor `WebChromeClient.onCreateWindow`
 * reports which frame initiated a navigation, so neither callback may launch Custom Tabs or the
 * system browser. Instead, this bridge uses `WebViewCompat.addWebMessageListener` and
 * `addDocumentStartJavaScript` restricted to tldraw origins, and checks
 * `isMainFrame && NavigationPolicy.isSiteHttpsUrl(sourceOrigin)` in native — the same positive
 * source-frame check used for [ExportBridge].
 *
 * Nothing here logs URLs or page content.
 */
internal class HandOffBridge(private val onHandOff: (Decision, String) -> Unit) {

    private var webView: WebView? = null
    private var scriptHandler: ScriptHandler? = null

    /** Installs the bridge on [webView]. Call before the first load. */
    fun attach(webView: WebView) {
        this.webView = webView
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            return
        }
        WebViewCompat.addWebMessageListener(webView, BRIDGE_NAME, ALLOWED_ORIGINS) {
                view, message, sourceOrigin, isMainFrame, _ ->
            onPageMessage(view, message, sourceOrigin.toString(), isMainFrame)
        }
        scriptHandler = WebViewCompat.addDocumentStartJavaScript(
            webView,
            scriptSource(BRIDGE_NAME),
            ALLOWED_ORIGINS,
        )
    }

    /** Removes the bridge from [webView] when the WebView is destroyed or replaced. */
    fun detach(webView: WebView) {
        if (this.webView !== webView) return
        scriptHandler?.remove()
        scriptHandler = null
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.removeWebMessageListener(webView, BRIDGE_NAME)
        }
        this.webView = null
    }

    private fun onPageMessage(view: WebView, message: WebMessageCompat, sourceOrigin: String, isMainFrame: Boolean) {
        if (view !== webView) return
        if (message.type != WebMessageCompat.TYPE_STRING) return
        val url = message.data ?: return
        if (url.isEmpty() || url.length > MAX_URL_CHARS) return
        val decision = NavigationPolicy.decide(url, isMainFrame = true)
        if (!NavigationPolicy.canHandOffFromBridge(decision, isMainFrame, sourceOrigin)) return
        onHandOff(decision, url)
    }

    companion object {
        private const val BRIDGE_NAME = "drawshellNav"
        private const val MAX_URL_CHARS = 8192
        private val ALLOWED_ORIGINS = setOf("https://tldraw.com", "https://*.tldraw.com")

        fun scriptSource(bridgeName: String = BRIDGE_NAME): String = """
            (function () {
              'use strict';
              if (window.top !== window) return;
              var BRIDGE = '$bridgeName', MAX_URL = $MAX_URL_CHARS;
              var origOpen = window.open;
              var origClick = HTMLAnchorElement.prototype.click;
              var port = null;
              var inClick = false;

              function getPort() {
                if (port) return port;
                var p = window[BRIDGE];
                if (!p || typeof p.postMessage !== 'function') return null;
                port = p;
                return port;
              }

              function post(url) {
                var p = getPort();
                if (!p) return false;
                p.postMessage(url);
                return true;
              }

              function isBlank(raw) {
                var s = String(raw || '').trim().toLowerCase();
                if (!s) return true;
                if (s.indexOf('about:blank') !== 0) return false;
                var rest = s.slice(11);
                return rest === '' || rest.charAt(0) === '?' || rest.charAt(0) === '#';
              }

              function siteHttps(u) {
                if (u.protocol !== 'https:' || (u.port !== '' && u.port !== '443')) return false;
                var h = u.hostname.toLowerCase();
                var bare = h;
                while (bare.slice(-1) === '.') bare = bare.slice(0, -1);
                if (bare === 'mcp.tldraw.com' || bare.slice(-15) === '.mcp.tldraw.com') return false;
                if (h.slice(-1) === '.') h = h.slice(0, -1);
                return h === 'tldraw.com' || h.slice(-11) === '.tldraw.com';
              }

              function shouldHandOff(href) {
                if (!href || href.length > MAX_URL) return false;
                try {
                  var u = new URL(href);
                  var p = u.protocol;
                  if (p === 'https:') return !siteHttps(u);
                  return p === 'http:' || p === 'mailto:' || p === 'tel:' || p === 'sms:';
                } catch (e) { return false; }
              }

              function isHandledTarget(target) {
                var t = String(target || '').trim().toLowerCase();
                return t === '' || t === '_self' || t === '_top' || t === '_parent' || t === '_blank';
              }

              window.open = function (url) {
                if (arguments.length > 0 && url !== undefined && url !== null && !isBlank(url)) {
                  try {
                    var resolved = new URL(String(url), document.baseURI).href;
                    if (shouldHandOff(resolved) && post(resolved)) return null;
                  } catch (e) {}
                }
                return origOpen.apply(window, arguments);
              };

              HTMLAnchorElement.prototype.click = function () {
                try {
                  if (!this.hasAttribute('download') && this.hasAttribute('href') &&
                      isHandledTarget(this.getAttribute('target'))) {
                    var href = String(this.href || '');
                    if (shouldHandOff(href) && post(href)) return;
                  }
                } catch (e) {}
                inClick = true;
                try { return origClick.apply(this, arguments); } finally { inClick = false; }
              };

              document.addEventListener('click', function (e) {
                if (inClick || e.defaultPrevented) return;
                try {
                  var t = e.target;
                  var a = t && t.closest ? t.closest('a[href]') : null;
                  if (!a || a.hasAttribute('download') || !isHandledTarget(a.getAttribute('target'))) return;
                  var href = String(a.href || '');
                  if (shouldHandOff(href) && post(href)) e.preventDefault();
                } catch (x) {}
              }, false);

              getPort();
            })();
        """.trimIndent()
    }
}
