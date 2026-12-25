package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.audio.AimbCamera
import com.fersaiyan.cyanbridge.shared.audio.AimbMicrophone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.Foundation.NSData

/**
 * The AI button of glasses whose protocol is not known (GlassesButtonListener.swift hears it). A media key starts a voice
 * question at once; a raw Bluetooth message goes to the user's own server, `POST <base>/v1/button {"kind", "detail"}`, which
 * answers `{"ask": true}` when it is the button. AIMB glasses' own messages ([message]) are known: a press starts a question
 * that is heard through the glasses' microphone, with the screen off too; a question about the view takes their photo ([withCamera]). Nothing is sent unless the custom server is on and its model is "yuki".
 */
object IosServerButton {
    private const val TAG = "IosServerButton"
    private const val TIMEOUT_MS = 6_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = PlatformHttpClient()
    private var busy: () -> Boolean = { true }
    private var glasses: () -> String? = { null }
    private var askPressed: () -> Unit = { }

    private var writer: ((NSData) -> Unit)? = null
    private val camera = AimbCamera { bytes ->
        val write = writer
        write?.invoke(bytes.toNSData())
        write != null
    }
    private val microphone = AimbMicrophone(camera = camera) { camera.leaveVoiceMode() }

    /** What writes to the linked glasses (characteristic C5A1); null when they are gone. */
    fun connectWriter(write: ((NSData) -> Unit)?) {
        writer = write
    }

    private val photoHooks = IosQuestionPhotoHooks(
        takePhoto = {
            val started = platformElapsedRealtimeMillis()
            report("photo", "asked")
            camera.takePhoto().also {
                val took = platformElapsedRealtimeMillis() - started
                report("photo", if (it == null) "failed after $took ms: ${camera.problem}" else "${it.size} bytes in $took ms")
            }
        },
        // Their microphone has to be off first.
        photoWhileListening = false,
    )

    /** The selected glasses' [own] hooks, or AIMB glasses' camera when the app has none for them. */
    internal fun withCamera(own: AssistantGlassesHooks): AssistantGlassesHooks =
        if (own === AssistantGlassesHooks.None && writer != null && isActive()) photoHooks else own

    /** The running question came from the glasses' button: it is not followed by "Anything else?" (press again instead). */
    internal var startedTurn = false

    /** A press of the glasses' button brought its own sound: no beep and no "Ask." first. */
    internal val pressWaiting: Boolean
        get() = IosGlassesVoiceStream.packetMicrophone === microphone && microphone.isAvailable

    internal fun register(busy: () -> Boolean, glasses: () -> String?, askPressed: () -> Unit) {
        this.busy = busy
        this.glasses = glasses
        this.askPressed = askPressed
    }

    /** Every message of AIMB glasses (characteristic C5A2). True when there is nothing more to do with it; sound is never sent on. */
    fun message(data: NSData): Boolean {
        if (!isActive()) return true
        return when (microphone.heard(data.toKotlinBytes())) {
            AimbMicrophone.Signal.PRESSED -> {
                report("press", IosBackgroundExecution.describe())
                if (!com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning) {
                    if (IosGlassesVoiceStream.packetMicrophone == null) IosGlassesVoiceStream.packetMicrophone = microphone
                    startedTurn = true
                    askPressed()
                }
                true
            }
            AimbMicrophone.Signal.ENDED -> {
                report("mic", "glasses ended it after ${microphone.soundMessages} messages")
                true
            }
            AimbMicrophone.Signal.SOUND, AimbMicrophone.Signal.CAMERA, AimbMicrophone.Signal.HOUSEKEEPING -> true
            AimbMicrophone.Signal.UNKNOWN -> false
        }
    }

    fun isActive(): Boolean = IosServerVoice.isActive

    /** A question or an answer is running (or the app is not ready yet). */
    fun isBusy(): Boolean = busy() || com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning

    /** The Bluetooth identifier of the glasses the app is linked to. */
    fun linkedGlasses(): String? = glasses()

    fun ask(source: String) {
        if (isBusy()) return
        PlatformLogger.i(TAG, "Button ($source): voice question")
        IosIntentActions.run(IosIntentActions.ASK) { }
    }

    fun report(kind: String, detail: String) {
        if (!isActive()) return
        scope.launch {
            val answer = runCatching {
                withTimeoutOrNull(TIMEOUT_MS) {
                    IosServerVoice.post(http, "button", buildJsonObject {
                        put("kind", kind)
                        put("detail", detail)
                    }.toString())
                }
            }.getOrNull()?.decodeToString().orEmpty()
            if (kind == "ble" && answer.replace(" ", "").contains("\"ask\":true")) ask("Bluetooth")
        }
    }
}
