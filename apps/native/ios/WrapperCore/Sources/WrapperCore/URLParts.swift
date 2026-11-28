import Foundation

/// The few parts of a URL that the navigation policy needs, parsed by hand.
///
/// The parser is deliberately small and strict so it gives the same answer on every OS version
/// (Foundation's `URL(string:)` changed behaviour between iOS 17 and iOS 18). In the app the input
/// is `URL.absoluteString` from WebKit, which is already normalised.
struct URLParts: Equatable {
    /// Lower-cased scheme, without the colon.
    let scheme: String
    /// True when the scheme is followed by `//` (the URL has an authority).
    let isHierarchical: Bool
    /// Lower-cased, percent-decoded host with userinfo and port removed. Nil for opaque URLs.
    let host: String?
    /// Explicit port, if one was given. Nil when absent or empty.
    let port: Int?
    /// Everything after `scheme:`.
    let rest: Substring

    /// Returns nil for anything the policy must treat as unparseable.
    init?(_ string: String) {
        guard !string.isEmpty, let colon = string.firstIndex(of: ":") else { return nil }

        let rawScheme = string[string.startIndex..<colon]
        guard let first = rawScheme.first, first.isASCII, first.isLetter,
              rawScheme.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "+" || $0 == "-" || $0 == ".") })
        else { return nil }

        scheme = rawScheme.lowercased()
        rest = string[string.index(after: colon)...]
        isHierarchical = rest.hasPrefix("//")

        guard isHierarchical else {
            host = nil
            port = nil
            return
        }

        // Authority ends at the first path, query, or fragment delimiter. A backslash counts as a
        // path delimiter because browsers treat it as one for http(s), so it must never be read as
        // part of the host.
        let afterSlashes = rest.dropFirst(2)
        let authorityEnd = afterSlashes.firstIndex(where: { "/?#\\".contains($0) }) ?? afterSlashes.endIndex
        let authority = afterSlashes[afterSlashes.startIndex..<authorityEnd]

        if authority.contains(where: { $0.isWhitespace || ($0.asciiValue.map { $0 < 0x20 || $0 == 0x7F } ?? false) }) {
            return nil
        }

        // Userinfo is never the host: drop everything up to the last "@".
        let hostAndPort = authority.lastIndex(of: "@").map { authority[authority.index(after: $0)...] } ?? authority

        var hostPart: Substring
        var portPart: Substring?
        if hostAndPort.hasPrefix("[") {
            guard let close = hostAndPort.firstIndex(of: "]") else { return nil }
            hostPart = hostAndPort[hostAndPort.startIndex...close]
            let after = hostAndPort[hostAndPort.index(after: close)...]
            if !after.isEmpty {
                guard after.hasPrefix(":") else { return nil }
                portPart = after.dropFirst()
            }
        } else if let portColon = hostAndPort.firstIndex(of: ":") {
            hostPart = hostAndPort[hostAndPort.startIndex..<portColon]
            portPart = hostAndPort[hostAndPort.index(after: portColon)...]
        } else {
            hostPart = hostAndPort
        }

        if let portPart, !portPart.isEmpty {
            guard portPart.allSatisfy({ $0.isASCII && $0.isNumber }), portPart.count <= 5,
                  let value = Int(portPart), value <= 65535
            else { return nil }
            port = value
        } else {
            port = nil
        }

        guard let decoded = URLParts.percentDecode(hostPart) else { return nil }
        // A host that only looks clean while percent-encoded is not a host. After decoding, an
        // IPv6 literal may hold hex digits, colons and dots; any other host may not hold a
        // delimiter, a control character, or a space.
        if hostPart.hasPrefix("[") {
            // An IPv6 literal: the brackets must be written literally (never produced by
            // decoding), nothing inside may be percent-encoded, and the inside must be an address.
            guard !hostPart.contains("%"), hostPart.hasSuffix("]"),
                  URLParts.isIPv6Address(String(hostPart.dropFirst().dropLast()))
            else { return nil }
        } else if decoded.unicodeScalars.contains(where: URLParts.isForbiddenInHost) {
            return nil
        }
        host = decoded.lowercased()
    }

    private static func isIPv6Address(_ text: String) -> Bool {
        guard !text.isEmpty, text.allSatisfy({ $0.isASCII && ($0.isHexDigit || $0 == ":" || $0 == ".") }) else {
            return false
        }
        var address = in6_addr()
        return inet_pton(AF_INET6, text, &address) == 1
    }

    /// Forbidden host code points of the URL Standard, plus every control and whitespace scalar.
    private static func isForbiddenInHost(_ scalar: Unicode.Scalar) -> Bool {
        if scalar.value < 0x20 || scalar.value == 0x7F || scalar.properties.isWhitespace { return true }
        return "#/:<>?@[\\]^|%".unicodeScalars.contains(scalar)
    }

    /// Host with at most one trailing dot removed (SPEC section 5: "ignores one trailing dot").
    var hostWithoutTrailingDot: String? {
        guard let host else { return nil }
        return host.hasSuffix(".") ? String(host.dropLast()) : host
    }

    private static func percentDecode(_ value: Substring) -> String? {
        guard value.contains("%") else { return String(value) }
        var bytes: [UInt8] = []
        var index = value.utf8.startIndex
        let utf8 = value.utf8
        while index != utf8.endIndex {
            let byte = utf8[index]
            if byte == UInt8(ascii: "%") {
                let hi = utf8.index(after: index)
                guard hi != utf8.endIndex else { return nil }
                let lo = utf8.index(after: hi)
                guard lo != utf8.endIndex,
                      let h = hexValue(utf8[hi]), let l = hexValue(utf8[lo])
                else { return nil }
                bytes.append(h << 4 | l)
                index = utf8.index(after: lo)
            } else {
                bytes.append(byte)
                index = utf8.index(after: index)
            }
        }
        return String(bytes: bytes, encoding: .utf8)
    }

    private static func hexValue(_ byte: UInt8) -> UInt8? {
        switch byte {
        case UInt8(ascii: "0")...UInt8(ascii: "9"): byte - UInt8(ascii: "0")
        case UInt8(ascii: "a")...UInt8(ascii: "f"): byte - UInt8(ascii: "a") + 10
        case UInt8(ascii: "A")...UInt8(ascii: "F"): byte - UInt8(ascii: "A") + 10
        default: nil
        }
    }
}
