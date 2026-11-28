import AppKit
import WebKit
import WrapperCore

/// The one macOS window of the app: one WKWebView showing https://www.tldraw.com/.
///
/// Mirrors the iOS `BrowserViewController` policy and privacy rules: nothing is logged (no URL,
/// query string, cookie, or page content), MCP host is blocked via `WKContentRuleList` before the
/// first page load (fail closed), and hand-offs / downloads / JS dialogs require the trusted
/// tldraw main frame.
@MainActor
final class BrowserWindowController: NSWindowController {
    private static let startURL = URL(string: NavigationPolicy.startURLString)!

    private let containerView = NSView()
    private let webView: WKWebView
    private let errorView = ErrorOverlayView()
    private let notice = NoticeBanner()
    private lazy var auth = AuthHandoff { [weak self] in self?.window }
    private lazy var exports = ExportCoordinator(
        windowProvider: { [weak self] in self?.window },
        notify: { [weak self] message in self?.notice.show(message) }
    )

    private var popupCatchers: [ObjectIdentifier: PopupCatcher] = [:]
    private var blockRulesInstalled = false
    private var retryURL: URL?

    init() {
        let configuration = WKWebViewConfiguration()
        // Persistent cookies, local storage, and IndexedDB across restarts (SPEC 6.3).
        configuration.websiteDataStore = .default()
        webView = WKWebView(frame: .zero, configuration: configuration)

        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 1280, height: 820),
            styleMask: [.titled, .closable, .miniaturizable, .resizable],
            backing: .buffered,
            defer: false
        )
        window.title = "tldraw-home"
        window.minSize = NSSize(width: 640, height: 480)
        window.center()
        window.setFrameAutosaveName("tldraw-home.mainWindow")
        window.isReleasedWhenClosed = false
        window.contentView = containerView

        super.init(window: window)
        configureWebView()
        layOutViews()
        installBlockRulesThenLoad()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    func reloadCurrentPage() {
        if webView.url != nil {
            webView.reload()
        } else {
            loadStartPage()
        }
    }

    func loadStartPage() {
        guard blockRulesInstalled else {
            retry()
            return
        }
        load(Self.startURL)
    }

    // MARK: - Setup

    private func configureWebView() {
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = false
        webView.allowsLinkPreview = false
        #if DRAWSHELL_INSPECTABLE
        webView.isInspectable = true
        #else
        webView.isInspectable = false
        #endif
    }

    private func layOutViews() {
        for subview in [webView, errorView, notice] {
            subview.translatesAutoresizingMaskIntoConstraints = false
            containerView.addSubview(subview)
        }
        NSLayoutConstraint.activate([
            webView.topAnchor.constraint(equalTo: containerView.topAnchor),
            webView.bottomAnchor.constraint(equalTo: containerView.bottomAnchor),
            webView.leadingAnchor.constraint(equalTo: containerView.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: containerView.trailingAnchor),

            errorView.topAnchor.constraint(equalTo: containerView.topAnchor),
            errorView.bottomAnchor.constraint(equalTo: containerView.bottomAnchor),
            errorView.leadingAnchor.constraint(equalTo: containerView.leadingAnchor),
            errorView.trailingAnchor.constraint(equalTo: containerView.trailingAnchor),

            notice.centerXAnchor.constraint(equalTo: containerView.centerXAnchor),
            notice.bottomAnchor.constraint(equalTo: containerView.bottomAnchor, constant: -24),
            notice.leadingAnchor.constraint(greaterThanOrEqualTo: containerView.leadingAnchor, constant: 16),
            notice.trailingAnchor.constraint(lessThanOrEqualTo: containerView.trailingAnchor, constant: -16),
        ])
        errorView.onRetry = { [weak self] in self?.retry() }
    }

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
        load(retryURL ?? Self.startURL)
    }

    // MARK: - Routing

    private func act(on decision: NavigationDecision, for request: URLRequest, isTrustedSource: Bool) {
        guard let url = request.url else { return }
        switch decision {
        case .allow:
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
                if isTrustedSource { notice.show("That action cannot open outside the app.") }
                return
            }
            startAuthSession(url)
        case .external:
            guard NavigationPolicy.canHandOff(
                decision: decision,
                isTrustedSource: isTrustedSource,
                httpMethod: request.httpMethod
            ) else {
                if isTrustedSource { notice.show("That action cannot open outside the app.") }
                return
            }
            NSWorkspace.shared.open(url)
        case .block:
            break
        }
    }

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

    private func isTrusted(_ frame: WKFrameInfo?) -> Bool {
        guard let frame, frame.isMainFrame else { return false }
        let origin = frame.securityOrigin
        return NavigationPolicy.isTrustedOrigin(scheme: origin.protocol, host: origin.host, port: origin.port)
    }

    private func startAuthSession(_ url: URL) {
        auth.start(url: url) { [weak self] in
            guard let self else { return }
            self.load(Self.startURL)
            self.notice.show("If you are still signed out, use email sign-in.")
        }
    }

    private func isBlank(_ url: URL?) -> Bool {
        PopupCatcher.isBlank(url)
    }
}

// MARK: - WKNavigationDelegate

extension BrowserWindowController: WKNavigationDelegate {
    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction
    ) async -> WKNavigationActionPolicy {
        let url = navigationAction.request.url
        let sourceFrame: WKFrameInfo? = navigationAction.sourceFrame
        let trustedSource = isTrusted(sourceFrame)
        let isLinkActivated = navigationAction.navigationType == .linkActivated

        if navigationAction.shouldPerformDownload {
            return NavigationPolicy.shouldStartDownload(
                url: url,
                shouldPerformDownload: true,
                hasTargetFrame: navigationAction.targetFrame != nil,
                isLinkActivated: isLinkActivated,
                isTrustedSource: trustedSource
            ) ? .download : .cancel
        }

        guard let targetFrame = navigationAction.targetFrame else {
            if isBlank(url) { return trustedSource ? .allow : .cancel }
            if NavigationPolicy.shouldStartDownload(
                url: url,
                shouldPerformDownload: false,
                hasTargetFrame: false,
                isLinkActivated: isLinkActivated,
                isTrustedSource: trustedSource
            ) {
                return .download
            }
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

        if wantsDownload {
            if navigationResponse.isForMainFrame {
                notice.show("That file cannot be saved from here. Use an export option instead.")
            }
            return .cancel
        }

        guard navigationResponse.isForMainFrame else { return .allow }
        let decision = NavigationPolicy.decide(response.url, isMainFrame: true)
        return decision == .allow ? .allow : .cancel
    }

    func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
        exports.track(download)
    }

    func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
        exports.track(download)
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        errorView.hide()
        retryURL = nil
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        handleLoadFailure(error)
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        handleLoadFailure(error)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        if webView.url != nil {
            webView.reload()
        } else {
            load(Self.startURL)
        }
    }

    private func handleLoadFailure(_ error: Error) {
        let nsError = error as NSError
        if nsError.domain == NSURLErrorDomain, nsError.code == NSURLErrorCancelled { return }
        if nsError.domain == "WebKitErrorDomain", nsError.code == 102 { return }

        let candidates = [nsError.userInfo[NSURLErrorFailingURLErrorKey] as? URL, webView.url]
        retryURL = candidates.compactMap { $0 }.first { url in
            url.scheme?.lowercased() == "https" && NavigationPolicy.decide(url, isMainFrame: true) == .allow
        }
        errorView.show(title: "Can't reach tldraw.com", message: nsError.localizedDescription)
    }
}

// MARK: - WKUIDelegate

extension BrowserWindowController: WKUIDelegate {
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

        let catcher = PopupCatcher(
            configuration: configuration,
            onRequest: { [weak self] request, isTrustedNav in
                self?.routeNewWindow(request, isTrustedSource: isTrustedNav)
            },
            onDone: { [weak self] catcher in self?.popupCatchers[ObjectIdentifier(catcher)] = nil }
        )
        popupCatchers[ObjectIdentifier(catcher)] = catcher
        containerView.addSubview(catcher.webView, positioned: .below, relativeTo: webView)
        return catcher.webView
    }

    func webView(
        _ webView: WKWebView,
        runOpenPanelWith parameters: WKOpenPanelParameters,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping @MainActor ([URL]?) -> Void
    ) {
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = parameters.allowsDirectories
        panel.allowsMultipleSelection = parameters.allowsMultipleSelection

        if let window {
            panel.beginSheetModal(for: window) { response in
                completionHandler(response == .OK ? panel.urls : nil)
            }
        } else {
            completionHandler(panel.runModal() == .OK ? panel.urls : nil)
        }
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptAlertPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo
    ) async {
        guard isTrusted(frame) else { return }
        let alert = NSAlert()
        alert.messageText = "\(frame.securityOrigin.host) says"
        alert.informativeText = message
        alert.addButton(withTitle: "OK")
        _ = await runAlert(alert)
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptConfirmPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo
    ) async -> Bool {
        guard isTrusted(frame) else { return false }
        let alert = NSAlert()
        alert.messageText = "\(frame.securityOrigin.host) says"
        alert.informativeText = message
        alert.addButton(withTitle: "OK")
        alert.addButton(withTitle: "Cancel")
        return await runAlert(alert) == .alertFirstButtonReturn
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptTextInputPanelWithPrompt prompt: String,
        defaultText: String?,
        initiatedByFrame frame: WKFrameInfo
    ) async -> String? {
        guard isTrusted(frame) else { return nil }
        let alert = NSAlert()
        alert.messageText = "\(frame.securityOrigin.host) says"
        alert.informativeText = prompt
        alert.addButton(withTitle: "OK")
        alert.addButton(withTitle: "Cancel")
        let field = NSTextField(frame: NSRect(x: 0, y: 0, width: 280, height: 24))
        field.stringValue = defaultText ?? ""
        alert.accessoryView = field
        guard await runAlert(alert) == .alertFirstButtonReturn else { return nil }
        return field.stringValue
    }

    private func runAlert(_ alert: NSAlert) async -> NSApplication.ModalResponse {
        guard let window else { return alert.runModal() }
        return await withCheckedContinuation { continuation in
            alert.beginSheetModal(for: window) { response in
                continuation.resume(returning: response)
            }
        }
    }
}
