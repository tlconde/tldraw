import AppKit
import WebKit
import WrapperCore

/// Hidden, short-lived WKWebView handed back to `window.open()` when the page opens a blank
/// window and navigates it afterwards. Mirrors the iOS `PopupCatcher`.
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
        webView = WKWebView(frame: CGRect(x: 0, y: 0, width: 1, height: 1), configuration: configuration)
        self.onRequest = onRequest
        self.onDone = onDone
        super.init()
        webView.isHidden = true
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

    func webView(
        _ webView: WKWebView,
        createWebViewWith configuration: WKWebViewConfiguration,
        for navigationAction: WKNavigationAction,
        windowFeatures: WKWindowFeatures
    ) -> WKWebView? {
        nil
    }
}
