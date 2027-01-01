package com.termuxultra.jarvis.ui.sections

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.termuxultra.jarvis.audit.JarvisAuditLog
import com.termuxultra.jarvis.core.JarvisController
import com.termuxultra.jarvis.core.JarvisDiagnostics
import com.termuxultra.jarvis.core.JarvisState
import com.termuxultra.jarvis.pty.JarvisPtyBridge
import com.termuxultra.jarvis.pty.JarvisPtyRegistry
import com.termuxultra.jarvis.ui.JarvisTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Section 2: Agents & Terminal.
 * Full Phase 2 interactive PTY console, background jobs with Kill buttons,
 * visible TermuxService session launcher, CLI coding agent probes, and live Audit Log.
 */
class TerminalSection(
    private val context: Context,
    private val scope: CoroutineScope,
    private val auditLog: JarvisAuditLog
) : JarvisSection {

    override val tabLabel = "TERM"
    override val title = "AGENTS & TERMINAL"

    private var ptyStatusText: TextView? = null
    private var agentReport: TextView? = null
    private var outputView: TextView? = null
    private var jobsView: TextView? = null
    private var auditView: TextView? = null

    override fun createView(): View {
        val (scroll, col) = JarvisTheme.scrollColumn(context)

        // PTY status + quick controls
        col.addView(JarvisTheme.sectionHeader(context, "Internal Termux PTY Bridge"))
        val ptyCard = JarvisTheme.card(context, accentBorder = true)
        ptyStatusText = JarvisTheme.monoText(context, JarvisPtyRegistry.statusSummary(), 11f, JarvisTheme.ACCENT, bold = true)
        ptyCard.addView(ptyStatusText)

        val cmdInput = JarvisTheme.input(context, "run command in Termux bash (e.g. ls -la)")
        cmdInput.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = JarvisTheme.dp(context, 8) }
        ptyCard.addView(cmdInput)

        val btnRow = JarvisTheme.row(context, 6)
        btnRow.addView(
            JarvisTheme.button(context, "RUN", accent = true) {
                val cmd = cmdInput.text.toString().trim()
                if (cmd.isNotEmpty()) runCmd(cmd, bg = false)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = JarvisTheme.dp(context, 4)
            }
        )
        btnRow.addView(
            JarvisTheme.button(context, "BG JOB") {
                val cmd = cmdInput.text.toString().trim()
                if (cmd.isNotEmpty()) runCmd(cmd, bg = true)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = JarvisTheme.dp(context, 4)
            }
        )
        btnRow.addView(
            JarvisTheme.button(context, "NEW TERM") {
                val ok = JarvisPtyBridge.openVisibleSession("shell", cmdInput.text.toString().trim().ifBlank { null })
                outputView?.text = if (ok) "Opened visible JARVIS session in Termux." else "TermuxService not bound — open Termux main screen first."
                refreshAll()
            }
        )
        ptyCard.addView(btnRow)
        col.addView(ptyCard)

        // Output Console
        col.addView(JarvisTheme.sectionHeader(context, "PTY Output Console (ANSI-stripped)"))
        val consoleCard = JarvisTheme.card(context)
        outputView = JarvisTheme.monoText(context, "Ready · cwd=${JarvisPtyBridge.currentDir}", 10.5f, JarvisTheme.TEXT).apply {
            setTextIsSelectable(true)
        }
        consoleCard.addView(outputView)
        col.addView(consoleCard)

        // Background Jobs
        col.addView(JarvisTheme.sectionHeader(context, "Background Jobs"))
        val jobsCard = JarvisTheme.card(context)
        jobsView = JarvisTheme.monoText(context, "(no background jobs)", 10.5f, JarvisTheme.MUTED)
        jobsCard.addView(jobsView)
        val jRow = JarvisTheme.row(context, 6)
        jRow.addView(
            JarvisTheme.button(context, "REFRESH JOBS") { refreshJobs() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = JarvisTheme.dp(context, 4)
            }
        )
        jRow.addView(JarvisTheme.button(context, "KILL ALL JOBS", danger = true) {
            val n = JarvisPtyBridge.killAll()
            outputView?.text = "[KILL] Halted $n active job(s)/session(s)."
            refreshJobs()
        })
        jobsCard.addView(jRow)
        col.addView(jobsCard)

        // CLI Coding Agents & gh CLI
        col.addView(JarvisTheme.sectionHeader(context, "CLI Coding Agents & GitHub CLI"))
        val agentCard = JarvisTheme.card(context)
        agentReport = JarvisTheme.monoText(context, "Probing binaries...", 10.5f, JarvisTheme.TEXT)
        agentCard.addView(agentReport)
        val refreshRow = JarvisTheme.row(context, 8)
        refreshRow.addView(JarvisTheme.button(context, "RESCAN BINARIES", accent = true) { refreshProbes() })
        agentCard.addView(refreshRow)
        col.addView(agentCard)

        // Live Activity Audit Log
        col.addView(JarvisTheme.sectionHeader(context, "Live Activity Audit Log"))
        val auditCard = JarvisTheme.card(context)
        auditView = JarvisTheme.monoText(context, "(no audit entries yet)", 10f, JarvisTheme.MUTED).apply {
            setTextIsSelectable(true)
        }
        auditCard.addView(auditView)
        col.addView(auditCard)

        refreshAll()
        return scroll
    }

    private fun runCmd(cmd: String, bg: Boolean) {
        if (bg) {
            val res = JarvisPtyBridge.startBackgroundJob(cmd.take(20), cmd)
            res.onSuccess { info ->
                auditLog.record("background_job", cmd, 0, "id=${info.id}")
                outputView?.text = "Started background job [${info.id}]: $cmd"
            }.onFailure { err ->
                auditLog.record("background_job", cmd, -1, err.message ?: "err")
                outputView?.text = "ERR: ${err.message}"
            }
            refreshJobs()
            auditView?.text = auditLog.formatRecent(20)
            return
        }

        outputView?.text = "$ $cmd\n(running...)"
        JarvisController.setState(JarvisState.RUNNING, cmd.take(24))
        scope.launch {
            val r = JarvisPtyBridge.runCommand(cmd)
            auditLog.record("run_cmd", cmd, r.exitCode, r.stdout.take(160))
            outputView?.text = "$ $cmd\n[exit=${r.exitCode} · ${r.durationMs}ms]\n${r.stdout}"
            auditView?.text = auditLog.formatRecent(20)
            JarvisController.setState(JarvisState.IDLE, "exit=${r.exitCode}")
        }
    }

    private fun refreshAll() {
        ptyStatusText?.text = JarvisPtyRegistry.statusSummary()
        refreshProbes()
        refreshJobs()
        auditView?.text = auditLog.formatRecent(20)
    }

    private fun refreshJobs() {
        val list = JarvisPtyBridge.listJobs()
        jobsView?.text = if (list.isEmpty()) "(no background jobs)" else list.joinToString("\n") { j ->
            val st = if (j.running) "RUN" else "EX${j.exitCode}"
            "[$st] ${j.id} · ${j.label}"
        }
    }

    private fun refreshProbes() {
        val bins = listOf("bash", "git", "gh", "agy", "gemini", "claude", "opencode", "codex", "node", "python3", "npm")
        agentReport?.text = bins.joinToString("\n") { b ->
            val path = JarvisDiagnostics.probeCliBinary(b)
            val tag = if (path == "missing") "[--]" else "[OK]"
            String.format("%-4s %-10s %s", tag, b, path)
        }
    }

    override fun onResume() {
        refreshAll()
    }

    override fun onEmergencyStop() {
        outputView?.text = "[KILL] Emergency Stop requested — active PTY processes halted."
        refreshJobs()
    }
}
