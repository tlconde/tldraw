import Foundation
import Testing
@testable import WrapperCore

@Suite("Navigation policy matches shared/navigation-policy-vectors.json")
struct NavigationPolicyVectorTests {
    @Test("vector file loads, is non-empty, and uses only known decisions")
    func vectorFileLoads() throws {
        let file = try SharedVectors.load()
        #expect(!file.vectors.isEmpty)
        #expect(Set(file.decisions) == Set(NavigationDecision.allCases.map(\.rawValue)))
        for vector in file.vectors {
            #expect(NavigationDecision(rawValue: vector.expect) != nil, "unknown decision \(vector.expect)")
        }
    }

    @Test("decide(url, isMainFrame) on the raw string", arguments: SharedVectors.vectorsOrEmpty)
    func vectorOnString(_ vector: PolicyVector) {
        let actual = NavigationPolicy.decide(vector.url, isMainFrame: vector.mainFrame)
        #expect(actual.rawValue == vector.expect, "\(vector.why)")
    }

    /// The app passes WebKit's `URL`, so the same vectors must hold through Foundation's URL too,
    /// whenever Foundation can represent the string at all.
    @Test("decide(url, isMainFrame) through Foundation URL", arguments: SharedVectors.vectorsOrEmpty)
    func vectorOnURL(_ vector: PolicyVector) {
        // Foundation rewrites some raw strings into a different URL (a backslash becomes part of
        // the userinfo). The app only ever passes URLs that WebKit has already normalised.
        if vector.rawOnly == true { return }
        let url = URL(string: vector.url)
        let actual = NavigationPolicy.decide(url, isMainFrame: vector.mainFrame)
        if url == nil {
            #expect(actual == .block, "an unrepresentable URL must block")
        } else {
            #expect(actual.rawValue == vector.expect, "\(vector.why)")
        }
    }
}

@Suite("Navigation policy edge cases beyond the shared vectors")
struct NavigationPolicyEdgeTests {
    @Test func backslashIsNotPartOfTheHost() {
        #expect(NavigationPolicy.decide(#"https://evil.example\@www.tldraw.com/"#, isMainFrame: true) == .external)
    }

    @Test func percentEncodedBlockedHostStillBlocks() {
        #expect(NavigationPolicy.decide("https://mcp%2Etldraw.com/", isMainFrame: false) == .block)
    }

    @Test func manyTrailingDotsOnTheBlockedHostStillBlock() {
        #expect(NavigationPolicy.decide("https://mcp.tldraw.com../", isMainFrame: false) == .block)
    }

    @Test func userinfoPointingAtBlockedHostDoesNotBlockOtherHosts() {
        #expect(NavigationPolicy.decide("https://mcp.tldraw.com@example.org/", isMainFrame: true) == .external)
    }

    @Test func blobFromBlockedHostWithPortIsBlocked() {
        #expect(NavigationPolicy.decide("blob:https://mcp.tldraw.com:443/x", isMainFrame: false) == .block)
    }

    @Test func blobFromTldrawOnOtherPortIsBlockedInMainFrame() {
        #expect(NavigationPolicy.decide("blob:https://www.tldraw.com:8443/x", isMainFrame: true) == .block)
    }

    @Test func httpsWithoutSlashesIsBlocked() {
        #expect(NavigationPolicy.decide("https:www.tldraw.com", isMainFrame: true) == .block)
    }

    @Test func badPortIsBlocked() {
        #expect(NavigationPolicy.decide("https://www.tldraw.com:99999/", isMainFrame: true) == .block)
        #expect(NavigationPolicy.decide("https://www.tldraw.com:44a/", isMainFrame: true) == .block)
    }

    /// Review finding: a delimiter hidden by percent-encoding must not survive into the host.
    @Test(arguments: [
        "https://evil.example%2F.tldraw.com/",
        "https://evil.example%23.tldraw.com/",
        "https://evil.example%3F.tldraw.com/",
        "https://evil.example%40www.tldraw.com/",
        "https://evil.example%5C.tldraw.com/",
        "https://evil.example%3A443.tldraw.com/",
        "https://evil.example%00.tldraw.com/",
        "https://evil.example%20.tldraw.com/",
        "https://evil.example%25.tldraw.com/",
    ])
    func percentEncodedDelimiterInHostIsBlocked(url: String) {
        #expect(NavigationPolicy.decide(url, isMainFrame: true) == .block)
        #expect(!NavigationPolicy.isExportable(URL(string: url)))
    }

    @Test func smsIsExternal() {
        #expect(NavigationPolicy.decide("sms:+10000000000", isMainFrame: true) == .external)
    }

    @Test func isBlockedHostHelper() {
        #expect(NavigationPolicy.isBlockedHost(URL(string: "https://mcp.tldraw.com/x")))
        #expect(NavigationPolicy.isBlockedHost(URL(string: "blob:https://a.mcp.tldraw.com/x")))
        #expect(!NavigationPolicy.isBlockedHost(URL(string: "blob:https://www.tldraw.com/x")))
        #expect(!NavigationPolicy.isBlockedHost(URL(string: "data:image/png;base64,AAAA")))
        #expect(!NavigationPolicy.isBlockedHost(nil))
    }

    @Test(arguments: [
        ("https", "www.tldraw.com", 0, true),
        ("https", "tldraw.com", 443, true),
        ("HTTPS", "WWW.TLDRAW.COM", 0, true),
        ("https", "clerk.tldraw.com", 0, true),
        ("https", "mcp.tldraw.com", 0, false),
        ("https", "a.mcp.tldraw.com", 0, false),
        ("https", "accounts.google.com", 0, false),
        ("https", "challenges.cloudflare.com", 0, false),
        ("https", "www.tldraw.com", 8443, false),
        ("http", "www.tldraw.com", 0, false),
        ("https", "", 0, false),
        ("https", "evil.example/@www.tldraw.com", 0, false),
        ("https", "evil.example#.tldraw.com", 0, false),
        ("https", "evil.example?.tldraw.com", 0, false),
        ("https", "www.tldraw.com:8443", 0, false),
        ("blob", "www.tldraw.com", 0, false),
    ])
    func trustedOrigin(scheme: String, host: String, port: Int, expected: Bool) {
        #expect(NavigationPolicy.isTrustedOrigin(scheme: scheme, host: host, port: port) == expected)
    }

    @Test(arguments: [
        ("blob:https://www.tldraw.com/0b0c1c3e", true),
        ("data:image/png;base64,AAAA", true),
        ("https://assets.tldraw.com/file.png", true),
        ("https://example.org/file.zip", false),
        ("https://mcp.tldraw.com/file", false),
        ("blob:https://mcp.tldraw.com/0b0c1c3e", false),
        ("blob:https://evil.example/0b0c1c3e", false),
        ("http://www.tldraw.com/file.png", false),
        ("about:blank", false),
        ("file:///etc/hosts", false),
    ])
    func exportable(url: String, expected: Bool) {
        #expect(NavigationPolicy.isExportable(URL(string: url)) == expected)
    }

    /// Review findings: an IPv6 literal must have literal brackets around a real address, and a
    /// data: URL naming the MCP host is not exportable.
    @Test(arguments: [
        ("https://%5B::1%5D/", NavigationDecision.block),
        ("https://[abc]/", .block),
        ("https://[::1%25en0]/", .block),
        ("https://[::1]/", .external),
        ("https://[2001:db8::1]:443/", .external),
        ("https://[::ffff:192.0.2.1]/", .external),
    ])
    func ipv6Literals(url: String, expected: NavigationDecision) {
        #expect(NavigationPolicy.decide(url, isMainFrame: true) == expected)
    }

    @Test func malformedIPv6IsBlockedInSubframesToo() {
        #expect(NavigationPolicy.decide("https://[abc]/", isMainFrame: false) == .block)
    }

    @Test func dataURLNamingTheBlockedHostIsNotExportable() {
        #expect(!NavigationPolicy.isExportable(URL(string: "data://mcp.tldraw.com/x")))
        #expect(NavigationPolicy.isExportable(URL(string: "data:text/plain,hello")))
    }

    @Test func nilIsNotExportable() {
        #expect(!NavigationPolicy.isExportable(nil))
    }

    @Test func startURLIsAllowed() {
        #expect(NavigationPolicy.decide(URL(string: NavigationPolicy.startURLString), isMainFrame: true) == .allow)
    }

    @Test func handOffRequiresTrustedMainFrameAndGet() {
        // Trusted main frame + GET is allowed for both authSession and external.
        #expect(NavigationPolicy.canHandOff(decision: .authSession, isTrustedSource: true, httpMethod: "GET"))
        #expect(NavigationPolicy.canHandOff(decision: .authSession, isTrustedSource: true, httpMethod: "get"))
        #expect(NavigationPolicy.canHandOff(decision: .external, isTrustedSource: true, httpMethod: "GET"))

        // Untrusted source (iframe targeting _top or new window, or response callback with no source) is refused.
        #expect(!NavigationPolicy.canHandOff(decision: .authSession, isTrustedSource: false, httpMethod: "GET"))
        #expect(!NavigationPolicy.canHandOff(decision: .external, isTrustedSource: false, httpMethod: "GET"))

        // Non-GET or missing method is refused even from the trusted main frame.
        #expect(!NavigationPolicy.canHandOff(decision: .authSession, isTrustedSource: true, httpMethod: "POST"))
        #expect(!NavigationPolicy.canHandOff(decision: .external, isTrustedSource: true, httpMethod: "POST"))
        #expect(!NavigationPolicy.canHandOff(decision: .authSession, isTrustedSource: true, httpMethod: "HEAD"))
        #expect(!NavigationPolicy.canHandOff(decision: .authSession, isTrustedSource: true, httpMethod: nil))
        #expect(!NavigationPolicy.canHandOff(decision: .external, isTrustedSource: true, httpMethod: nil))

        // Non-hand-off decisions never hand off.
        #expect(!NavigationPolicy.canHandOff(decision: .allow, isTrustedSource: true, httpMethod: "GET"))
        #expect(!NavigationPolicy.canHandOff(decision: .block, isTrustedSource: true, httpMethod: "GET"))
    }

    @Test func downloadActionRequiresExplicitDownloadOrActivatedNewTabLink() {
        let blob = URL(string: "blob:https://www.tldraw.com/abc")
        let data = URL(string: "data:image/png;base64,AAAA")
        let siteHttps = URL(string: "https://assets.tldraw.com/board.tldr")
        let mcp = URL(string: "https://mcp.tldraw.com/file")

        // Explicit download link from trusted main frame.
        #expect(NavigationPolicy.shouldStartDownload(url: blob, shouldPerformDownload: true, hasTargetFrame: true, isLinkActivated: false, isTrustedSource: true))
        #expect(NavigationPolicy.shouldStartDownload(url: data, shouldPerformDownload: true, hasTargetFrame: false, isLinkActivated: false, isTrustedSource: true))
        #expect(NavigationPolicy.shouldStartDownload(url: siteHttps, shouldPerformDownload: true, hasTargetFrame: true, isLinkActivated: true, isTrustedSource: true))

        // Untrusted source (iframe) is always refused.
        #expect(!NavigationPolicy.shouldStartDownload(url: blob, shouldPerformDownload: true, hasTargetFrame: true, isLinkActivated: true, isTrustedSource: false))
        #expect(!NavigationPolicy.shouldStartDownload(url: blob, shouldPerformDownload: false, hasTargetFrame: false, isLinkActivated: true, isTrustedSource: false))

        // New-tab blob:/data: without shouldPerformDownload: only allowed when link-activated.
        #expect(NavigationPolicy.shouldStartDownload(url: blob, shouldPerformDownload: false, hasTargetFrame: false, isLinkActivated: true, isTrustedSource: true))
        #expect(NavigationPolicy.shouldStartDownload(url: data, shouldPerformDownload: false, hasTargetFrame: false, isLinkActivated: true, isTrustedSource: true))

        // Scripted window.open (no target frame, not link-activated, not shouldPerformDownload) MUST be refused.
        #expect(!NavigationPolicy.shouldStartDownload(url: blob, shouldPerformDownload: false, hasTargetFrame: false, isLinkActivated: false, isTrustedSource: true))
        #expect(!NavigationPolicy.shouldStartDownload(url: data, shouldPerformDownload: false, hasTargetFrame: false, isLinkActivated: false, isTrustedSource: true))

        // Same-tab navigation without shouldPerformDownload does not start a download.
        #expect(!NavigationPolicy.shouldStartDownload(url: blob, shouldPerformDownload: false, hasTargetFrame: true, isLinkActivated: true, isTrustedSource: true))

        // https: without shouldPerformDownload in a new tab is not a download, and MCP is never exportable.
        #expect(!NavigationPolicy.shouldStartDownload(url: siteHttps, shouldPerformDownload: false, hasTargetFrame: false, isLinkActivated: true, isTrustedSource: true))
        #expect(!NavigationPolicy.shouldStartDownload(url: mcp, shouldPerformDownload: true, hasTargetFrame: true, isLinkActivated: true, isTrustedSource: true))
    }
}
