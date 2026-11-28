import Foundation
import Testing
@testable import WrapperCore

#if canImport(WebKit)
import WebKit
#endif

@Suite("MCP host content rule list (SPEC section 5, rule 2)")
struct ContentBlockRulesTests {
    private static let filters = ContentBlockRules.mcpHostURLFilters.map {
        try! NSRegularExpression(pattern: $0, options: [.caseInsensitive])
    }

    /// True when any rule of the list matches, which is when WebKit would block the load.
    private static func filterMatches(_ url: String) -> Bool {
        filters.contains { $0.firstMatch(in: url, range: NSRange(url.startIndex..., in: url)) != nil }
    }

    /// Every shared vector the file marks as an MCP-host vector must be caught by the rules, and
    /// no other vector may be caught. The mark is in the fixture, so the expectation does not come
    /// from searching the URL for the very text the rule looks for. NSRegularExpression stands in
    /// for WebKit's matcher here; the patterns use only features both support.
    @Test("rules match exactly the vectors marked mcp", arguments: SharedVectors.vectorsOrEmpty)
    func ruleAgreesWithVectors(_ vector: PolicyVector) {
        if vector.url.hasPrefix("blob:") {
            // WebKit never fetches a blob: URL over the network; the policy blocks those.
            return
        }
        #expect(Self.filterMatches(vector.url) == (vector.mcp == true), "\(vector.why)")
    }

    @Test func theFixtureMarksSomeVectorsAsMCP() throws {
        let marked = try SharedVectors.load().vectors.filter { $0.mcp == true }
        #expect(marked.count >= 9)
        #expect(marked.allSatisfy { $0.expect == "BLOCK" })
    }

    @Test(arguments: [
        "https://mcp.tldraw.com/",
        "https://mcp.tldraw.com:443/mcp",
        "https://user@mcp.tldraw.com/",
        "https://a.b.mcp.tldraw.com/x",
        "https://mcp.tldraw.com./x",
        "https://mcp.tldraw.com?x=1",
        "wss://MCP.TLDRAW.COM/socket",
        "https://mcp%2Etldraw.com/",
        "https://mcp.tldraw%2ecom/x",
        "https://MCP%2etldraw%2Ecom:443/",
        "https://mcp.tldraw.com../",
    ])
    func blocks(_ url: String) {
        #expect(Self.filterMatches(url))
    }

    @Test(arguments: [
        "https://www.tldraw.com/",
        "https://www.tldraw.com/?next=https://mcp.tldraw.com/",
        "https://www.tldraw.com/#mcp.tldraw.com/",
        "https://notmcp.tldraw.com/",
        "https://mcp.tldraw.com.evil.example/",
        "https://mcp.tldraw.community/",
        "https://mcp.tldraw.com@example.org/",
    ])
    func doesNotBlock(_ url: String) {
        #expect(!Self.filterMatches(url))
    }

    @Test func jsonIsValidAndCarriesTheFilter() throws {
        let data = Data(ContentBlockRules.json.utf8)
        let rules = try #require(try JSONSerialization.jsonObject(with: data) as? [[String: Any]])
        #expect(rules.count == ContentBlockRules.mcpHostURLFilters.count)
        #expect(rules.count == 4)
        for (rule, filter) in zip(rules, ContentBlockRules.mcpHostURLFilters) {
            let trigger = try #require(rule["trigger"] as? [String: Any])
            #expect(trigger["url-filter"] as? String == filter)
            let action = try #require(rule["action"] as? [String: Any])
            #expect(action["type"] as? String == "block")
            #expect(trigger["resource-type"] == nil, "the rule must apply to every resource type")
            #expect(trigger["if-domain"] == nil && trigger["unless-domain"] == nil)
        }
    }

    #if canImport(WebKit)
    /// Proves WebKit itself accepts the rule (its regex dialect is narrower than ICU's). The store
    /// lives under this package's git-ignored `.build/` folder and is removed afterwards.
    @Test @MainActor func webKitCompilesTheRuleList() async throws {
        try await withScratchStore { store in
            let list = try await store.compileContentRuleList(
                forIdentifier: ContentBlockRules.identifier,
                encodedContentRuleList: ContentBlockRules.json
            )
            #expect(list?.identifier == ContentBlockRules.identifier)
        }
    }

    /// Guards the test above against passing vacuously: WebKit must reject a url-filter that uses
    /// alternation, which its regex dialect does not support.
    @Test @MainActor func webKitRejectsAnUnsupportedFilter() async throws {
        try await withScratchStore { store in
            let bad = #"[{"trigger":{"url-filter":"^https://(a|b)\\.example/"},"action":{"type":"block"}}]"#
            await #expect(throws: (any Error).self) {
                _ = try await store.compileContentRuleList(forIdentifier: "bad", encodedContentRuleList: bad)
            }
        }
    }

    @MainActor
    private func withScratchStore(_ body: (WKContentRuleListStore) async throws -> Void) async throws {
        var dir = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { dir.deleteLastPathComponent() }
        dir = dir.appendingPathComponent(".build/content-rule-store-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try #require(WKContentRuleListStore(url: dir))
        try await body(store)
    }
    #endif
}
