import UIKit
import XCTest
@testable import Link

@MainActor
final class SnapshotCoverTests: XCTestCase {
    func testCoverHidesPresentedContentAndLeavesItIntactOnReturn() throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIViewController()
        window.isHidden = false
        defer { window.isHidden = true }
        SnapshotCover.update(window, active: false)
        let cover = try XCTUnwrap(window.subviews.last as? SnapshotCover)
        XCTAssertTrue(cover.isOpaque)
        XCTAssertEqual(cover.backgroundColor, .systemBackground)
        XCTAssertEqual(cover.frame, window.bounds)
        // Another presentation finished while the scene was leaving the foreground.
        let sheet = UIView(frame: window.bounds)
        window.addSubview(sheet)
        SnapshotCover.update(window, active: false)
        XCTAssertTrue(window.subviews.last === cover)
        SnapshotCover.update(window, active: true)
        XCTAssertNil(cover.superview)
        XCTAssertTrue(window.subviews.last === sheet)
    }
}
