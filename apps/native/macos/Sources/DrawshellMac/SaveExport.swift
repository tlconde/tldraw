import Darwin
import Foundation

/// Copy first, then commit the completed file with a single same-volume rename.
func saveExport(_ source: URL, to target: URL) throws {
    let manager = FileManager.default
    let staging = target.deletingLastPathComponent().appendingPathComponent(".drawshell-\(UUID().uuidString)")
    try manager.createDirectory(at: staging, withIntermediateDirectories: false, attributes: [.posixPermissions: 0o700])
    defer { try? manager.removeItem(at: staging) }
    let staged = staging.appendingPathComponent("export")
    try manager.copyItem(at: source, to: staged)
    try staged.withUnsafeFileSystemRepresentation { from in
        try target.withUnsafeFileSystemRepresentation { to in
            guard let from, let to else { throw CocoaError(.fileWriteInvalidFileName) }
            if rename(from, to) != 0 { throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno)) }
        }
    }
}
