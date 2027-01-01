package com.termuxultra.jarvis.voice

import android.os.Handler
import android.os.Looper
import com.termuxultra.jarvis.audit.JarvisAuditLog
import com.termuxultra.jarvis.core.JarvisController
import com.termuxultra.jarvis.core.JarvisState
import com.termuxultra.jarvis.safety.RiskLevel
import org.json.JSONObject

data class PendingVoiceAction(
    val toolCallId: String,
    val toolName: String,
    val args: JSONObject,
    val riskLevel: RiskLevel,
    val description: String,
    val requiredPhrase: String?,
    val createdAt: Long = System.currentTimeMillis()
)

/**
 * 100% Voice-Only Confirmation Gate — NO Confirm/Cancel popup cards.
 * - RISKY actions accept spoken "confirm" or "cancel".
 * - HIGH_RISK actions require the EXACT spoken confirmation phrase (e.g. "Confirm delete <target>").
 * - Auto-cancels and logs to JarvisAuditLog after 15 seconds with no valid voice confirmation.
 */
class JarvisVoiceConfirmGate(
    private val auditLog: JarvisAuditLog,
    private val speakAloud: (String) -> Unit,
    private val onResolved: (PendingVoiceAction, Boolean, String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pending: PendingVoiceAction? = null
    private var timeoutRunnable: Runnable? = null

    fun hasPending(): Boolean = pending != null

    fun request(action: PendingVoiceAction) {
        cancelCurrent("Superseded by new action")
        pending = action
        JarvisController.setState(JarvisState.CONFIRM, "Voice confirm: ${action.toolName}")

        val spokenPrompt = if (action.riskLevel == RiskLevel.HIGH_RISK && !action.requiredPhrase.isNullOrBlank()) {
            "High risk action: ${action.description}. Say exact phrase: ${action.requiredPhrase}, or say Cancel. Auto-cancelling in 15 seconds."
        } else {
            "Action requires confirmation: ${action.description}. Say Confirm or Cancel within 15 seconds."
        }
        speakAloud(spokenPrompt)
        JarvisController.log("V_CONFIRM", "Awaiting voice confirm (${action.riskLevel}): ${action.description}")

        val r = Runnable {
            val expired = pending ?: return@Runnable
            if (expired.toolCallId == action.toolCallId) {
                pending = null
                auditLog.record(expired.toolName, expired.args.toString(), -4, "Auto-cancelled: 15s voice confirm timeout")
                JarvisController.setState(JarvisState.IDLE, "Confirm timed out")
                speakAloud("No confirmation heard. Action cancelled.")
                onResolved(expired, false, "Auto-cancelled after 15 seconds without voice confirmation.")
            }
        }
        timeoutRunnable = r
        mainHandler.postDelayed(r, TIMEOUT_MS)
    }

    /**
     * Evaluate incoming user speech transcript. Returns true if the transcript resolved a pending confirmation.
     */
    fun onUserTranscript(rawTranscript: String): Boolean {
        val action = pending ?: return false
        val norm = rawTranscript.lowercase().replace(Regex("[^a-z0-9._\\-\\s]"), " ").replace(Regex("\\s+"), " ").trim()
        if (norm.isEmpty()) return false

        if (norm.contains("cancel") || norm.contains("abort") || norm.contains("stop")) {
            clearTimeout()
            pending = null
            auditLog.record(action.toolName, action.args.toString(), -5, "Cancelled by voice")
            JarvisController.setState(JarvisState.IDLE, "Cancelled by voice")
            speakAloud("Cancelled.")
            onResolved(action, false, "Cancelled by user voice.")
            return true
        }

        val approved = if (action.riskLevel == RiskLevel.HIGH_RISK && !action.requiredPhrase.isNullOrBlank()) {
            val targetNorm = action.requiredPhrase.lowercase()
                .replace(Regex("[^a-z0-9._\\-\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            norm.contains(targetNorm)
        } else {
            Regex("""\b(confirm|confirmed|yes proceed|approve|go ahead)\b""").containsMatchIn(norm)
        }

        if (approved) {
            clearTimeout()
            pending = null
            auditLog.record(action.toolName, action.args.toString(), 0, "Confirmed by voice")
            JarvisController.log("V_CONFIRM", "Approved by voice: ${action.toolName}")
            onResolved(action, true, "Confirmed by user voice.")
            return true
        }
        return false
    }

    fun cancelCurrent(reason: String = "Emergency stop") {
        val old = pending ?: return
        clearTimeout()
        pending = null
        auditLog.record(old.toolName, old.args.toString(), -5, reason)
        onResolved(old, false, reason)
    }

    private fun clearTimeout() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
    }

    companion object {
        const val TIMEOUT_MS = 15_000L
    }
}
