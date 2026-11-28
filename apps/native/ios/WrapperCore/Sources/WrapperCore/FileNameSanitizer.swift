/// Cleans a file name suggested by the page before it touches the file system (SPEC.md section 7.2).
///
/// - No path separators (`/`, `\`, `:`), no control or bidirectional-override characters.
/// - No leading dots or spaces, no trailing spaces or dots.
/// - At most `maxUTF8Bytes` bytes, cut on a character boundary, keeping a short extension.
/// - Falls back to `fallbackName` when nothing usable is left.
public enum FileNameSanitizer {
    public static let fallbackName = "tldraw-home export"
    public static let maxUTF8Bytes = 200
    /// Extensions longer than this many UTF-8 bytes are not preserved when the name is cut.
    /// Counted in bytes, not characters: one character can carry many combining marks.
    static let maxExtensionUTF8Bytes = 16

    public static func sanitize(_ raw: String?) -> String {
        var name = String((raw ?? "").unicodeScalars.map(replacement).joined())
        name = name.trimmingSpaces()
        name = name.strippingEdgeDotsAndSpaces()

        if name.utf8.count > maxUTF8Bytes {
            name = truncate(name)
        }

        return name.isEmpty ? fallbackName : name
    }

    // MARK: - Private

    private static func replacement(for scalar: Unicode.Scalar) -> String {
        switch scalar.value {
        case 0x2F, 0x5C, 0x3A: // / \ :
            return "-"
        case 0x00...0x1F, 0x7F...0x9F:
            return ""
        case 0x200E, 0x200F, 0x202A...0x202E, 0x2066...0x2069: // bidi marks and overrides
            return ""
        default:
            return String(scalar)
        }
    }

    private static func truncate(_ name: String) -> String {
        var stem = name
        var ext = ""
        if let dot = name.lastIndex(of: "."), dot != name.startIndex {
            let candidate = name[name.index(after: dot)...]
            if !candidate.isEmpty, candidate.utf8.count <= maxExtensionUTF8Bytes {
                ext = "." + candidate
                stem = String(name[..<dot])
            }
        }
        let budget = max(maxUTF8Bytes - ext.utf8.count, 1)
        var cut = ""
        for character in stem {
            if cut.utf8.count + String(character).utf8.count > budget { break }
            cut.append(character)
        }
        cut = cut.strippingEdgeDotsAndSpaces()
        return cut.isEmpty ? "" : cut + ext
    }
}

private extension String {
    /// Removes leading and trailing dots and spaces one scalar at a time. A dot followed by a
    /// combining mark is a single `Character` that is not equal to ".", yet the name would still
    /// begin with a dot byte and be hidden.
    func strippingEdgeDotsAndSpaces() -> String {
        var scalars = Substring.UnicodeScalarView(unicodeScalars)
        while let first = scalars.first, first == "." || first.properties.isWhitespace { scalars.removeFirst() }
        while let last = scalars.last, last == "." || last.properties.isWhitespace { scalars.removeLast() }
        return String(String.UnicodeScalarView(scalars))
    }

    func trimmingSpaces() -> String {
        var result = Substring(self)
        while let first = result.first, first.isWhitespace { result.removeFirst() }
        while let last = result.last, last.isWhitespace { result.removeLast() }
        return String(result)
    }
}
