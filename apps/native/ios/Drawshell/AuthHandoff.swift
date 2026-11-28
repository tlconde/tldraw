import AuthenticationServices
import UIKit

/// Hands Google sign-in to the system browser (SPEC.md section 6.2).
///
/// The session is non-ephemeral so an existing Safari Google session can be reused. tldraw.com
/// never redirects to `tldrawhome-auth`, so in practice the captain closes the sheet herself.
/// Whatever the outcome (callback, cancel, error) `onEnd` runs once. The callback URL and error
/// are deliberately ignored: no cookies are read, no tokens are injected, nothing is intercepted.
@MainActor
final class AuthHandoff: NSObject {
    static let callbackScheme = "tldrawhome-auth"

    private let anchorProvider: () -> UIWindow?
    private var session: ASWebAuthenticationSession?
    private var onEnd: (() -> Void)?

    init(anchorProvider: @escaping () -> UIWindow?) {
        self.anchorProvider = anchorProvider
    }

    /// Starts a session unless one is already open. `onEnd` runs when it ends for any reason.
    func start(url: URL, onEnd: @escaping () -> Void) {
        guard session == nil else { return }

        let completion: ASWebAuthenticationSession.CompletionHandler = { [weak self] _, _ in
            Task { @MainActor in self?.sessionEnded() }
        }
        let session: ASWebAuthenticationSession
        if #available(iOS 17.4, *) {
            session = ASWebAuthenticationSession(
                url: url,
                callback: .customScheme(Self.callbackScheme),
                completionHandler: completion
            )
        } else {
            session = ASWebAuthenticationSession(
                url: url,
                callbackURLScheme: Self.callbackScheme,
                completionHandler: completion
            )
        }
        session.prefersEphemeralWebBrowserSession = false
        session.presentationContextProvider = self

        self.session = session
        self.onEnd = onEnd
        if !session.start() {
            sessionEnded()
        }
    }

    private func sessionEnded() {
        guard session != nil else { return }
        session = nil
        let onEnd = self.onEnd
        self.onEnd = nil
        onEnd?()
    }
}

extension AuthHandoff: ASWebAuthenticationPresentationContextProviding {
    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        anchorProvider() ?? ASPresentationAnchor()
    }
}
