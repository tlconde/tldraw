import Foundation

/// The four outcomes of SPEC.md section 5. Raw values match `shared/navigation-policy-vectors.json`.
public enum NavigationDecision: String, Sendable, CaseIterable {
    /// Load in the one web view.
    case allow = "ALLOW"
    /// Cancel and open the same URL in `ASWebAuthenticationSession`.
    case authSession = "AUTH_SESSION"
    /// Cancel and hand the URL to the system (`UIApplication.open`).
    case external = "EXTERNAL"
    /// Cancel and do nothing.
    case block = "BLOCK"
}

/// The navigation policy of SPEC.md section 5, as a pure function.
///
/// If this code and `shared/navigation-policy-vectors.json` disagree, the file wins.
public enum NavigationPolicy {
    /// The page the app loads at launch and after an auth session ends.
    public static let startURLString = "https://www.tldraw.com/"

    /// The host the app must never contact, together with all of its subdomains.
    public static let blockedHost = "mcp.tldraw.com"

    static let allowedRegistrableHost = "tldraw.com"
    static let googleAuthHost = "accounts.google.com"

    public static func decide(_ url: URL?, isMainFrame: Bool) -> NavigationDecision {
        decide(url?.absoluteString ?? "", isMainFrame: isMainFrame)
    }

    public static func decide(_ urlString: String, isMainFrame: Bool) -> NavigationDecision {
        // Rule 1: unparseable, empty, or hierarchical without a host.
        guard let parts = URLParts(urlString) else { return .block }
        if parts.isHierarchical, (parts.host ?? "").isEmpty { return .block }
        if specialSchemes.contains(parts.scheme), !parts.isHierarchical { return .block }

        // Rule 2: the MCP host, for every scheme and every frame, including blob: origins.
        if isBlockedHost(parts) { return .block }
        if parts.scheme == "blob", let inner = URLParts(String(parts.rest)), isBlockedHost(inner) {
            return .block
        }

        // Rule 3: subframes and subresources load, except local files.
        guard isMainFrame else {
            return parts.scheme == "file" ? .block : .allow
        }

        // Rule 4: main frame, by scheme.
        switch parts.scheme {
        case "about":
            return .allow
        case "blob":
            guard let inner = URLParts(String(parts.rest)), inner.scheme == "https", isAllowedTldrawOrigin(inner)
            else { return .block }
            return .allow
        case "mailto", "tel", "sms":
            return .external
        case "http":
            return .external
        case "https":
            break
        default:
            // data:, javascript:, file:, intent:, and any unknown scheme.
            return .block
        }

        // Rule 5: Google sign-in leaves the embedded web view.
        if parts.hostWithoutTrailingDot == googleAuthHost { return .authSession }

        // Rule 6: tldraw.com and its subdomains on the default port.
        if isAllowedTldrawOrigin(parts) { return .allow }

        // Rule 7: everything else opens outside the app.
        return .external
    }

    /// True when `url` points at the blocked MCP host or one of its subdomains, including a
    /// `blob:` URL whose inner origin is that host. Used by the download path, which runs before
    /// the policy.
    public static func isBlockedHost(_ url: URL?) -> Bool {
        guard let parts = URLParts(url?.absoluteString ?? "") else { return false }
        if isBlockedHost(parts) { return true }
        if parts.scheme == "blob", let inner = URLParts(String(parts.rest)) { return isBlockedHost(inner) }
        return false
    }

    /// True when a frame's security origin is `https` on tldraw.com or a subdomain, on the default
    /// port, and is not the MCP host. Only such an origin, in the main frame, may start an export
    /// or show a native JavaScript dialog. `port` is 0 when the origin uses the default port, as
    /// `WKSecurityOrigin` reports it.
    public static func isTrustedOrigin(scheme: String, host: String, port: Int) -> Bool {
        guard scheme.lowercased() == "https", !host.isEmpty, port == 0 || port == 443 else { return false }
        // A host is a bare name here. Anything that could change how the string parses is refused.
        guard !host.contains(where: { "/\\@:?#[] %".contains($0) || $0.isWhitespace }) else { return false }
        return decide("https://\(host)/", isMainFrame: true) == .allow
    }

    /// True when a URL may become a native download: a `data:` URL, or anything the policy would
    /// load in the main frame (`https` on an allowed tldraw host, or a `blob:` made by one).
    public static func isExportable(_ url: URL?) -> Bool {
        guard let string = url?.absoluteString, let parts = URLParts(string) else { return false }
        // Whatever the scheme, nothing the policy blocks in every frame (the MCP host, a malformed
        // authority) may become a download.
        if parts.scheme == "data" { return decide(string, isMainFrame: false) == .allow }
        guard parts.scheme == "https" || parts.scheme == "blob" else { return false }
        return decide(string, isMainFrame: true) == .allow
    }

    /// True when a navigation action may hand a URL off outside the web view (to
    /// `ASWebAuthenticationSession` or the system browser). Only a `GET` request initiated by the
    /// trusted tldraw main frame may leave the app — the same bar as exports (SPEC.md section 5).
    public static func canHandOff(
        decision: NavigationDecision,
        isTrustedSource: Bool,
        httpMethod: String?
    ) -> Bool {
        guard decision == .authSession || decision == .external else { return false }
        guard isTrustedSource else { return false }
        return httpMethod?.uppercased() == "GET"
    }

    /// True when a navigation action may start a native download (`WKDownload`) (SPEC.md sections 5
    /// and 7.2). Only the trusted tldraw main frame may start one, and only from an explicit
    /// download link (`shouldPerformDownload`) or a link the page activated (`isLinkActivated`)
    /// opening a `blob:` or `data:` URL in a new tab. Scripted `window.open()` calls with no target
    /// frame are declined.
    public static func shouldStartDownload(
        url: URL?,
        shouldPerformDownload: Bool,
        hasTargetFrame: Bool,
        isLinkActivated: Bool,
        isTrustedSource: Bool
    ) -> Bool {
        guard isTrustedSource, isExportable(url) else { return false }
        if shouldPerformDownload { return true }
        guard !hasTargetFrame, isLinkActivated else { return false }
        let scheme = url?.scheme?.lowercased()
        return scheme == "blob" || scheme == "data"
    }

    // MARK: - Private

    /// Schemes that always carry a host. Without `//` they are malformed for our purposes.
    private static let specialSchemes: Set<String> = ["http", "https", "ws", "wss", "ftp"]

    private static func isBlockedHost(_ parts: URLParts) -> Bool {
        guard var host = parts.host else { return false }
        // Strip every trailing dot here, not just one: blocking must never be the lenient side.
        while host.hasSuffix(".") { host.removeLast() }
        return host == blockedHost || host.hasSuffix("." + blockedHost)
    }

    private static func isAllowedTldrawOrigin(_ parts: URLParts) -> Bool {
        guard let host = parts.hostWithoutTrailingDot, !host.isEmpty else { return false }
        guard parts.port == nil || parts.port == 443 else { return false }
        return host == allowedRegistrableHost || host.hasSuffix("." + allowedRegistrableHost)
    }
}
