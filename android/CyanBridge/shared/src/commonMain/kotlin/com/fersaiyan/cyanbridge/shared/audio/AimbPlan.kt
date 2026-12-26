package com.fersaiyan.cyanbridge.shared.audio

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What the user's own server says about AIMB glasses (`POST <base>/v1/glasses`), so that a button or a photo word can
 * change without a new build of the app. Everything left out keeps the app's own behaviour, and so does an empty plan.
 */
@Serializable
data class AimbPlan(
    /** Regular expressions, ignoring case: questions that take a photo, and questions that do not. */
    val photoWords: List<String> = emptyList(),
    val noPhotoWords: List<String> = emptyList(),
    /** The payload of the photo request, as hex. */
    val photoRequest: String = "0801",
    val leaveVoiceFirst: Boolean = true,
    val photoWaitMs: Long = 8_000L,
    /** Requests ("write" steps) that end a question, instead of leaving the AI voice mode. */
    val release: List<Step> = emptyList(),
    /** The first rule that fits a message replaces what the app does for it. No steps: nothing happens. */
    val rules: List<Rule> = emptyList(),
) {
    /** [message]: a regular expression on the whole message as lowercase hex. */
    @Serializable
    data class Rule(val message: String, val steps: List<Step> = emptyList())

    /**
     * [what]: "ask" (listen for a question), "question" ([text], with [photo] about a new photo), "say" ([text]), "stop",
     * "write" ([group], [type], [payload] as hex; only [mayWrite]), "query" (the same, and the server is told the answer),
     * "wait" ([ms]), "report" (the server answers with more steps).
     * "listen": the microphone opens again without a press; the requests in [open] are tried until it does, [ms] each.
     * "interpret": the same, but it stays open and the server is told every sentence, recognised in [lang], for up to [ms].
     * "files": the server is told which pictures are on the glasses and gets those it wants. "photo": it gets a new one.
     */
    @Serializable
    data class Step(
        val what: String,
        val text: String = "",
        val photo: Boolean = false,
        val group: Int = -1,
        val type: Int = -1,
        val payload: String = "",
        val ms: Long = 0L,
        val open: List<Step> = emptyList(),
        val lang: String = "",
    )

    /** What a server answers to a report; [want]: the names of the pictures it wants. */
    @Serializable
    data class Answer(val ask: Boolean = false, val steps: List<Step> = emptyList(), val want: List<String> = emptyList())

    /** True or false when a word list decides about [question]; null leaves it to the app. */
    fun wantsPhoto(question: String): Boolean? = when {
        noPhotoWords.any { fits(it, question) } -> false
        photoWords.any { fits(it, question) } -> true
        else -> null
    }

    /** The steps for a message, or null when no rule is about it. Sound and pictures are never looked at. */
    fun stepsFor(message: ByteArray): List<Step>? {
        if (rules.isEmpty() || message.size !in 12..256) return null
        if (message[4].toInt() == 3 && message[5].toInt() in listOf(1, 5)) return null
        val hex = message.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        return rules.firstOrNull { fits(it.message, hex) }?.steps
    }

    private fun fits(pattern: String, text: String) =
        pattern.isNotBlank() && runCatching { Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(text) }.getOrDefault(false)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Null when [text] is not a plan. */
        fun read(text: String): AimbPlan? = runCatching { json.decodeFromString(serializer(), text) }.getOrNull()

        fun readAnswer(text: String): Answer = runCatching { json.decodeFromString(Answer.serializer(), text) }.getOrDefault(Answer())

        /**
         * The requests a server may have written. Left out for good, because they cannot be undone from here: restart (1/3),
         * factory reset (1/5), forgetting the phone (1/6), deleting files, firmware and factory tests. Power off (1/4) is
         * allowed, but only as the maker's SDK sends it, without a payload: the user has to turn the glasses on again by hand.
         */
        fun mayWrite(group: Int, type: Int, size: Int = 0): Boolean = size <= 100 && when (group) {
            0 -> type in setOf(0, 1, 2, 6, 8, 9)
            1 -> (type == 4 && size == 0) || type in setOf(8, 10, 11, 12, 13, 14, 15, 16, 19, 20, 22) // 15 and 16: live video on and off
            3 -> type in setOf(0, 2, 3)
            else -> false
        }

        /** Null when [text] is not hex. */
        fun hex(text: String): ByteArray? =
            if (text.length % 2 != 0) null else runCatching { text.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull()
    }
}
