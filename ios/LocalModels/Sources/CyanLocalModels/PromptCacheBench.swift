import Foundation

/// On-device measurement of the system-prompt cache (`-cacheBench` launch argument, IosPromptCacheBench in Kotlin):
/// time to the first token of a fresh conversation versus a clone of a conversation primed with the system turn
/// (only when the runtime offers `prefillPrefaceOnInit`), for a text question and a recorded one. Greedy sampling, so
/// a fresh and a cached answer must start with the same words. One line per measurement, for the app's log.
public enum PromptCacheBench {
    public static func run(
        modelPath: String,
        useGpu: Bool,
        visionGpu: Bool = false,
        imagePaths: [String] = [],
        contextTokens: Int,
        cacheDir: String,
        systemPrompt: String,
        question: String,
        audioPath: String?,
        repeats: Int
    ) async -> String {
        "this build has no on-device models"
    }
}
