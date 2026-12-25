package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.OpenAiCompatible
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.AVFAudio.AVAudioPlayer

/**
 * Speaks with the voice of the user's own server instead of the iPhone's, when the custom remote server's model is named
 * [MODEL]: `POST <base>/v1/say {"text": ...}` answers with an MP3. A piece the server cannot say is spoken by the iPhone.
 *
 * Every queued piece counts as one utterance of [IosChatPlatform], so waiting for the end of speech, the stall watchdog and
 * the release of the audio session work as they do for the synthesizer. Main thread only, like the rest of the speech code.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosServerVoice {
    private const val TAG = "IosServerVoice"
    private const val MODEL = "yuki"
    /** Short sentences are cues ("Ask."): they must not wait for the network, so only a kept one uses the server's voice. */
    private const val CUE_CHARS = 40
    private const val MAX_KEPT_CUES = 40
    private const val FETCH_TIMEOUT_MS = 25_000L
    /** After a failure the iPhone speaks at once for this long. */
    private const val REST_AFTER_FAILURE_MS = 60_000L
    private const val POLL_MS = 50L

    private class Piece(val text: String, val audio: Deferred<ByteArray?>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = PlatformHttpClient()
    private val pieces = ArrayDeque<Piece>()
    private val cues = mutableMapOf<String, ByteArray>()
    private var worker: Job? = null
    private var player: AVAudioPlayer? = null
    /** Pieces queued here whose end [IosChatPlatform] has not been told yet. */
    private var open = 0
    private var restUntil = 0L

    val isActive: Boolean
        get() = !IosProRouting.isActive && IosRemoteModelSettings.isActive &&
            IosRemoteModelSettings.model.equals(MODEL, ignoreCase = true)

    /** Takes [text] when the server's voice should say it; false leaves it to the synthesizer. */
    fun take(text: String, answer: Boolean): Boolean {
        if (!isActive) return false
        val kept = cues[text]
        val busy = open > 0 // Behind a piece that is still playing, whatever comes next has to wait its turn here.
        if (kept == null && !busy) {
            if (platformElapsedRealtimeMillis() < restUntil) return false
            if (!answer && text.length <= CUE_CHARS) {
                scope.launch { fetch(text)?.let { if (cues.size < MAX_KEPT_CUES) cues[text] = it } }
                return false
            }
        }
        open++
        pieces.addLast(Piece(text, scope.async { kept ?: fetch(text) }))
        if (worker?.isActive != true) worker = scope.launch { while (pieces.isNotEmpty()) say(pieces.removeFirst()) }
        return true
    }

    fun stop() {
        worker?.cancel()
        worker = null
        pieces.forEach { it.audio.cancel() }
        pieces.clear()
        player?.stop()
        player = null
        val unfinished = open
        open = 0
        repeat(unfinished) { IosChatPlatform.serverSpeechEnded() }
    }

    private suspend fun say(piece: Piece) {
        while (!piece.audio.isCompleted || IosChatPlatform.synthesizerSpeaking) {
            IosChatPlatform.speechProgress()
            delay(POLL_MS)
        }
        val audio = piece.audio.await()
        val sound = audio?.let { AVAudioPlayer(data = it.toNSData(), error = null) }
        if (sound == null || !sound.prepareToPlay() || !sound.play()) {
            PlatformLogger.w(TAG, "The iPhone says this one (${if (audio == null) "no sound from the server" else "the sound did not play"})")
            IosServerButton.report("voice", if (audio == null) "no sound from the server" else "did not play")
            open--
            IosChatPlatform.speakCounted(piece.text) // The synthesizer's delegate reports its end.
            delay(300)
            while (IosChatPlatform.synthesizerSpeaking) delay(POLL_MS)
            return
        }
        player = sound
        IosQuestionLatency.utteranceStarted(piece.text)
        IosServerButton.report("voice", "plays on ${IosChatPlatform.currentOutputName()} / ${IosBackgroundExecution.stateName}")
        while (sound.playing) {
            IosChatPlatform.speechProgress()
            delay(POLL_MS)
        }
        player = null
        open--
        IosChatPlatform.serverSpeechEnded()
    }

    private suspend fun fetch(text: String): ByteArray? {
        if (platformElapsedRealtimeMillis() < restUntil) return null
        val sound = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching { post(http, "say", buildJsonObject { put("text", text) }.toString()) }.getOrNull()
        }
        if (sound == null) {
            restUntil = platformElapsedRealtimeMillis() + REST_AFTER_FAILURE_MS
            PlatformLogger.w(TAG, "No sound from the server")
        }
        return sound
    }

    /** What the custom server answers to `POST <base>/v1/[path]`; null for a refusal or an empty answer. */
    suspend fun post(client: PlatformHttpClient, path: String, body: String): ByteArray? {
        val base = OpenAiCompatible.chatCompletionsUrl(IosRemoteModelSettings.baseUrl).removeSuffix("/chat/completions")
        val key = IosRemoteModelSettings.apiKey.trim()
        val headers = mutableMapOf("Content-Type" to "application/json; charset=utf-8")
        if (key.isNotEmpty()) headers["Authorization"] = "Bearer $key"
        val response = client.post("$base/$path", body, headers)
        if (!response.isSuccessful) PlatformLogger.w(TAG, "/$path: HTTP ${response.statusCode}")
        return response.takeIf { it.isSuccessful }?.bodyBytes?.takeIf { it.isNotEmpty() }
    }
}
