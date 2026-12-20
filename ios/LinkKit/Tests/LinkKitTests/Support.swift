import Foundation
import XCTest
@testable import LinkKit

/// Files from the repository: the call service's fixtures and test vectors, shared by
/// the Go tests, the Android app and these tests. Found by walking up from this file,
/// so the tests run the same in a checkout, on the Mac's copy and in CI.
enum Repo {
    static let root: URL = {
        var dir = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        while dir.path != "/" {
            if FileManager.default.fileExists(atPath: dir.appendingPathComponent("server/callsvc/api/fixtures").path) { return dir }
            dir.deleteLastPathComponent()
        }
        fatalError("server/callsvc/api/fixtures not found above \(#filePath)")
    }()

    static func data(_ path: String) throws -> Data {
        try Data(contentsOf: root.appendingPathComponent(path))
    }

    static func fixture(_ name: String) throws -> Data {
        try data("server/callsvc/api/fixtures/\(name)")
    }

    static func fixtureNames() throws -> [String] {
        try FileManager.default.contentsOfDirectory(atPath: root.appendingPathComponent("server/callsvc/api/fixtures").path)
            .filter { $0.hasSuffix(".json") }
            .sorted()
    }
}

func date(_ text: String) -> Date {
    guard let d = Timestamp.parse(text) else { fatalError("bad timestamp \(text)") }
    return d
}

/// JSON compared as values (key order and whitespace don't matter).
func assertSameJSON(_ a: Data, _ b: Data, _ message: String = "", file: StaticString = #filePath, line: UInt = #line) throws {
    let x = try JSONSerialization.jsonObject(with: a) as? NSDictionary
    let y = try JSONSerialization.jsonObject(with: b) as? NSDictionary
    XCTAssertNotNil(x, message, file: file, line: line)
    XCTAssertEqual(x, y, message, file: file, line: line)
}
