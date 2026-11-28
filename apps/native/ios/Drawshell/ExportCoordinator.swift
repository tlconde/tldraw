import UIKit
import WebKit
import WrapperCore

/// Export path of SPEC.md section 7.2: `WKDownload` writes to a temporary file, the system
/// "Save to Files" picker copies it where the captain chooses, then the temporary file is deleted.
///
/// Several exports in a row are queued so only one picker is on screen at a time.
@MainActor
final class ExportCoordinator: NSObject {
    /// Every export gets its own folder in here, so names never collide.
    static let exportsRoot = FileManager.default.temporaryDirectory
        .appendingPathComponent("Exports", isDirectory: true)

    private weak var presenter: UIViewController?
    private let notify: (String) -> Void

    private var destinations: [ObjectIdentifier: URL] = [:]
    private var progressObservers: [ObjectIdentifier: NSKeyValueObservation] = [:]
    private var waitingForPicker: [URL] = []
    private var activeExport: (picker: UIDocumentPickerViewController, file: URL)?
    private var retryScheduled = false
    private var retriesLeft = 0

    /// How often a waiting file re-checks the screen before it stops and waits for the next
    /// trigger (another export finishing, a picker closing, or the scene becoming active).
    private static let maxRetries = 25

    init(presenter: UIViewController, notify: @escaping (String) -> Void) {
        self.presenter = presenter
        self.notify = notify
        super.init()
        NotificationCenter.default.addObserver(
            self, selector: #selector(sceneDidActivate), name: UIScene.didActivateNotification, object: nil
        )
    }

    /// Coming back to the foreground: drop a picker that went away without telling its delegate,
    /// then show whatever is still waiting.
    @objc private func sceneDidActivate() {
        if let active = activeExport, active.picker.presentingViewController == nil, !active.picker.isBeingPresented {
            activeExport = nil
            Self.removeExportFolder(containing: active.file)
        }
        kickQueue()
    }

    /// Called when something that was covering the screen (a JavaScript dialog) has gone away.
    func resumeQueue() {
        kickQueue()
    }

    private func kickQueue() {
        retriesLeft = Self.maxRetries
        presentNextIfIdle()
    }

    static func removeLeftoverExports() {
        try? FileManager.default.removeItem(at: exportsRoot)
    }

    func track(_ download: WKDownload) {
        download.delegate = self
    }

    // MARK: - Picker queue

    private func presentNextIfIdle() {
        guard activeExport == nil, let file = waitingForPicker.first, let presenter else { return }
        // The picker's delegate callbacks arrive before its sheet has finished going away, and
        // UIKit drops a presentation made during that transition. Wait until the screen is free.
        guard presenter.view.window != nil, presenter.presentedViewController == nil,
              !presenter.isBeingPresented, !presenter.isBeingDismissed
        else {
            retrySoon()
            return
        }
        let picker = UIDocumentPickerViewController(forExporting: [file], asCopy: true)
        picker.delegate = self
        picker.shouldShowFileExtensions = true

        // iPad: the picker is a sheet, but anchor any popover presentation to the centre of the
        // screen with no arrow rather than leaving it without a source.
        if let popover = picker.popoverPresentationController {
            popover.sourceView = presenter.view
            popover.sourceRect = CGRect(x: presenter.view.bounds.midX, y: presenter.view.bounds.midY, width: 0, height: 0)
            popover.permittedArrowDirections = []
        }

        presenter.present(picker, animated: true)
        // UIKit sets this synchronously when it accepts a presentation. If it did not, the file
        // stays at the head of the queue and is offered again.
        guard presenter.presentedViewController === picker else {
            retrySoon()
            return
        }
        waitingForPicker.removeFirst()
        activeExport = (picker, file)
    }

    /// Checks again shortly, a bounded number of times.
    private func retrySoon() {
        guard !retryScheduled, retriesLeft > 0 else { return }
        retriesLeft -= 1
        retryScheduled = true
        Task { @MainActor [weak self] in
            try? await Task.sleep(for: .milliseconds(400))
            guard let self else { return }
            self.retryScheduled = false
            self.presentNextIfIdle()
        }
    }

    private func finishActiveExport(_ picker: UIDocumentPickerViewController) {
        guard let active = activeExport, active.picker === picker else { return }
        activeExport = nil
        Self.removeExportFolder(containing: active.file)
        kickQueue()
    }

    private static func removeExportFolder(containing file: URL) {
        try? FileManager.default.removeItem(at: file.deletingLastPathComponent())
    }
}

// MARK: - WKDownloadDelegate

extension ExportCoordinator: WKDownloadDelegate {
    func download(
        _ download: WKDownload,
        decideDestinationUsing response: URLResponse,
        suggestedFilename: String
    ) async -> URL? {
        // The final URL, after any redirect, must still be one the app may export from.
        guard NavigationPolicy.isExportable(response.url) else { return nil }
        if response.expectedContentLength > DownloadRules.maxFileBytes {
            notify("Files larger than 100 MiB cannot be exported.")
            return nil
        }
        let folder = Self.exportsRoot.appendingPathComponent(UUID().uuidString, isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        } catch {
            notify("The export could not be saved.")
            return nil
        }
        let file = folder.appendingPathComponent(FileNameSanitizer.sanitize(suggestedFilename), isDirectory: false)
        let id = ObjectIdentifier(download)
        destinations[id] = file
        progressObservers[id] = download.progress.observe(\.completedUnitCount, options: [.new]) { [weak self, weak download] _, change in
            guard let bytes = change.newValue, bytes > DownloadRules.maxFileBytes else { return }
            Task { @MainActor in
                guard let self, let download, let file = self.destinations.removeValue(forKey: id) else { return }
                self.progressObservers.removeValue(forKey: id)
                await download.cancel()
                Self.removeExportFolder(containing: file)
                self.notify("Files larger than 100 MiB cannot be exported.")
            }
        }
        return file
    }

    func download(
        _ download: WKDownload,
        decidedPolicyForHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest
    ) async -> WKDownload.RedirectPolicy {
        // A download never follows a redirect off the export allow-list (SPEC 7.2).
        guard let url = request.url, NavigationPolicy.isExportable(url), DownloadRules.permitsDataExport(url) else { return .cancel }
        return .allow
    }

    func downloadDidFinish(_ download: WKDownload) {
        progressObservers.removeValue(forKey: ObjectIdentifier(download))
        guard let file = destinations.removeValue(forKey: ObjectIdentifier(download)) else { return }
        // Content-Length can be absent or refer to compressed bytes.
        guard let size = try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              DownloadRules.permitsFileSize(Int64(size)) else {
            Self.removeExportFolder(containing: file)
            notify("The exported file could not be verified within the 100 MiB limit.")
            return
        }
        waitingForPicker.append(file)
        kickQueue()
    }

    func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        progressObservers.removeValue(forKey: ObjectIdentifier(download))
        if let file = destinations.removeValue(forKey: ObjectIdentifier(download)) {
            Self.removeExportFolder(containing: file)
        }
        notify("The export could not be saved.")
    }
}

// MARK: - UIDocumentPickerDelegate

extension ExportCoordinator: UIDocumentPickerDelegate {
    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        finishActiveExport(controller)
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        finishActiveExport(controller)
    }
}
