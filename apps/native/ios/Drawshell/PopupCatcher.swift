import UIKit
import WebKit
import WrapperCore

/// A hidden, short-lived web view handed back to `window.open()` when the page opens a blank
/// window and navigates it afterwards (SPEC.md section 5, platform glue). It loads nothing real:
/// the first non-blank request is cancelled, passed to `onRequest` together with whether the
/// initiating frame was the trusted tldraw main frame, and the view is destroyed. It also goes
/// away after a timeout or when the page closes the window.
@MainActor
final class PopupCatcher: NSObject {
    static let lifetime: Duration = .seconds(10)

    let webView: WKWebView
    private let onRequest: (URLRequest, Bool) -> Void
    private let onDone: (PopupCatcher) -> Void
    private var isFinished = false

    init(
        configuration: WKWebViewConfiguration,
        onRequest: @escaping (URLRequest, Bool) -> Void,
        onDone: @escaping (PopupCatcher) -> Void
    ) {
        // WebKit requires the configuration it passed to createWebViewWith to be used as is.
        webView = WKWebView(frame: CGRect(x: 0, y: 0, width: 1, height: 1), configuration: configuration)
        self.onRequest = onRequest
        self.onDone = onDone
        super.init()
        webView.isHidden = true
        webView.isUserInteractionEnabled = false
        webView.accessibilityElementsHidden = true
        webView.navigationDelegate = self
        webView.uiDelegate = self

        Task { @MainActor [weak self] in
            try? await Task.sleep(for: Self.lifetime)
            self?.finish(with: nil, isTrustedSource: false)
        }
    }

    private func finish(with request: URLRequest?, isTrustedSource: Bool) {
        guard !isFinished else { return }
        isFinished = true
        webView.stopLoading()
        webView.navigationDelegate = nil
        webView.uiDelegate = nil
        webView.removeFromSuperview()
        if let request { onRequest(request, isTrustedSource) }
        onDone(self)
    }

    /// True for no URL, an empty URL, and `about:blank` (with or without a query or fragment).
    /// Every other `about:` URL is a real request and goes through the normal routing.
    static func isBlank(_ url: URL?) -> Bool {
        guard let string = url?.absoluteString.lowercased(), !string.isEmpty else { return true }
        guard string.hasPrefix("about:blank") else { return false }
        let rest = string.dropFirst("about:blank".count)
        return rest.isEmpty || rest.hasPrefix("?") || rest.hasPrefix("#")
    }
}

extension PopupCatcher: WKNavigationDelegate {
    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction
    ) async -> WKNavigationActionPolicy {
        guard navigationAction.targetFrame?.isMainFrame ?? true else { return .cancel }
        if Self.isBlank(navigationAction.request.url) { return .allow }
        let sourceFrame: WKFrameInfo? = navigationAction.sourceFrame
        let isTrustedSource: Bool = {
            guard let frame = sourceFrame, frame.isMainFrame else { return false }
            let origin = frame.securityOrigin
            return NavigationPolicy.isTrustedOrigin(scheme: origin.protocol, host: origin.host, port: origin.port)
        }()
        finish(with: navigationAction.request, isTrustedSource: isTrustedSource)
        return .cancel
    }
}

extension PopupCatcher: WKUIDelegate {
    func webViewDidClose(_ webView: WKWebView) {
        finish(with: nil, isTrustedSource: false)
    }

    /// A blank popup that itself calls window.open() gets nothing.
    func webView(
        _ webView: WKWebView,
        createWebViewWith configuration: WKWebViewConfiguration,
        for navigationAction: WKNavigationAction,
        windowFeatures: WKWindowFeatures
    ) -> WKWebView? {
        nil
    }
}
