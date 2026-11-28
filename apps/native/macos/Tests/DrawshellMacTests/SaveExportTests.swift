import Foundation
import Testing
@testable import DrawshellMac

struct SaveExportTests {
    private func inDirectory(_ body: (URL) throws -> Void) throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent(".build/save-test-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: root) }
        try body(root)
    }

    @Test func createsAndReplaces() throws {
        try inDirectory { root in
            let source = root.appendingPathComponent("download")
            let target = root.appendingPathComponent("board")
            for contents in ["first export", "replacement"] {
                try Data(contents.utf8).write(to: source)
                try saveExport(source, to: target)
                #expect(try Data(contentsOf: target) == Data(contents.utf8))
            }
        }
    }

    @Test func copyFailurePreservesOriginal() throws {
        try inDirectory { root in
            let target = root.appendingPathComponent("board")
            let original = Data("original board".utf8)
            try original.write(to: target)
            #expect(throws: (any Error).self) {
                try saveExport(root.appendingPathComponent("missing-download"), to: target)
            }
            #expect(try Data(contentsOf: target) == original)
            #expect(try FileManager.default.contentsOfDirectory(atPath: root.path) == ["board"])
        }
    }

    @Test func commitFailurePreservesDestinationDirectory() throws {
        try inDirectory { root in
            let target = root.appendingPathComponent("board")
            try FileManager.default.createDirectory(at: target, withIntermediateDirectories: false)
            let child = target.appendingPathComponent("existing")
            try Data([1]).write(to: child)
            let source = root.appendingPathComponent("download")
            try Data([2]).write(to: source)
            #expect(throws: (any Error).self) { try saveExport(source, to: target) }
            #expect(try Data(contentsOf: child) == Data([1]))
            #expect(try FileManager.default.contentsOfDirectory(atPath: root.path).sorted() == ["board", "download"])
        }
    }
}
