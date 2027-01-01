package com.termuxultra.jarvis.autonomy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.termuxultra.jarvis.audit.JarvisAuditLog
import com.termuxultra.jarvis.core.JarvisController
import com.termuxultra.jarvis.core.JarvisState
import com.termuxultra.jarvis.pty.JarvisPtyBridge

data class PlanStep(
    val title: String,
    val command: String,
    val verifyCommand: String? = null
)

/**
 * Multi-step Autonomous Task Planner: Plan -> Run -> Verify -> Report/Fix loop
 * with live Android notification progress bar for long-running background builds/tasks.
 */
class AutonomousTaskPlanner(
    private val context: Context,
    private val auditLog: JarvisAuditLog
) {
    private val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    suspend fun runPlan(
        planName: String,
        steps: List<PlanStep>,
        onProgress: (stepIndex: Int, total: Int, statusLine: String) -> Unit
    ): Boolean {
        ensureChannel()
        JarvisController.setState(JarvisState.RUNNING, planName)
        val total = steps.size.coerceAtLeast(1)

        steps.forEachIndexed { idx, step ->
            val label = "Step ${idx + 1}/$total: ${step.title}"
            onProgress(idx, total, "[RUN] $label")
            postProgress(planName, label, idx, total)

            val runRes = JarvisPtyBridge.runCommand(step.command)
            auditLog.record("plan_run", step.command, runRes.exitCode, runRes.stdout.take(140))
            if (!runRes.ok) {
                onProgress(idx, total, "[FAIL] $label -> exit=${runRes.exitCode}\n${runRes.stdout.take(240)}")
                postProgress(planName, "Failed at $label", total, total, ongoing = false)
                JarvisController.setState(JarvisState.ERROR, "Plan failed: ${step.title}")
                return false
            }

            if (!step.verifyCommand.isNullOrBlank()) {
                val verRes = JarvisPtyBridge.runCommand(step.verifyCommand)
                auditLog.record("plan_verify", step.verifyCommand, verRes.exitCode, verRes.stdout.take(120))
                if (!verRes.ok) {
                    onProgress(idx, total, "[VERIFY_FAIL] $label -> ${verRes.stdout.take(200)}")
                    postProgress(planName, "Verify failed at $label", total, total, ongoing = false)
                    JarvisController.setState(JarvisState.ERROR, "Verify failed")
                    return false
                }
            }
            onProgress(idx, total, "[OK] $label")
        }

        postProgress(planName, "Completed ($total/$total steps)", total, total, ongoing = false)
        JarvisController.setState(JarvisState.IDLE, "Plan complete")
        return true
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "JARVIS Task Queue", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    private fun postProgress(title: String, text: String, progress: Int, max: Int, ongoing: Boolean = true) {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(context, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(context)
        val notif = b
            .setContentTitle("JARVIS: $title")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setProgress(max, progress, false)
            .setOngoing(ongoing)
            .build()
        try { nm.notify(NOTIF_ID, notif) } catch (_: Exception) {}
    }

    companion object {
        private const val CHANNEL_ID = "jarvis_task_queue"
        private const val NOTIF_ID = 1442
    }
}
