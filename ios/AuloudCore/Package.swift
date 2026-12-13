// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "AuloudCore",
    products: [.library(name: "AuloudCore", targets: ["AuloudCore"])],
    targets: [
        .target(name: "AuloudCore"),
        .testTarget(name: "AuloudCoreTests", dependencies: ["AuloudCore"])
    ]
)
