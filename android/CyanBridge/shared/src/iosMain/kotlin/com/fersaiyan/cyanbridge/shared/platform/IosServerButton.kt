package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The AI button of glasses whose protocol is not known (GlassesButtonListener.swift hears it). A media key starts a voice
 * question at once; a raw Bluetooth message goes to the user's own server, `POST <base>/v1/button {"kind", "detail"}`, which
 * answers `{"ask": true}` when it is the button. Nothing is sent unless the custom server is on and its model is "yuki".
 */
object IosServerButton {
    private const val TAG = "IosServerButton"
    private const val TIMEOUT_MS = 6_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = PlatformHttpClient()
    private var busy: () -> Boolean = { true }
    private var glasses: () -> String? = { null }

    internal fun register(busy: () -> Boolean, glasses: () -> String?) {
        this.busy = busy
        this.glasses = glasses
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
