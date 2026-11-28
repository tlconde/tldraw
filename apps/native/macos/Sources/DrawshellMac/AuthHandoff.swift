import AppKit
import AuthenticationServices

/// Hands Google sign-in to the system browser on macOS (SPEC.md section 6.2).
/// Non-ephemeral so an existing Safari Google session can be reused; ignores callback URL/errors.
@MainActor
final class AuthHandoff: NSObject {
    static let callbackScheme = "tldrawhome-auth"

    private let anchorProvider: () -> NSWindow?
    private var session: ASWebAuthenticationSession?
    private var onEnd: (() -> Void)?

    init(anchorProvider: @escaping () -> NSWindow?) {
        self.anchorProvider = anchorProvider
    }

    func start(url: URL, onEnd: @escaping () -> Void) {
        guard session == nil else { return }

        let completion: ASWebAuthenticationSession.CompletionHandler = { [weak self] _, _ in
            Task { @MainActor in self?.sessionEnded() }
        }
        let session: ASWebAuthenticationSession
        if #available(macOS 14.4, *) {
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
