import Foundation

/// The `WKContentRuleList` source that enforces SPEC.md section 5 rule 2 below the policy: every
/// load to `mcp.tldraw.com` or a subdomain of it is blocked, for every resource type, so page
/// scripts (fetch, XHR, WebSocket, images, frames) cannot reach the MCP host either.
///
/// WebKit's `url-filter` regex has no alternation, so the pattern is written without `|`.
/// It matches the host part only: `scheme://[anything-without-slash ending in "." or "@"]mcp.tldraw.com`
/// followed by optional trailing dots and then a port, path, query, or fragment delimiter.
/// It may over-block a contrived userinfo such as `https://mcp.tldraw.com:pw@other.example/`;
/// that is the safe direction.
public enum ContentBlockRules {
    public static let identifier = "drawshell.block-mcp-host.v2"

    /// The regexes used as `url-filter`, one rule each. Exposed for tests.
    ///
    /// WebKit normalises a host before it loads it, so the first pattern (plain dots) is the one
    /// that matters. The others cover a dot written as `%2e`, in case a URL ever reaches the
    /// matcher before that normalisation. Without alternation, each spelling needs its own rule.
    public static let mcpHostURLFilters: [String] = {
        let dots = [#"\."#, "%2e"]
        return dots.flatMap { first in
            dots.map { second in
                #"^[a-z][-+.a-z0-9]*://([^/?#]*[.@])?mcp"# + first + "tldraw" + second + #"com\.*[:/?#]"#
            }
        }
    }()

    /// The JSON handed to `WKContentRuleListStore.compileContentRuleList`.
    public static var json: String {
        let rules = mcpHostURLFilters.map { filter -> String in
            // Backslashes must be doubled inside the JSON string literal.
            let escaped = filter.replacingOccurrences(of: #"\"#, with: #"\\"#)
            return """
              {
                "trigger": { "url-filter": "\(escaped)", "url-filter-is-case-sensitive": false },
                "action": { "type": "block" }
              }
            """
        }
        return "[\n" + rules.joined(separator: ",\n") + "\n]"
    }
}
