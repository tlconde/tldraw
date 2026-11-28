import Foundation

/// Small, pure helpers for the export path (SPEC.md section 7.2).
public enum DownloadRules {
    public static let maxFileBytes: Int64 = 100 * 1024 * 1024

    public static func permitsFileSize(_ size: Int64) -> Bool {
        (0...maxFileBytes).contains(size)
    }

    /// Bound the decoded size of a serialized data URL before starting WKDownload.
    /// Only discount base64 for an unambiguous marker. Other encodings use an upper bound.
    public static func permitsDataExport(_ url: URL, limit: Int64 = maxFileBytes) -> Bool {
        guard url.scheme?.lowercased() == "data" else { return true }
        var serialized = url.absoluteString
        return serialized.withUTF8 { bytes in
            guard let comma = bytes.dropFirst(5).prefix(1024).firstIndex(of: 44) else { return false }
            let header = bytes[5..<comma]
            guard header.first != 47, !header.contains(63), !header.contains(35) else { return false }
            let base64 = String(decoding: header.suffix(7), as: UTF8.self).lowercased() == ";base64"
            let body = bytes[(comma + 1)...]
            if body.count < limit { return true }
            // Skip long runs of ordinary bytes in native code, including in debug builds.
            let start = bytes.baseAddress!.advanced(by: body.startIndex)
            let fragment = memchr(start, 35, body.count)?.assumingMemoryBound(to: UInt8.self)
            let bodyLength = fragment.map { start.distance(to: $0) } ?? body.count
            let payload = body.prefix(bodyLength)
            var length = Int64(payload.count)
            var padding = 0
            if base64 {
                // Fetch percent-decodes first, then ignores ASCII whitespace in forgiving base64.
                for byte: UInt8 in [9, 10, 12, 13, 32] {
                    length -= Int64(occurrences(of: byte, in: start, count: payload.count))
                }
                padding = occurrences(of: 61, in: start, count: payload.count)
            }

            // Jump over ordinary base64 runs between percent escapes, even in debug builds.
            var offset = 0
            while offset < payload.count,
                  let escape = memchr(start + offset, 37, payload.count - offset) {
                offset = start.distance(to: escape.assumingMemoryBound(to: UInt8.self)) + 1
                guard offset + 1 < payload.count,
                      let high = hexValue(start[offset]), let low = hexValue(start[offset + 1])
                else { continue }
                let decoded = high * 16 + low
                length -= 2
                if base64 {
                    switch decoded {
                    case 9, 10, 12, 13, 32: length -= 1
                    case 61: padding += 1
                    default: break
                    }
                }
                offset += 2
            }
            if base64 {
                length = (length - Int64(min(2, padding))) * 3 / 4
            }
            return length < limit
        }
    }

    private static func occurrences(of byte: UInt8, in start: UnsafePointer<UInt8>, count: Int) -> Int {
        var matches = 0
        var offset = 0
        while offset < count, let found = memchr(start + offset, Int32(byte), count - offset) {
            matches += 1
            offset = start.distance(to: found.assumingMemoryBound(to: UInt8.self)) + 1
        }
        return matches
    }

    private static func hexValue(_ byte: UInt8) -> UInt8? {
        switch byte {
        case 48...57: byte - 48
        case 65...70: byte - 65 + 10
        case 97...102: byte - 97 + 10
        default: nil
        }
    }

    /// True when a `Content-Disposition` header asks the browser to save rather than show.
    public static func isAttachment(contentDisposition header: String?) -> Bool {
        guard let header else { return false }
        let type = header.split(separator: ";", maxSplits: 1, omittingEmptySubsequences: false).first ?? ""
        return type.trimmingCharacters(in: .whitespaces).lowercased() == "attachment"
    }
}
