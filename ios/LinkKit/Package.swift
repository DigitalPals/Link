// swift-tools-version:6.0
// LinkKit: everything in the iPhone app that doesn't need iOS. Wire types of the call
// service, the number, enrollment, push and recents rules, the API client over a transport
// protocol, the call engine and the app model. It builds and tests on macOS, iOS and Linux
// (CI runs `swift test` in the official Swift image), so the rules are checked without Xcode.
import PackageDescription

let package = Package(
    name: "LinkKit",
    platforms: [.iOS(.v17), .macOS(.v14)],
    products: [
        .library(name: "LinkKit", targets: ["LinkKit"]),
    ],
    targets: [
        .target(name: "LinkKit"),
        .testTarget(name: "LinkKitTests", dependencies: ["LinkKit"]),
    ]
)
