// swift-tools-version: 5.9
// This build answers through the user's own server and leaves out the on-device LLM runtimes (llama.cpp, LiteRT-LM), which
// take hours to compile. Only the interface the app is written against is kept; loading a model says it is not available.
import PackageDescription

let package = Package(
    name: "CyanLocalModels",
    platforms: [.iOS("16.4")],
    products: [
        .library(name: "CyanLocalModels", targets: ["CyanLocalModels"]),
    ],
    targets: [
        .target(
            name: "CyanLocalModels",
            exclude: ["GoogleGpuWarmup.swift", "LiteRtTextModel.swift", "LlamaTextModel.swift"]
        ),
    ]
)
