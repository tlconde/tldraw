/// Compile-time switches. See `ios/Local.example.xcconfig`.
enum BuildFlags {
    /// Web Inspector access to the web view (SPEC.md section 9). Off unless the app is built with
    /// `DRAWSHELL_WEB_INSPECTOR = YES`, which defines the `DRAWSHELL_INSPECTABLE` condition.
    /// A debug-signed app that is inspectable exposes the signed-in session to anyone with a cable.
    #if DRAWSHELL_INSPECTABLE
    static let webInspector = true
    #else
    static let webInspector = false
    #endif
}
