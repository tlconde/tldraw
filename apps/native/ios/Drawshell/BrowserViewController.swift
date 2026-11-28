import UIKit
import WebKit
import WrapperCore

/// The one screen of the app: one WKWebView showing tldraw.com (SPEC.md sections 3, 5, 8).
///
/// Privacy rule for this file and its helpers: nothing is logged. No URL, query string, cookie,
/// or page content ever reaches a log.
final class BrowserViewController: UIViewController {
    private static let startURL = URL(string: NavigationPolicy.startURLString)!

    private var webView: WKWebView
    private let errorView = ErrorOverlayView()
    private let notice = NoticeBanner()
    private lazy var auth = AuthHandoff { [weak self] in self?.view.window }
    private lazy var exports = ExportCoordinator(presenter: self) { [weak self] message in
        self?.notice.show(message)
    }

    private var popupCatchers: [ObjectIdentifier: PopupCatcher] = [:]
    private var blockRulesInstalled = false
    private var retryURL: URL?
    private var committedURL: URL?
    private var recovery = WebContentRecovery()

    init() {
        let configuration = WKWebViewConfiguration()
        // Persistent cookies, local storage and IndexedDB in the app container (SPEC 6.3).
        configuration.websiteDataStore = .default()
        configuration.allowsInlineMediaPlayback = true
        // Respect the page's own viewport limits, so the page, not the scroll view, owns zoom.
        configuration.ignoresViewportScaleLimits = false
        configuration.dataDetectorTypes = []
        webView = WKWebView(frame: .zero, configuration: configuration)
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        configureWebView()
        layOutViews()
        installBlockRulesThenLoad()
    }

    // MARK: - Setup

    private func configureWebView() {
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsLinkPreview = false
        webView.allowsBackForwardNavigationGestures = false
        webView.isInspectable = BuildFlags.webInspector

        // The page draws and pans its own canvas. The scroll view must never move or zoom it.
        let scrollView = webView.scrollView
        scrollView.bounces = false
        scrollView.alwaysBounceVertical = false
        scrollView.alwaysBounceHorizontal = false
        scrollView.bouncesZoom = false
        scrollView.isScrollEnabled = false
        scrollView.contentInsetAdjustmentBehavior = .never
        scrollView.showsVerticalScrollIndicator = false
        scrollView.showsHorizontalScrollIndicator = false
        lockZoom()
    }

    private func layOutViews() {
        // Pinned to the safe area so the page's toolbars never sit under the notch or the home
        // indicator, without asking the scroll view to adjust insets.
        attachWebView()
        for subview in [errorView, notice] as [UIView] {
            subview.translatesAutoresizingMaskIntoConstraints = false
            view.addSubview(subview)
        }
        let guide = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            errorView.topAnchor.constraint(equalTo: view.topAnchor),
            errorView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            errorView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            errorView.trailingAnchor.constraint(equalTo: view.trailingAnchor),

            notice.centerXAnchor.constraint(equalTo: guide.centerXAnchor),
            notice.bottomAnchor.constraint(equalTo: guide.bottomAnchor, constant: -24),
            notice.leadingAnchor.constraint(greaterThanOrEqualTo: guide.leadingAnchor, constant: 16),
            notice.trailingAnchor.constraint(lessThanOrEqualTo: guide.trailingAnchor, constant: -16),
        ])
        errorView.onRetry = { [weak self] in self?.retry() }
    }

    private func attachWebView() {
        webView.translatesAutoresizingMaskIntoConstraints = false
        view.insertSubview(webView, at: 0)
        let guide = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            webView.topAnchor.constraint(equalTo: guide.topAnchor),
            webView.bottomAnchor.constraint(equalTo: guide.bottomAnchor),
            webView.leadingAnchor.constraint(equalTo: guide.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: guide.trailingAnchor),
        ])
    }

    /// Compiles the rule list that blocks every load to the MCP host (SPEC 5, rule 2) and only
    /// then loads the site. If the rule list cannot be installed the app fails closed.
    private func installBlockRulesThenLoad() {
        Task { @MainActor in
            do {
                // Pen controls are optional; a missing script must not prevent the editor loading.
                if let drawPensURL = Bundle.main.url(forResource: "draw-pens", withExtension: "js"),
                   let drawPens = try? String(contentsOf: drawPensURL, encoding: .utf8) {
                    webView.configuration.userContentController.addUserScript(WKUserScript(
                        source: drawPens, injectionTime: .atDocumentStart,
                        forMainFrameOnly: true, in: .page
                    ))
                }
                guard let script = Bundle.main.url(forResource: "import-limit", withExtension: "js") else {
                    throw BlockRulesUnavailable()
                }
                let importGuard = try String(contentsOf: script, encoding: .utf8)
                webView.configuration.userContentController.addUserScript(WKUserScript(
                    source: "(\(importGuard))(message => window.alert(message))", injectionTime: .atDocumentStart, forMainFrameOnly: false
                ))
                guard let store = WKContentRuleListStore.default(),
                      let list = try await store.compileContentRuleList(
                          forIdentifier: ContentBlockRules.identifier,
                          encodedContentRuleList: ContentBlockRules.json
                      )
                else { throw BlockRulesUnavailable() }
                webView.configuration.userContentController.add(list)
                blockRulesInstalled = true
                load(Self.startURL)
            } catch {
                errorView.show(
                    title: "tldraw-home could not start",
                    message: "The content blocker failed to load, so the page was not opened."
                )
            }
        }
    }

    private struct BlockRulesUnavailable: Error {}

    private func load(_ url: URL) {
        load(URLRequest(url: url))
    }

    private func load(_ request: URLRequest) {
        errorView.hide()
        webView.load(request)
    }

    private func retry() {
        guard blockRulesInstalled else {
            errorView.hide()
            installBlockRulesThenLoad()
            return
        }
        recovery = WebContentRecovery()
        webView.load(URLRequest(url: retryURL ?? Self.startURL))
    }

    private func lockZoom() {
        let scrollView = webView.scrollView
        scrollView.minimumZoomScale = 1
        scrollView.maximumZoomScale = 1
        scrollView.pinchGestureRecognizer?.isEnabled = false
    }

    // MARK: - Routing

    /// Acts on a decision for a navigation that was cancelled in the web view. The original
    /// request is kept for `.allow`, so a form posted to a new window is not replayed as a GET.
    /// Hand-offs outside the app (`.authSession`, `.external`) start only for a GET initiated by
    /// the trusted tldraw main frame (SPEC.md section 5).
    private func act(on decision: NavigationDecision, for request: URLRequest, isTrustedSource: Bool) {
        guard let url = request.url else { return }
        switch decision {
        case .allow:
            // WebKit does not always hand over the body of a form posted to a new window.
            // Replaying it empty would send the server a different request, so it is not sent.
            let method = (request.httpMethod ?? "GET").uppercased()
            if method != "GET", method != "HEAD", request.httpBody == nil, request.httpBodyStream == nil {
                notice.show("That action opens a new window, which this app cannot do.")
                return
            }
            load(request)
        case .authSession:
            guard NavigationPolicy.canHandOff(
                decision: decision,
                isTrustedSource: isTrustedSource,
                httpMethod: request.httpMethod
            ) else {
                if isTrustedSource {
                    notice.show("That action cannot open outside the app.")
                }
                return
            }
            startAuthSession(url)
        case .external:
            guard NavigationPolicy.canHandOff(
                decision: decision,
                isTrustedSource: isTrustedSource,
                httpMethod: request.httpMethod
            ) else {
                if isTrustedSource {
                    notice.show("That action cannot open outside the app.")
                }
                return
            }
            UIApplication.shared.open(url, options: [:], completionHandler: nil)
        case .block:
            break
        }
    }

    /// A new window never becomes a visible second web view (SPEC 5, platform glue). An https
    /// page the policy allows loads in the one web view. An `about:` page is dropped, and a
    /// `blob:` page is declined with a notice: loading either would replace the open board with a
    /// page that has no way back.
    private func routeNewWindow(_ request: URLRequest, isTrustedSource: Bool) {
        guard isTrustedSource else { return }
        switch request.url?.scheme?.lowercased() {
        case "about":
            return
        case "blob", "data":
            notice.show("That opens in a new window, which this app cannot do. Use an export option instead.")
        default:
            act(on: NavigationPolicy.decide(request.url, isMainFrame: true), for: request, isTrustedSource: true)
        }
    }

    /// True for the main frame while it shows an allowed tldraw origin. Only that frame may start
    /// a native export, hand off to native sign-in or the system browser, or show a native
    /// JavaScript dialog. Iframes, whoever they belong to, may not.
    private func isTrusted(_ frame: WKFrameInfo?) -> Bool {
        guard let frame, frame.isMainFrame else { return false }
        let origin = frame.securityOrigin
        return NavigationPolicy.isTrustedOrigin(scheme: origin.protocol, host: origin.host, port: origin.port)
    }

    private func startAuthSession(_ url: URL) {
        auth.start(url: url) { [weak self] in
            guard let self else { return }
            // Whatever happened in the system browser, start over from the site and say what the
            // fallback is. A2 in SPEC 6.1 decides whether the web view is now signed in.
            self.load(Self.startURL)
            self.notice.show("If you are still signed out, use email sign-in.")
        }
    }

    private func isBlank(_ url: URL?) -> Bool {
        PopupCatcher.isBlank(url)
    }
}

// MARK: - WKNavigationDelegate

extension BrowserViewController: WKNavigationDelegate {
    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction
    ) async -> WKNavigationActionPolicy {
        let url = navigationAction.request.url
        // Declared non-optional, but WebKit can hand back nil for some actions.
        let sourceFrame: WKFrameInfo? = navigationAction.sourceFrame
        let trustedSource = isTrusted(sourceFrame)
        let isLinkActivated = navigationAction.navigationType == .linkActivated

        // Downloads first (SPEC 5 and 7.2). Only the tldraw page in the main frame may start one,
        // and only for a blob:, data:, or allowed https URL. The MCP host is never contacted.
        if navigationAction.shouldPerformDownload || navigationAction.targetFrame == nil,
           let url, !DownloadRules.permitsDataExport(url) {
            notice.show("The data export is too large or has an invalid header.")
            return .cancel
        }
        if navigationAction.shouldPerformDownload {
            return NavigationPolicy.shouldStartDownload(
                url: url,
                shouldPerformDownload: true,
                hasTargetFrame: navigationAction.targetFrame != nil,
                isLinkActivated: isLinkActivated,
                isTrustedSource: trustedSource
            ) ? .download : .cancel
        }

        // A new-window request (target=_blank, or window.open) has no target frame.
        guard let targetFrame = navigationAction.targetFrame else {
            // Blank: let WebKit go on to createWebViewWith only when the trusted main frame asked.
            if isBlank(url) { return trustedSource ? .allow : .cancel }
            // A blob:/data: file the tldraw page opens via an activated link in a new tab is saved
            // as an export; scripted window.open() falls through to routeNewWindow and is declined.
            if NavigationPolicy.shouldStartDownload(
                url: url,
                shouldPerformDownload: false,
                hasTargetFrame: false,
                isLinkActivated: isLinkActivated,
                isTrustedSource: trustedSource
            ) {
                return .download
            }
            // Any other real URL is routed here, once, and no window is created.
            routeNewWindow(navigationAction.request, isTrustedSource: trustedSource)
            return .cancel
        }

        let decision = NavigationPolicy.decide(url, isMainFrame: targetFrame.isMainFrame)
        if decision == .allow { return .allow }
        if targetFrame.isMainFrame {
            act(on: decision, for: navigationAction.request, isTrustedSource: trustedSource)
        }
        return .cancel
    }

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationResponse: WKNavigationResponse
    ) async -> WKNavigationResponsePolicy {
        let response = navigationResponse.response
        if NavigationPolicy.isBlockedHost(response.url) { return .cancel }

        let wantsDownload: Bool = {
            if !navigationResponse.canShowMIMEType { return true }
            guard let http = response as? HTTPURLResponse else { return false }
            return DownloadRules.isAttachment(contentDisposition: http.value(forHTTPHeaderField: "Content-Disposition"))
        }()

        // A response that asks to be saved is never turned into an export. At this point WebKit
        // says which frame is being navigated, not who started the navigation, so the app cannot
        // tell the tldraw page's own request from one an iframe pushed into the main frame.
        // Exports therefore start only from a link the tldraw page itself activates (the
        // `shouldPerformDownload` branch above). This ends here, and nothing is handed to the
        // system browser.
        if wantsDownload {
            if navigationResponse.isForMainFrame {
                notice.show("That file cannot be saved from here. Use an export option instead.")
            }
            return .cancel
        }

        guard navigationResponse.isForMainFrame else { return .allow }

        // The action was already checked. The response is checked again, so that whatever the
        // final URL turned out to be, a document outside the allow-list is never shown in the app.
        // At response time WebKit no longer reports the initiating frame or HTTP method, so this
        // callback only cancels disallowed responses and never starts native sign-in or hands off
        // to the system browser.
        let decision = NavigationPolicy.decide(response.url, isMainFrame: true)
        guard decision == .allow else {
            return .cancel
        }
        return .allow
    }

    func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
        exports.track(download)
    }

    func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
        exports.track(download)
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        guard webView === self.webView else { return }
        committedURL = webView.url
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard webView === self.webView else { return }
        errorView.hide()
        retryURL = nil
        lockZoom()
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        guard webView === self.webView else { return }
        handleLoadFailure(error)
    }

    /// A load can also fail after it committed, leaving a partial page. Same Retry view.
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        guard webView === self.webView else { return }
        handleLoadFailure(error)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        guard blockRulesInstalled, webView === self.webView else { return }
        let target = [webView.url, committedURL, retryURL].compactMap { $0 }.first {
            $0.scheme?.lowercased() == "https" && NavigationPolicy.decide($0, isMainFrame: true) == .allow
        } ?? Self.startURL
        retryURL = target
        // Discard the dead page proxy. Its configuration retains the website
        // data store, compiled rules and page scripts used by the new view.
        let replacement = WKWebView(frame: .zero, configuration: webView.configuration)
        webView.navigationDelegate = nil
        webView.uiDelegate = nil
        webView.removeFromSuperview()
        self.webView = replacement
        configureWebView()
        attachWebView()
        errorView.show(title: "The drawing page stopped responding",
                       message: "You can retry opening this board.")
        if recovery.shouldRestart(at: ProcessInfo.processInfo.systemUptime) {
            replacement.load(URLRequest(url: target))
        }
    }

    private func handleLoadFailure(_ error: Error) {
        let nsError = error as NSError
        // Cancellations we caused ourselves: policy cancel, a navigation that became a download,
        // or a load superseded by a newer one.
        if nsError.domain == NSURLErrorDomain, nsError.code == NSURLErrorCancelled { return }
        if nsError.domain == "WebKitErrorDomain", nsError.code == 102 { return } // frame load interrupted

        // Retry the URL that failed, or the committed page, whichever the policy still allows.
        let candidates = [nsError.userInfo[NSURLErrorFailingURLErrorKey] as? URL, webView.url, retryURL, committedURL]
        retryURL = candidates.compactMap { $0 }.first { url in
            url.scheme?.lowercased() == "https" && NavigationPolicy.decide(url, isMainFrame: true) == .allow
        }
        errorView.show(title: "Can't reach tldraw.com", message: nsError.localizedDescription)
    }
}

// MARK: - WKUIDelegate

extension BrowserViewController: WKUIDelegate {
    func webView(
        _ webView: WKWebView,
        createWebViewWith configuration: WKWebViewConfiguration,
        for navigationAction: WKNavigationAction,
        windowFeatures: WKWindowFeatures
    ) -> WKWebView? {
        let sourceFrame: WKFrameInfo? = navigationAction.sourceFrame
        let trustedOpener = isTrusted(sourceFrame)
        if !isBlank(navigationAction.request.url) {
            routeNewWindow(navigationAction.request, isTrustedSource: trustedOpener)
            return nil
        }

        guard trustedOpener else { return nil }

        // window.open() with no URL (or about:blank) that the opener navigates afterwards: catch
        // the first real URL in a hidden, short-lived web view, route it, then destroy the view.
        let catcher = PopupCatcher(
            configuration: configuration,
            onRequest: { [weak self] request, isTrustedNav in
                self?.routeNewWindow(request, isTrustedSource: isTrustedNav)
            },
            onDone: { [weak self] catcher in self?.popupCatchers[ObjectIdentifier(catcher)] = nil }
        )
        popupCatchers[ObjectIdentifier(catcher)] = catcher
        view.insertSubview(catcher.webView, at: 0)
        return catcher.webView
    }

    // JavaScript dialogs. Only the tldraw page in the main frame gets one, the dialog names the
    // site that asked, and every path answers the page: an iframe, or a moment when another sheet
    // is on screen, gets the same answer as Cancel.

    func webView(
        _ webView: WKWebView,
        runJavaScriptAlertPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo
    ) async {
        guard isTrusted(frame) else { return }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let answer = DialogAnswer(continuation, fallback: ())
            let alert = UIAlertController(title: dialogTitle(for: frame), message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in answer.give(()) })
            if !presentDialog(alert) { answer.give(()) }
        }
        exports.resumeQueue()
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptConfirmPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo
    ) async -> Bool {
        guard isTrusted(frame) else { return false }
        defer { exports.resumeQueue() }
        return await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
            let answer = DialogAnswer(continuation, fallback: false)
            let alert = UIAlertController(title: dialogTitle(for: frame), message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in answer.give(false) })
            alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in answer.give(true) })
            if !presentDialog(alert) { answer.give(false) }
        }
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptTextInputPanelWithPrompt prompt: String,
        defaultText: String?,
        initiatedByFrame frame: WKFrameInfo
    ) async -> String? {
        guard isTrusted(frame) else { return nil }
        defer { exports.resumeQueue() }
        return await withCheckedContinuation { (continuation: CheckedContinuation<String?, Never>) in
            let answer = DialogAnswer(continuation, fallback: nil)
            let alert = UIAlertController(title: dialogTitle(for: frame), message: prompt, preferredStyle: .alert)
            alert.addTextField { $0.text = defaultText }
            alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in answer.give(nil) })
            alert.addAction(UIAlertAction(title: "OK", style: .default) { [weak alert] _ in
                answer.give(alert?.textFields?.first?.text ?? "")
            })
            if !presentDialog(alert) { answer.give(nil) }
        }
    }

    /// The site that controls the dialog, so it cannot pass for a message from the app itself.
    private func dialogTitle(for frame: WKFrameInfo) -> String {
        "\(frame.securityOrigin.host) says"
    }

    /// Presents a dialog only when this screen is visible and nothing else is presented or in
    /// transition. UIKit drops a presentation over a sheet that is still animating, and the
    /// dialog's actions would then never run. Returns false when the dialog was not presented.
    private func presentDialog(_ controller: UIViewController) -> Bool {
        guard view.window != nil, presentedViewController == nil, !isBeingPresented, !isBeingDismissed else {
            return false
        }
        present(controller, animated: true)
        // Set synchronously when UIKit accepts the presentation.
        return presentedViewController === controller
    }
}

/// Answers a JavaScript dialog exactly once.
///
/// Only the alert's buttons hold this object. If the alert goes away without a button being
/// tapped (its presentation was dropped, or the scene was torn down), the object is released and
/// the page gets the fallback answer, so page script is never left waiting.
private final class DialogAnswer<Value: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<Value, Never>?
    private let fallback: Value

    init(_ continuation: CheckedContinuation<Value, Never>, fallback: Value) {
        self.continuation = continuation
        self.fallback = fallback
    }

    func give(_ value: Value) {
        lock.lock()
        let pending = continuation
        continuation = nil
        lock.unlock()
        pending?.resume(returning: value)
    }

    deinit {
        continuation?.resume(returning: fallback)
    }
}
