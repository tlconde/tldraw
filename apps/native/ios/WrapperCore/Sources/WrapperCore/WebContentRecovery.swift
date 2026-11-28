import Foundation

/// Limit automatic recovery to one restart per minute, even if the replacement
/// page briefly finishes loading before its content process exits again.
public struct WebContentRecovery {
    private var lastRestart: TimeInterval?
    public init() {}

    public mutating func shouldRestart(at uptime: TimeInterval) -> Bool {
        if let lastRestart, uptime - lastRestart < 60 { return false }
        lastRestart = uptime
        return true
    }
}
