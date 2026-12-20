// swift-tools-version:6.0
// LinkUI: the iPhone app's SwiftUI screens, bound to LinkKit's model. The screens take
// plain state and actions, so the tests render every one of them (light and dark) on a
// simulator without the telephony parts.
import PackageDescription

let package = Package(
    name: "LinkUI",
    platforms: [.iOS("27.0")],
    products: [
        .library(name: "LinkUI", targets: ["LinkUI"]),
    ],
    dependencies: [
        .package(path: "../LinkKit"),
    ],
    targets: [
        .target(name: "LinkUI", dependencies: ["LinkKit"]),
        .testTarget(name: "LinkUITests", dependencies: ["LinkUI", "LinkKit"]),
    ]
)
