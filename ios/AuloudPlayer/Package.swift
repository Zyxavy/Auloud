// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "AuloudPlayer",
    platforms: [.iOS(.v16)],
    products: [.library(name: "AuloudPlayer", targets: ["AuloudPlayer"])],
    dependencies: [.package(path: "../AuloudCore")],
    targets: [.target(name: "AuloudPlayer", dependencies: ["AuloudCore"])],
    swiftLanguageModes: [.v5]
)
