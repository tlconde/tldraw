import XCTest
import WrapperCore

final class WebContentRecoveryTests: XCTestCase {
    func testRepeatedExitOffersRetryAndLaterIndependentExitCanRestart() {
        var recovery = WebContentRecovery()
        XCTAssertTrue(recovery.shouldRestart(at: 100))
        XCTAssertFalse(recovery.shouldRestart(at: 101))
        XCTAssertFalse(recovery.shouldRestart(at: 159))
        XCTAssertTrue(recovery.shouldRestart(at: 160))
    }
}
