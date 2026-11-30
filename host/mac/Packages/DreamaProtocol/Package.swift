// swift-tools-version: 5.10
import PackageDescription

// Dreama Host wire protocol (docs/specs/dreama-host-protocol.md).
//
// DreamaProtocol: pure logic (framing, codecs, media crypto, reassembly, pacing, bitrate, clock sync,
//                 pairing). Foundation + CryptoKit + Security (random bytes) only; no sockets.
// DreamaNet:      TLS control server, UDP media endpoint, persistent identities, trust stores, the
//                 DreamaServer facade and the DreamaClient reference headset. System frameworks only.
let package = Package(
    name: "DreamaProtocol",
    platforms: [
        .macOS(.v13)
    ],
    products: [
        .library(name: "DreamaProtocol", targets: ["DreamaProtocol"]),
        .library(name: "DreamaNet", targets: ["DreamaNet"])
    ],
    targets: [
        .target(
            name: "DreamaProtocol",
            path: "Sources/DreamaProtocol"
        ),
        .target(
            name: "DreamaNet",
            dependencies: ["DreamaProtocol"],
            path: "Sources/DreamaNet",
            linkerSettings: [
                .linkedFramework("Network"),
                .linkedFramework("Security")
            ]
        ),
        .testTarget(
            name: "DreamaProtocolTests",
            dependencies: ["DreamaProtocol"],
            path: "Tests/DreamaProtocolTests"
        ),
        .testTarget(
            name: "DreamaNetTests",
            dependencies: ["DreamaNet", "DreamaProtocol"],
            path: "Tests/DreamaNetTests"
        )
    ]
)
