import Foundation
import Testing
@testable import WrapperCore

@Suite("File name sanitising (SPEC section 7.2)")
struct FileNameSanitizerTests {
    @Test(arguments: [
        ("board.png", "board.png"),
        ("My board.tldr", "My board.tldr"),
        ("../../etc/passwd", "-..-etc-passwd"),
        ("a/b\\c:d.svg", "a-b-c-d.svg"),
        (".hidden.png", "hidden.png"),
        ("...", FileNameSanitizer.fallbackName),
        ("", FileNameSanitizer.fallbackName),
        ("   ", FileNameSanitizer.fallbackName),
        ("line\nbreak\u{0}.png", "linebreak.png"),
        ("evil\u{202E}gnp.exe", "evilgnp.exe"),
        ("  spaced.png  ", "spaced.png"),
        ("trailing.", "trailing"),
    ])
    func sanitises(input: String, expected: String) {
        #expect(FileNameSanitizer.sanitize(input) == expected)
    }

    @Test func nilFallsBack() {
        #expect(FileNameSanitizer.sanitize(nil) == FileNameSanitizer.fallbackName)
    }

    @Test func longNamesAreCutAndKeepTheirExtension() {
        let long = String(repeating: "a", count: 500) + ".png"
        let result = FileNameSanitizer.sanitize(long)
        #expect(result.utf8.count <= FileNameSanitizer.maxUTF8Bytes)
        #expect(result.hasSuffix(".png"))
        #expect(result.hasPrefix("aaaa"))
    }

    @Test func multiByteNamesAreCutOnCharacterBoundaries() {
        let long = String(repeating: "图", count: 300) + ".svg"
        let result = FileNameSanitizer.sanitize(long)
        #expect(result.utf8.count <= FileNameSanitizer.maxUTF8Bytes)
        #expect(result.hasSuffix(".svg"))
        #expect(result.dropLast(4).allSatisfy { $0 == "图" })
    }

    @Test func overlongExtensionIsNotPreserved() {
        let long = String(repeating: "b", count: 300) + "." + String(repeating: "x", count: 40)
        let result = FileNameSanitizer.sanitize(long)
        #expect(result.utf8.count <= FileNameSanitizer.maxUTF8Bytes)
        #expect(!result.isEmpty)
    }

    /// Review finding: a dot followed by a combining mark is one character, but the name would
    /// still start with a dot and be hidden.
    @Test func leadingDotWithCombiningMarkIsStripped() {
        let result = FileNameSanitizer.sanitize(".\u{0301}hidden.png")
        #expect(result.unicodeScalars.first != ".")
        #expect(result.hasSuffix("hidden.png"))
    }

    /// Review finding: an extension that is one character but many bytes must not push the name
    /// past the byte limit.
    @Test func extensionWithManyCombiningMarksStaysWithinTheByteLimit() {
        let heavy = "e" + String(repeating: "\u{0301}", count: 200) // 1 character, 401 bytes
        let result = FileNameSanitizer.sanitize("board." + heavy)
        #expect(result.utf8.count <= FileNameSanitizer.maxUTF8Bytes)
        #expect(!result.isEmpty)
    }
}

@Suite("Download helpers")
struct DownloadRulesTests {
    @Test(arguments: [
        ("attachment", true),
        ("attachment; filename=\"a.png\"", true),
        ("  Attachment ;filename=a.png", true),
        ("inline", false),
        ("inline; filename=attachment.png", false),
        ("", false),
    ])
    func contentDisposition(header: String, expected: Bool) {
        #expect(DownloadRules.isAttachment(contentDisposition: header) == expected)
    }

    @Test func fileSizeBoundary() {
        let limit = DownloadRules.maxFileBytes
        #expect(!DownloadRules.permitsFileSize(-1))
        #expect(DownloadRules.permitsFileSize(limit - 1))
        #expect(DownloadRules.permitsFileSize(limit))
        #expect(!DownloadRules.permitsFileSize(limit + 1))
    }

    @Test(arguments: [
        ("data:text/plain?x; base64,AAAA", false),
        ("data:text/plain;base64,AAAA", true),
        ("data:/bad;base64,AAAA", false),
        ("data:,%41%41%41", true),
        ("data:,A?AA", false),
        ("data:;base64,AAAAAA==", false),
    ])
    func inlineExportBoundary(raw: String, allowed: Bool) throws {
        let url = try #require(URL(string: raw))
        #expect(DownloadRules.permitsDataExport(url, limit: 4) == allowed)
    }

    @Test func wrappedBase64AtProductionBoundary() throws {
        // 100 MiB minus one is divisible by three and needs no padding. Add one
        // or two bytes in the final quantum to reach the limit or exceed it.
        let digits = (Int(DownloadRules.maxFileBytes) - 1) / 3 * 4
        let line = String(repeating: "A", count: 76) + "%0D%0A"
        let wrapped = String(repeating: line, count: digits / 76) + String(repeating: "A", count: digits % 76)
        for (tail, allowed) in [("", true), ("AA%3D%3D", false), ("AAA=", false)] {
            let url = try #require(URL(string: "data:;base64," + wrapped + tail, encodingInvalidCharacters: false))
            #expect(DownloadRules.permitsDataExport(url) == allowed)
        }
    }

    @Test func productionDataExportBoundary() throws {
        let limit = Int(DownloadRules.maxFileBytes)
        let payload = String(repeating: "A", count: limit - 1)
        for (suffix, allowed) in [("", true), ("A", false), ("AA", false)] {
            let url = try #require(URL(string: "data:," + payload + suffix, encodingInvalidCharacters: false))
            #expect(DownloadRules.permitsDataExport(url) == allowed)
        }
    }

    @Test func missingHeaderIsNotAttachment() {
        #expect(!DownloadRules.isAttachment(contentDisposition: nil))
    }
}
