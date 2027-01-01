package com.termuxultra.jarvis.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

enum class JarvisState(val label: String) {
    IDLE("IDLE"),
    LISTENING("LISTEN"),
    THINKING("THINK"),
    SPEAKING("SPEAK"),
    RUNNING("RUN"),
    CONFIRM("CONFIRM"),
    ERROR("ERR")
}

/**
 * Lightweight coordinator for JARVIS runtime state, emergency stop hooks,
 * and a capped redacted debug ring buffer (300 lines max for 4 GB RAM).
 */
object JarvisController {

    private const val MAX_DEBUG_LINES = 300

    private val stateListeners = CopyOnWriteArrayList<(JarvisState, String) -> Unit>()
    private val killHooks = CopyOnWriteArrayList<() -> Unit>()
    private val logLock = Any()
    private val debugBuffer = ArrayDeque<String>(MAX_DEBUG_LINES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    var currentState: JarvisState = JarvisState.IDLE
        private set

    @Volatile
    var statusDetail: String = "Standby"
        private set

    fun setState(state: JarvisState, detail: String = "") {
        currentState = state
        statusDetail = detail.ifBlank { state.label }
        for (l in stateListeners) {
            l(state, statusDetail)
        }
    }

    fun addStateListener(listener: (JarvisState, String) -> Unit) {
        stateListeners.addIfAbsent(listener)
        listener(currentState, statusDetail)
    }

    fun removeStateListener(listener: (JarvisState, String) -> Unit) {
        stateListeners.remove(listener)
    }

    fun registerKillHook(hook: () -> Unit) {
        killHooks.addIfAbsent(hook)
    }

    fun unregisterKillHook(hook: () -> Unit) {
        killHooks.remove(hook)
    }

    fun emergencyStop(): Int {
        var invoked = 0
        for (hook in killHooks) {
            try {
                hook()
                invoked++
            } catch (e: Throwable) {
                log("KILL", "Hook error: ${e.message}")
            }
        }
        setState(JarvisState.IDLE, "Emergency stop executed")
        log("KILL", "Emergency Stop fired ($invoked hooks)")
        return invoked
    }

    fun log(tag: String, message: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val entry = "[$ts][$tag] ${com.termuxultra.jarvis.config.JarvisSecretsStore.redactStatic(message)}"
        synchronized(logLock) {
            if (debugBuffer.size >= MAX_DEBUG_LINES) {
                debugBuffer.removeFirst()
            }
            debugBuffer.addLast(entry)
        }
    }

    fun getRedactedLogs(): String {
        return synchronized(logLock) {
            if (debugBuffer.isEmpty()) "(no logs yet)"
            else debugBuffer.joinToString("\n")
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            debugBuffer.clear()
        }
    }
}
