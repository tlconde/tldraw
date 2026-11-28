import AppKit
import WebKit
import WrapperCore

/// Native macOS export coordinator: `WKDownload` streams to a temp folder, then `NSSavePanel`
/// lets the user choose where to save a copy and the temp folder is deleted afterwards.
@MainActor
final class ExportCoordinator: NSObject {
    static let exportsRoot = FileManager.default.temporaryDirectory
        .appendingPathComponent("tldraw-home-exports", isDirectory: true)

    private let windowProvider: () -> NSWindow?
    private let notify: (String) -> Void

    private var destinations: [ObjectIdentifier: URL] = [:]
    private var pendingFiles: [URL] = []
    private var isPresentingPanel = false

    init(windowProvider: @escaping () -> NSWindow?, notify: @escaping (String) -> Void) {
        self.windowProvider = windowProvider
        self.notify = notify
        super.init()
    }

    static func removeLeftoverExports() {
        try? FileManager.default.removeItem(at: exportsRoot)
    }

    func track(_ download: WKDownload) {
        download.delegate = self
    }

    private func presentNextIfIdle() {
        guard !isPresentingPanel, !pendingFiles.isEmpty else { return }
        let file = pendingFiles.removeFirst()
        isPresentingPanel = true

        let panel = NSSavePanel()
        panel.nameFieldStringValue = file.lastPathComponent
        panel.canCreateDirectories = true
        panel.isExtensionHidden = false

        let finish: (NSApplication.ModalResponse) -> Void = { [weak self] response in
            guard let self else { return }
            defer {
                Self.removeExportFolder(containing: file)
                self.isPresentingPanel = false
                self.presentNextIfIdle()
            }
            guard response == .OK, let target = panel.url else { return }
            do {
                try saveExport(file, to: target)
                self.notify("Saved \(target.lastPathComponent)")
            } catch {
                self.notify("The export could not be saved.")
            }
        }

        if let window = windowProvider() {
            panel.beginSheetModal(for: window, completionHandler: finish)
        } else {
            finish(panel.runModal())
        }
    }

    private static func removeExportFolder(containing file: URL) {
        try? FileManager.default.removeItem(at: file.deletingLastPathComponent())
    }
}

extension ExportCoordinator: WKDownloadDelegate {
    func download(
        _ download: WKDownload,
        decideDestinationUsing response: URLResponse,
        suggestedFilename: String
    ) async -> URL? {
        guard NavigationPolicy.isExportable(response.url) else { return nil }
        let folder = Self.exportsRoot.appendingPathComponent(UUID().uuidString, isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        } catch {
            notify("The export could not be saved.")
            return nil
        }
        let file = folder.appendingPathComponent(FileNameSanitizer.sanitize(suggestedFilename), isDirectory: false)
        destinations[ObjectIdentifier(download)] = file
        return file
    }

    func download(
        _ download: WKDownload,
        decidedPolicyForHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest
    ) async -> WKDownload.RedirectPolicy {
        NavigationPolicy.isExportable(request.url) ? .allow : .cancel
    }

    func downloadDidFinish(_ download: WKDownload) {
        guard let file = destinations.removeValue(forKey: ObjectIdentifier(download)) else { return }
        pendingFiles.append(file)
        presentNextIfIdle()
    }

    func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        if let file = destinations.removeValue(forKey: ObjectIdentifier(download)) {
            Self.removeExportFolder(containing: file)
        }
        notify("The export could not be saved.")
    }
}
