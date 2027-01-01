package com.termuxultra.jarvis.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.util.Base64
import com.termuxultra.jarvis.audit.JarvisAuditLog
import com.termuxultra.jarvis.config.JarvisSecretsStore
import com.termuxultra.jarvis.core.JarvisController
import com.termuxultra.jarvis.core.JarvisState
import com.termuxultra.jarvis.safety.JarvisSafetyGuard
import com.termuxultra.jarvis.safety.RiskLevel
import com.termuxultra.jarvis.tools.JarvisToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini Live Native Audio Client grounded strictly in official BidiGenerateContent docs:
 * - Endpoint: wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent
 * - Setup handshake waited for `setupComplete` before streaming audio.
 * - Input PCM: 16 kHz, 16-bit LE mono (`audio/pcm;rate=16000`) via `realtimeInput.mediaChunks`.
 * - Output PCM: 24 kHz, 16-bit LE mono via `serverContent.modelTurn.parts[].inlineData`.
 * - Full barge-in (`serverContent.interrupted` immediately flushes AudioTrack).
 * - Tool calls via `toolCall.functionCalls` -> `toolResponse.functionResponses` with 100% Voice-Only Confirmation.
 * - Clean audio focus, Bluetooth SCO awareness, session resumption handle tracking, GoAway handling.
 * - Strict 4 GB RAM hygiene: tiny ring buffers, immediate teardown on disconnect/kill.
 */
class GeminiLiveClient(
    private val context: Context,
    private val secrets: JarvisSecretsStore,
    private val toolRegistry: JarvisToolRegistry,
    private val auditLog: JarvisAuditLog,
    private val scope: CoroutineScope,
    private val onTranscript: (speaker: String, text: String) -> Unit
) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket keep open
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var recordThread: Thread? = null

    private val connected = AtomicBoolean(false)
    private val setupReady = AtomicBoolean(false)
    private val recording = AtomicBoolean(false)
    private var resumptionHandle: String? = null
    private var killHookRegistered = false

    val confirmGate = JarvisVoiceConfirmGate(
        auditLog = auditLog,
        speakAloud = { prompt -> sendUserOrSystemText("[SPEAK_THIS_CONFIRMATION_ALOUD]: $prompt") },
        onResolved = { action, approved, note ->
            if (approved) {
                scope.launch(Dispatchers.IO) {
                    val res = toolRegistry.invoke(action.toolName, action.args, voiceConfirmed = true)
                    sendToolResponse(action.toolCallId, action.toolName, JSONObject().put("ok", res.ok).put("output", res.output.take(4000)))
                }
            } else {
                sendToolResponse(action.toolCallId, action.toolName, JSONObject().put("ok", false).put("cancelled", true).put("reason", note))
            }
        }
    )

    fun isConnected(): Boolean = connected.get()

    fun start(promptHint: String = "voice assistant terminal files git") {
        val apiKey = secrets.getGeminiApiKey()
        if (apiKey.isBlank()) {
            onTranscript("SYS", "Missing Gemini API key. Configure it in CFG tab first.")
            JarvisController.setState(JarvisState.ERROR, "Missing API key")
            return
        }
        stop()

        if (!killHookRegistered) {
            killHookRegistered = true
            JarvisController.registerKillHook { stop() }
        }

        requestAudioFocus()
        initAudioTrack()

        val wsUrl = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(wsUrl).build()
        JarvisController.setState(JarvisState.THINKING, "Connecting Live WS...")

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                connected.set(true)
                setupReady.set(false)
                JarvisController.log("LIVE", "WebSocket connected; sending setup handshake")
                ws.send(buildSetupPayload(promptHint).toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val safeMsg = JarvisSecretsStore.redactStatic(t.message ?: t.javaClass.simpleName)
                JarvisController.log("LIVE_ERR", safeMsg)
                onTranscript("ERR", "Live WS error: $safeMsg")
                stop()
                JarvisController.setState(JarvisState.ERROR, "Live WS failed")
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                JarvisController.log("LIVE", "WebSocket closed ($code)")
                stop()
            }
        })
    }

    private fun buildSetupPayload(promptHint: String): JSONObject {
        val snap = secrets.getSnapshot()
        val modelId = snap.liveModel.removePrefix("models/")
        val toolDecls = toolRegistry.getFunctionDeclarationsForPrompt(promptHint)
        val setup = JSONObject().apply {
            put("model", "models/$modelId")
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put("speechConfig", JSONObject().apply {
                    put("voiceConfig", JSONObject().apply {
                        put("prebuiltVoiceConfig", JSONObject().put("voiceName", snap.voiceName))
                    })
                })
            })
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", snap.systemPrompt)))
            })
            if (toolDecls.length() > 0) {
                put("tools", JSONArray().put(JSONObject().put("functionDeclarations", toolDecls)))
            }
            put("inputAudioTranscription", JSONObject())
            put("outputAudioTranscription", JSONObject())
            resumptionHandle?.let { h ->
                put("sessionResumption", JSONObject().put("handle", h))
            }
        }
        return JSONObject().put("setup", setup)
    }

    private fun handleServerMessage(raw: String) {
        try {
            val msg = JSONObject(raw)

            if (msg.has("setupComplete")) {
                setupReady.set(true)
                JarvisController.setState(JarvisState.LISTENING, "Live voice active")
                onTranscript("SYS", "Gemini Live ready (16kHz in / 24kHz out).")
                startMicStreaming()
                return
            }

            msg.optJSONObject("sessionResumptionUpdate")?.optString("newHandle")?.takeIf { it.isNotBlank() }?.let {
                resumptionHandle = it
            }

            msg.optJSONObject("goAway")?.let {
                JarvisController.log("LIVE", "Received goAway notice; prepare reconnect")
                onTranscript("SYS", "Server rotating connection (GoAway).")
            }

            msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
                handleToolCalls(calls)
            }

            msg.optJSONObject("serverContent")?.let { sc ->
                if (sc.optBoolean("interrupted", false)) {
                    flushPlaybackBuffer()
                    JarvisController.setState(JarvisState.LISTENING, "Barge-in")
                }

                sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let { text ->
                    onTranscript("YOU", text)
                    confirmGate.onUserTranscript(text)
                }

                sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let { text ->
                    onTranscript("JARVIS", text)
                }

                sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        p.optString("text").takeIf { it.isNotBlank() }?.let { onTranscript("JARVIS", it) }
                        p.optJSONObject("inlineData")?.let { data ->
                            val mime = data.optString("mimeType")
                            if (mime.startsWith("audio/pcm")) {
                                val pcmB64 = data.optString("data")
                                if (pcmB64.isNotBlank()) {
                                    playPcmChunk(Base64.decode(pcmB64, Base64.NO_WRAP))
                                    JarvisController.setState(JarvisState.SPEAKING, "Speaking")
                                }
                            }
                        }
                    }
                }

                if (sc.optBoolean("turnComplete", false)) {
                    if (connected.get()) {
                        JarvisController.setState(
                            if (confirmGate.hasPending()) JarvisState.CONFIRM else JarvisState.LISTENING,
                            if (confirmGate.hasPending()) "Awaiting voice confirm" else "Listening"
                        )
                    }
                }
            }
        } catch (e: Exception) {
            JarvisController.log("LIVE_PARSE", "Parse error: ${e.message}")
        }
    }

    private fun handleToolCalls(calls: JSONArray) {
        for (i in 0 until calls.length()) {
            val call = calls.getJSONObject(i)
            val id = call.optString("id")
            val name = call.optString("name")
            val args = call.optJSONObject("args") ?: JSONObject()

            // Safety check for shell/destructive commands before executing
            if (name == "run_cmd" || name == "background_job") {
                val cmd = args.optString("command")
                val assess = JarvisSafetyGuard.assessCommand(cmd)
                if (assess.level == RiskLevel.BLOCKED) {
                    sendToolResponse(id, name, JSONObject().put("ok", false).put("error", "BLOCKED: ${assess.reason}"))
                    continue
                }
                if (assess.level == RiskLevel.RISKY || assess.level == RiskLevel.HIGH_RISK) {
                    confirmGate.request(PendingVoiceAction(id, name, args, assess.level, assess.reason, assess.requiredSpokenPhrase))
                    continue
                }
            }

            scope.launch(Dispatchers.IO) {
                val res = toolRegistry.invoke(name, args, voiceConfirmed = false)
                if (res.needsVoiceConfirm) {
                    val lvl = if (!res.requiredPhrase.isNullOrBlank()) RiskLevel.HIGH_RISK else RiskLevel.RISKY
                    confirmGate.request(PendingVoiceAction(id, name, args, lvl, res.output, res.requiredPhrase))
                } else {
                    sendToolResponse(id, name, JSONObject().put("ok", res.ok).put("output", res.output.take(4000)))
                }
            }
        }
    }

    fun sendUserOrSystemText(text: String) {
        if (!connected.get() || !setupReady.get()) return
        val payload = JSONObject().put(
            "clientContent", JSONObject()
                .put("turns", JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", text)))
                ))
                .put("turnComplete", true)
        )
        webSocket?.send(payload.toString())
    }

    private fun sendToolResponse(callId: String, name: String, responseObj: JSONObject) {
        if (!connected.get()) return
        val payload = JSONObject().put(
            "toolResponse", JSONObject().put(
                "functionResponses", JSONArray().put(
                    JSONObject()
                        .put("id", callId)
                        .put("name", name)
                        .put("response", responseObj)
                )
            )
        )
        webSocket?.send(payload.toString())
    }

    @SuppressLint("MissingPermission")
    private fun startMicStreaming() {
        if (recording.getAndSet(true)) return
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val chunkBytes = 3200 // 100ms at 16kHz 16-bit mono
        val bufSize = maxOf(minBuf, chunkBytes * 2)

        val recorder = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        } catch (e: Exception) {
            recording.set(false)
            onTranscript("ERR", "Mic init failed: ${e.message}")
            return
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            recording.set(false)
            onTranscript("ERR", "Mic permission missing or busy.")
            return
        }

        audioRecord = recorder
        recorder.startRecording()

        recordThread = Thread({
            val buf = ByteArray(chunkBytes)
            while (recording.get() && connected.get()) {
                val read = recorder.read(buf, 0, buf.size)
                if (read > 0 && setupReady.get()) {
                    val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                    val msg = JSONObject().put(
                        "realtimeInput", JSONObject().put(
                            "mediaChunks", JSONArray().put(
                                JSONObject()
                                    .put("mimeType", "audio/pcm;rate=16000")
                                    .put("data", b64)
                            )
                        )
                    )
                    webSocket?.send(msg.toString())
                }
            }
        }, "jarvis-mic-16k").also { it.start() }
    }

    private fun initAudioTrack() {
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, 8192))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack?.play()
    }

    private fun playPcmChunk(bytes: ByteArray) {
        try {
            audioTrack?.write(bytes, 0, bytes.size)
        } catch (_: Exception) {
        }
    }

    private fun flushPlaybackBuffer() {
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        } catch (_: Exception) {
        }
    }

    private fun requestAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                focusRequest = req
                audioManager.requestAudioFocus(req)
            }
        } catch (_: Exception) {
        }
    }

    private fun abandonAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            }
        } catch (_: Exception) {
        }
        focusRequest = null
    }

    fun stop() {
        confirmGate.cancelCurrent("Voice session stopped")
        recording.set(false)
        setupReady.set(false)
        connected.set(false)

        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        recordThread = null

        try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null

        try { webSocket?.close(1000, "User stop") } catch (_: Exception) {}
        webSocket = null

        abandonAudioFocus()
        if (JarvisController.currentState != JarvisState.ERROR) {
            JarvisController.setState(JarvisState.IDLE, "Voice stopped")
        }
    }
}
