import Foundation
import Testing
import WebKit

@Suite("Browser file import limit")
struct ImportLimitTests {
    @Test @MainActor func fileSelectionDropAndPaste() async throws {
        let script = SharedVectors.repositoryRoot.appendingPathComponent("ios/Drawshell/PageScripts/import-limit.js")
        let view = WKWebView()
        let source = try String(contentsOf: script, encoding: .utf8)
        let androidNoticeURL = SharedVectors.repositoryRoot.appendingPathComponent("android/app/src/main/assets/import-notice.js")
        let androidNotice = try String(contentsOf: androidNoticeURL, encoding: .utf8)
        let result = try await view.callAsyncJavaScript("""
            if (!document.body) document.appendChild(document.createElement('html')).appendChild(document.createElement('body'));
            (\(source))(\(androidNotice));
            function checkNotice(expected) {
                const dialog = document.querySelector('dialog[open]');
                if (!expected) return dialog === null;
                if (!dialog || !dialog.matches(':modal') || dialog.textContent.indexOf('100 MiB') < 0) return false;
                dialog.querySelector('button').click();
                return !dialog.open;
            }
            const limit = 100 * 1024 * 1024;
            const large = new Blob([new Uint8Array(limit + 1)]);
            const results = [];
            for (const size of [limit - 1, limit, limit + 1]) {
                const dt = new DataTransfer();
                dt.items.add(new File([large.slice(0, size)], 'board.tldr'));
                for (const kind of ['drop', 'paste']) {
                    const event = new Event(kind, { bubbles: true, cancelable: true });
                    Object.defineProperty(event, kind === 'drop' ? 'dataTransfer' : 'clipboardData', { value: dt });
                    results.push(document.dispatchEvent(event) === (size <= limit));
                    results.push(checkNotice(size > limit));
                }
                const detached = document.createElement('input');
                detached.type = 'file';
                detached.files = dt.files;
                results.push(detached.files.length === (size > limit ? 0 : 1));
                results.push(checkNotice(size > limit));
            }
            return results;
            """, arguments: [:], in: nil, contentWorld: .page)
        #expect(result as? [Bool] == Array(repeating: true, count: 18))
    }
}
