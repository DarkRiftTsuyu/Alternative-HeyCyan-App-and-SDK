package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.audio.AimbCamera
import com.fersaiyan.cyanbridge.shared.audio.AimbFiles
import com.fersaiyan.cyanbridge.shared.audio.AimbMicrophone
import com.fersaiyan.cyanbridge.shared.audio.AimbPlan
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import platform.Foundation.NSData
import platform.Foundation.NSUserDefaults

/**
 * The AI button of glasses whose protocol is not known (GlassesButtonListener.swift hears it). A media key starts a voice
 * question at once; a raw Bluetooth message goes to the user's own server, `POST <base>/v1/button {"kind", "detail"}`, which
 * answers `{"ask": true}` when it is the button. AIMB glasses' own messages ([message]) are known: a press starts a question
 * that is heard through the glasses' microphone, with the screen off too; a question about the view takes their photo ([withCamera]). What a message does, and which words
 * take a photo, can be changed by the server ([AimbPlan], `POST <base>/v1/glasses`) without a new build. Nothing is sent unless the custom server is on and its model is "yuki".
 */
@OptIn(ExperimentalEncodingApi::class)
object IosServerButton {
    private const val TAG = "IosServerButton"
    private const val TIMEOUT_MS = 6_000L
    private const val WORDS_TIMEOUT_MS = 20_000L
    private const val PICTURE_TIMEOUT_MS = 90_000L
    private const val SECOND_PRESS = 2

    /** Asked with a new photo by "What am I looking at?" and Test image. */
    internal const val VIEW_QUESTION = "What am I looking at?"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = PlatformHttpClient()
    private var busy: () -> Boolean = { true }
    private var glasses: () -> String? = { null }
    private var askPressed: () -> Unit = { }
    private var askText: (String, Boolean) -> Unit = { _, _ -> }
    private var say: (String) -> Unit = { }
    private var stop: () -> Unit = { }

    private const val PLAN_KEY = "yukiGlassesPlan"
    private const val PLAN_EVERY_MS = 5_000L
    private const val MAX_STEPS = 12
    private var planAskedAt = -PLAN_EVERY_MS
    private var plan = NSUserDefaults.standardUserDefaults.stringForKey(PLAN_KEY)?.let(AimbPlan::read) ?: AimbPlan()

    private var writer: ((NSData) -> Unit)? = null
    private val camera = AimbCamera { bytes ->
        val write = writer
        write?.invoke(bytes.toNSData())
        write != null
    }
    private val microphone = AimbMicrophone(camera = camera) {
        val steps = plan.release
        if (steps.isEmpty()) camera.leaveVoiceMode()
        steps.forEach { step -> AimbPlan.hex(step.payload)?.let { camera.send(step.group, step.type, it) } }
    }

    /** What writes to the linked glasses (characteristic C5A1); null when they are gone. */
    fun connectWriter(write: ((NSData) -> Unit)?) {
        writer = write
        if (write == null) return
        // Also after iOS handed a kept link back, when there is no "connected".
        report("link", "ready")
        refreshPlan()
    }

    /** AIMB glasses are linked, so their camera can be asked. */
    internal val canTakePhoto: Boolean get() = writer != null && isActive()

    /**
     * AIMB glasses do not speak HeyCyan's protocol. Chosen as such, its SDK "attaches", and their button's questions and
     * photos go to an SDK they never answer. So for the app they are headphones; the rest is done here.
     */
    internal fun classFor(name: String?, chosen: DeviceClass): DeviceClass =
        if (name?.startsWith("AIMB", ignoreCase = true) == true) DeviceClass.GENERIC_AUDIO else chosen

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
        wantsPhoto = { question -> plan.wantsPhoto(question) ?: questionWantsPhoto(question) },
    )

    /** The server's plan, kept for the next start and for when the server cannot be reached. */
    private fun refreshPlan() {
        val now = platformElapsedRealtimeMillis()
        if (!isActive() || now - planAskedAt < PLAN_EVERY_MS) return
        planAskedAt = now
        scope.launch {
            val text = runCatching { withTimeoutOrNull(TIMEOUT_MS) { IosServerVoice.post(http, "glasses", "{\"plan\":1}") } }
                .getOrNull()?.decodeToString() ?: return@launch
            val read = AimbPlan.read(text) ?: return@launch report("plan", "not readable")
            if (read != plan) report("plan", "new: ${read.rules.size} rules, ${read.photoWords.size} photo words")
            plan = read
            camera.plan = read
            NSUserDefaults.standardUserDefaults.setObject(text, forKey = PLAN_KEY)
        }
    }

    /** [reopened]: nobody pressed; the microphone opened again after an answer. */
    private fun askPressedNow(reopened: Boolean = false) {
        if (com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning) return
        if (IosGlassesVoiceStream.packetMicrophone == null) IosGlassesVoiceStream.packetMicrophone = microphone
        startedTurn = true
        reopenedTurn = reopened
        askPressed()
        watchTurn()
    }

    /** The running question was not started by the user: a tone says so, and silence ends it without a word. */
    internal var reopenedTurn = false
        private set

    private var answered = false
    private var turnWatch: Job? = null

    /** Tells the server when a question of the glasses is over, so it can let them listen again. */
    private fun watchTurn() {
        turnWatch?.cancel()
        answered = false
        turnWatch = scope.launch {
            if (withTimeoutOrNull(3_000L) { while (!busy()) delay(50); true } == null) return@launch
            var idle = 0L
            while (idle < 300L) {
                delay(50)
                idle = if (busy()) 0L else idle + 50L
            }
            report("turn", if (answered) "answered" else "silent")
        }
    }

    private var opening = false

    /** Opens the glasses' microphone without a press; false when none of [step]'s requests did. */
    private suspend fun openMicrophone(step: AimbPlan.Step): Boolean {
        if (IosGlassesVoiceStream.packetMicrophone == null) IosGlassesVoiceStream.packetMicrophone = microphone
        val tried = StringBuilder()
        opening = true
        try {
            for (order in step.open.take(4)) {
                val request = AimbPlan.hex(order.payload) ?: continue
                microphone.expect(true)
                var answer = camera.query(order.group, order.type, request)
                for (again in 1..2) {
                    if (answer?.singleOrNull()?.toInt() !in AimbCamera.BUSY || microphone.isAvailable) break
                    delay(500)
                    answer = camera.query(order.group, order.type, request)
                }
                val refused = answer != null && answer.size == 1 && answer[0].toInt() != 0
                val until = platformElapsedRealtimeMillis() + order.ms.coerceIn(500L, 4_000L)
                while (!refused && !microphone.isAvailable && platformElapsedRealtimeMillis() < until) delay(25)
                tried.append(" ${order.group}/${order.type}:${order.payload.take(4)} " + (answer?.let(::hexOf)?.take(8)?.ifEmpty { "ok" } ?: "no answer"))
                if (microphone.isAvailable) {
                    report("listen", "open$tried")
                    return true
                }
            }
        } finally {
            opening = false
            microphone.expect(false)
        }
        report("listen", "refused$tried")
        return false
    }

    private var interpreting: Job? = null

    /**
     * Someone speaks another language: the glasses' microphone stays open, every sentence goes to the server and what it
     * answers is spoken. A press of the button, the server's "stop", silence or the time ends it.
     */
    private fun interpret(step: AimbPlan.Step) {
        if (interpreting?.isActive == true) return
        startedTurn = true
        interpreting = scope.launch {
            val mine = coroutineContext[Job]
            IosBackgroundExecution.holdTurn("Interpreter", scope) { mine?.isActive == true }
            val sentences = Channel<String>(Channel.UNLIMITED)
            var stopped = false
            val speaker = launch {
                for (sentence in sentences) {
                    for (next in ask("words", sentence).steps) when (next.what) {
                        "say" -> {
                            while (busy()) delay(100)
                            say(next.text)
                            delay(100)
                            while (busy()) delay(100)
                        }
                        "stop" -> stopped = true
                    }
                }
            }
            var why = "button"
            try {
                why = if (!openMicrophone(step)) "microphone refused" else IosVoiceQuestion.interpret(
                    language = step.lang.ifBlank { "ja-JP" },
                    maxMs = step.ms.coerceIn(30_000L, 3_600_000L),
                    reopen = { openMicrophone(step) },
                    speaking = { busy() },
                    stopped = { stopped },
                    heard = { sentences.trySend(it) },
                )
            } finally {
                speaker.cancel()
                sentences.close()
                report("interpret", "ended: $why")
            }
        }
    }

    private var fetching = false

    /** Tells the server which pictures are on the glasses and sends it those it asks for. Nothing on them is changed. */
    private suspend fun sendFiles() {
        if (fetching) return
        fetching = true
        try {
            val paused = { busy() || interpreting?.isActive == true }
            while (paused()) delay(250)
            val pictures = camera.files.list(AimbFiles.PICTURES) ?: return report("files", "failed: ${camera.files.problem}")
            val answer = AimbPlan.readAnswer(post("files", buildJsonObject {
                putJsonArray("files") {
                    pictures.forEach { picture ->
                        addJsonObject {
                            put("name", picture.name)
                            put("size", picture.size)
                        }
                    }
                }
            }))
            for (name in answer.want.filter { wanted -> pictures.any { it.name == wanted } }.take(5)) {
                val started = platformElapsedRealtimeMillis()
                val bytes = camera.files.fetch(name, paused) ?: return report("files", "failed: ${camera.files.problem}")
                report("files", "read ${bytes.size} bytes in ${platformElapsedRealtimeMillis() - started} ms")
                sendPicture(name, bytes)
            }
        } finally {
            fetching = false
        }
    }

    private suspend fun sendPicture(name: String, bytes: ByteArray) {
        post("photo", buildJsonObject {
            put("name", name)
            put("photo", Base64.encode(bytes))
        }, PICTURE_TIMEOUT_MS)
    }

    /** A new photo for the server, when nobody is asking something. */
    private suspend fun sendNewPhoto() {
        if (busy() || interpreting?.isActive == true) return
        val bytes = camera.takePhoto() ?: return report("photo", "failed: ${camera.problem}")
        sendPicture("", bytes)
    }

    private fun hexOf(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun run(steps: List<AimbPlan.Step>, about: String) {
        if (steps.isEmpty()) return
        scope.launch {
            for (step in steps.take(MAX_STEPS)) when (step.what) {
                "ask" -> askPressedNow()
                "question" -> { startedTurn = true; reopenedTurn = false; askText(step.text, step.photo); watchTurn() }
                "say" -> { startedTurn = true; say(step.text) }
                "stop" -> stop()
                "wait" -> delay(step.ms.coerceIn(0L, 10_000L))
                "report" -> report("rule", about)
                "listen" -> {
                    // A press meanwhile has started its own question.
                    val opened = !busy() && interpreting?.isActive != true && openMicrophone(step)
                    if (opened && !busy()) askPressedNow(reopened = true)
                }
                "interpret" -> interpret(step)
                "files" -> sendFiles()
                "photo" -> sendNewPhoto()
                "query" -> {
                    val answer = AimbPlan.hex(step.payload)?.let { camera.query(step.group, step.type, it) }
                    report("answer", "${step.group}/${step.type} ${answer?.let(::hexOf) ?: "none"}")
                }
                "write" -> {
                    val sent = AimbPlan.hex(step.payload)?.let { camera.send(step.group, step.type, it) } ?: false
                    if (!sent) report("rule", "not written: ${step.group}/${step.type}")
                }
                else -> report("rule", "unknown step ${step.what}")
            }
        }
    }

    /** The selected glasses' [own] hooks, or AIMB glasses' camera when the app has none for them. */
    internal fun withCamera(own: AssistantGlassesHooks): AssistantGlassesHooks =
        if (own === AssistantGlassesHooks.None && canTakePhoto) photoHooks else own

    /** The running question came from the glasses' button: it is not followed by "Anything else?" (press again instead). */
    internal var startedTurn = false

    /** A press of the glasses' button brought its own sound: no beep and no "Ask." first. */
    internal val pressWaiting: Boolean
        get() = IosGlassesVoiceStream.packetMicrophone === microphone && microphone.isAvailable

    internal fun register(
        busy: () -> Boolean,
        glasses: () -> String?,
        askPressed: () -> Unit,
        askText: (String, Boolean) -> Unit,
        say: (String) -> Unit,
        stop: () -> Unit,
    ) {
        this.askText = askText
        this.say = say
        this.stop = stop
        camera.plan = plan
        this.busy = busy
        this.glasses = glasses
        this.askPressed = askPressed
    }

    /** Every message of AIMB glasses (characteristic C5A2). True when there is nothing more to do with it; sound is never sent on. */
    fun message(data: NSData): Boolean {
        if (!isActive()) return true
        val bytes = data.toKotlinBytes()
        val signal = microphone.heard(bytes)
        interpreting?.takeIf { it.isActive }?.let { running ->
            if (signal == AimbMicrophone.Signal.PRESSED || (signal == AimbMicrophone.Signal.ENDED && microphone.endReason == SECOND_PRESS)) {
                running.cancel()
                return true
            }
        }
        if (signal == AimbMicrophone.Signal.PRESSED) {
            report("press", IosBackgroundExecution.describe())
            refreshPlan()
        }
        plan.stepsFor(bytes)?.let { steps ->
            run(steps, "C5A2 " + bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') })
            return true
        }
        return when (signal) {
            AimbMicrophone.Signal.PRESSED -> {
                askPressedNow()
                true
            }
            AimbMicrophone.Signal.REOPENED -> {
                // By themselves, for the next question; an opening the app asked for is waited for where it was asked.
                if (!opening && !busy() && interpreting?.isActive != true) askPressedNow(reopened = true)
                true
            }
            AimbMicrophone.Signal.ENDED -> {
                report("mic", "glasses ended it after ${microphone.soundMessages} messages, " + bytes.takeLast(12).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') })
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

    /** The server also writes what was asked and answered in the user's own chat; it leaves out what it answered itself. */
    internal fun said(question: String, answer: String) {
        if (!isActive()) return
        answered = true
        scope.launch {
            runCatching {
                withTimeoutOrNull(TIMEOUT_MS) {
                    IosServerVoice.post(http, "said", buildJsonObject {
                        put("q", question)
                        put("a", answer)
                    }.toString())
                }
            }
        }
    }

    private suspend fun post(path: String, body: JsonObject, timeoutMs: Long = TIMEOUT_MS): String =
        runCatching { withTimeoutOrNull(timeoutMs) { IosServerVoice.post(http, path, body.toString()) } }.getOrNull()?.decodeToString().orEmpty()

    /** What the server answers to a report. */
    private suspend fun ask(kind: String, detail: String): AimbPlan.Answer = AimbPlan.readAnswer(
        post("button", buildJsonObject {
            put("kind", kind)
            put("detail", detail)
        }, if (kind == "words") WORDS_TIMEOUT_MS else TIMEOUT_MS),
    )

    fun report(kind: String, detail: String) {
        if (!isActive()) return
        scope.launch {
            val reply = ask(kind, detail)
            if (reply.steps.isNotEmpty()) run(reply.steps, detail) else if (kind == "ble" && reply.ask) ask("Bluetooth")
        }
    }
}
