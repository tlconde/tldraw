import Foundation
import Testing

/// One entry of `shared/navigation-policy-vectors.json`.
struct PolicyVector: Decodable, Sendable, CustomTestStringConvertible {
    let url: String
    let mainFrame: Bool
    let expect: String
    let why: String
    /// True when the vector only holds for the string exactly as written (see `_rawOnly` in the file).
    let rawOnly: Bool?
    /// True when the vector's host is the MCP host (see `_mcp` in the file).
    let mcp: Bool?

    var testDescription: String { "\(mainFrame ? "main" : "sub ") \(url.isEmpty ? "<empty>" : url)" }
}

struct VectorFile: Decodable, Sendable {
    let decisions: [String]
    let vectors: [PolicyVector]
}

/// Loads the shared vectors from the repository, resolved from this file's location, so the iOS
/// suite and the Android suite read the very same file.
enum SharedVectors {
    /// ios/WrapperCore/Tests/WrapperCoreTests/SharedVectors.swift -> repository root.
    static let repositoryRoot: URL = {
        var url = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { url.deleteLastPathComponent() }
        return url
    }()

    static let fileURL = repositoryRoot
        .appendingPathComponent("shared")
        .appendingPathComponent("navigation-policy-vectors.json")

    static func load() throws -> VectorFile {
        try JSONDecoder().decode(VectorFile.self, from: Data(contentsOf: fileURL))
    }

    /// For `@Test(arguments:)`. A missing or broken file yields no vectors here; the separate
    /// `vectorFileLoads` test then fails loudly, so a load error can never pass silently.
    static var vectorsOrEmpty: [PolicyVector] { (try? load().vectors) ?? [] }
}
