package com.termuxultra.jarvis.ui.sections

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.content.Intent
import android.os.Build
import com.termuxultra.jarvis.audit.JarvisAuditLog
import com.termuxultra.jarvis.bubble.JarvisBubbleService
import com.termuxultra.jarvis.config.JarvisSecretsStore
import com.termuxultra.jarvis.core.JarvisController
import com.termuxultra.jarvis.core.JarvisDiagnostics
import com.termuxultra.jarvis.core.JarvisState
import com.termuxultra.jarvis.memory.JarvisMemoryStore
import com.termuxultra.jarvis.pty.JarvisPtyBridge
import com.termuxultra.jarvis.pty.JarvisPtyRegistry
import com.termuxultra.jarvis.tools.JarvisToolRegistry
import com.termuxultra.jarvis.ui.JarvisTheme
import com.termuxultra.jarvis.voice.GeminiLiveClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Section 1: Home / Command Center.
 * Minimal #000000 voice orb, capped transcript/stdout stream, quick actions, and live PTY command execution.
 * Gemini Live audio streaming is wired in Phase 3 after official BidiGenerateContent verification.
 */
class HomeSection(
    private val context: Context,
    private val secrets: JarvisSecretsStore,
    private val scope: CoroutineScope,
    private val toolRegistry: JarvisToolRegistry,
    private val auditLog: JarvisAuditLog,
    private val memoryStore: JarvisMemoryStore,
    private val navigateTo: (Int) -> Unit
) : JarvisSection {

    override val tabLabel = "HOME"
    override val title = "COMMAND CENTER"

    private val maxMessages = 120
    private val transcriptLines = ArrayDeque<String>(maxMessages)

    private var orbView: MinimalOrbView? = null
    private var statusText: TextView? = null
    private var streamText: TextView? = null
    private var streamScroll: ScrollView? = null
    private var apiChip: TextView? = null
    private var micButton: TextView? = null
    private var liveClient: GeminiLiveClient? = null

    private val stateListener: (JarvisState, String) -> Unit = { state, detail ->
        statusText?.post {
            statusText?.text = "STATE: ${state.label} · $detail"
            orbView?.setActive(state == JarvisState.LISTENING || state == JarvisState.SPEAKING || state == JarvisState.RUNNING)
        }
    }

    override fun createView(): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(JarvisTheme.BG)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            val p = JarvisTheme.dp(context, 10)
            setPadding(p, p, p, p)
        }

        // Top compact orb + status box
        val orbBox = JarvisTheme.card(context, padDp = 10, accentBorder = true).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val orb = MinimalOrbView(context).also { orbView = it }
        orbBox.addView(orb, LinearLayout.LayoutParams(JarvisTheme.dp(context, 48), JarvisTheme.dp(context, 48)))

        val metaCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(JarvisTheme.dp(context, 12), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        metaCol.addView(JarvisTheme.monoText(context, "JARVIS // TERMUX ULTRA", 12f, JarvisTheme.ACCENT, bold = true))
        val st = JarvisTheme.monoText(context, "STATE: IDLE · Standby", 11f, JarvisTheme.MUTED).also { statusText = it }
        metaCol.addView(st)
        val chip = JarvisTheme.chip(context, "API: CHECK", false).also { apiChip = it }
        val chipWrap = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, JarvisTheme.dp(context, 4), 0, 0)
            addView(chip)
        }
        metaCol.addView(chipWrap)
        orbBox.addView(metaCol)
        root.addView(orbBox)

        // Quick action bar
        val quickRow = JarvisTheme.row(context, 0).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = JarvisTheme.dp(context, 8) }
        }
        val quickItems = listOf(
            "TERM" to { navigateTo(1) },
            "MCP" to { navigateTo(2) },
            "CLOUD" to { navigateTo(3) },
            "PHONE" to { navigateTo(4) },
            "KEYS" to { navigateTo(5) }
        )
        quickItems.forEachIndexed { idx, (label, action) ->
            quickRow.addView(
                JarvisTheme.button(context, label, onClick = action),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < quickItems.lastIndex) rightMargin = JarvisTheme.dp(context, 4)
                }
            )
        }
        root.addView(quickRow)

        // Transcript / Live stdout stream
        root.addView(JarvisTheme.sectionHeader(context, "Live Stream & Transcript"))
        val scroll = ScrollView(context).apply {
            background = JarvisTheme.boxDrawable(JarvisTheme.SURFACE, JarvisTheme.BORDER, ctx = context)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            val p = JarvisTheme.dp(context, 10)
            setPadding(p, p, p, p)
        }.also { streamScroll = it }
        val tv = JarvisTheme.monoText(context, "", 11.5f, JarvisTheme.TEXT).apply {
            setTextIsSelectable(true)
            setLineSpacing(JarvisTheme.dp(context, 2).toFloat(), 1.15f)
        }.also { streamText = it }
        scroll.addView(tv)
        root.addView(scroll)

        // Command input bar
        val inputRow = JarvisTheme.row(context, 8)
        val input = JarvisTheme.input(context, "type command or ask jarvis...")
        val sendBtn = JarvisTheme.button(context, "SEND", accent = true) {
            val cmd = input.text.toString().trim()
            if (cmd.isNotEmpty()) {
                input.setText("")
                appendLine("> $cmd")
                JarvisController.log("CMD", cmd)
                handleLocalCommand(cmd)
            }
        }
        val micBtn = JarvisTheme.button(context, "MIC") {
            toggleLiveVoice()
        }.also { micButton = it }
        val bubbleBtn = JarvisTheme.button(context, "ORB") {
            toggleFloatingBubble()
        }
        inputRow.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = JarvisTheme.dp(context, 4)
        })
        inputRow.addView(bubbleBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = JarvisTheme.dp(context, 4)
        })
        inputRow.addView(micBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = JarvisTheme.dp(context, 4)
        })
        inputRow.addView(sendBtn)
        root.addView(inputRow)

        appendLine("[sys] Phase 2 PTY + Safety + Tool Registry (${toolRegistry.count()} tools) ready")
        appendLine("[sys] ${JarvisPtyRegistry.statusSummary()}")
        appendLine("[tip] Type shell cmd (!ls -la), /tools <prompt>, /audit, /status, /keys, /clear")
        refreshApiBadge()
        JarvisController.addStateListener(stateListener)
        return root
    }

    private fun handleLocalCommand(cmd: String) {
        when {
            cmd.equals("/clear", ignoreCase = true) -> {
                transcriptLines.clear()
                streamText?.text = ""
            }
            cmd.equals("/status", ignoreCase = true) -> {
                val snap = secrets.getSnapshot()
                appendLine("[status] model=${snap.textModel} voice=${snap.voiceName} key=${if (secrets.hasGeminiKey()) "SET" else "MISSING"} cwd=${JarvisPtyBridge.currentDir}")
            }
            cmd.equals("/audit", ignoreCase = true) -> appendLine(auditLog.formatRecent(12))
            cmd.equals("/keys", ignoreCase = true) -> navigateTo(5)
            cmd.startsWith("/tools ") -> {
                val q = cmd.removePrefix("/tools ").trim()
                val groups = toolRegistry.selectGroupsForPrompt(q)
                val schemas = toolRegistry.getFunctionDeclarationsForPrompt(q)
                appendLine("[dynamic-load] groups=$groups · loaded=${schemas.length()}/${toolRegistry.count()} tool schemas")
            }
            cmd.equals("/help", ignoreCase = true) -> appendLine("[help] !<cmd> run bash · /tools <q> · /audit · /status · /keys · /clear")
            cmd.startsWith("!") -> {
                val shellCmd = cmd.removePrefix("!").trim()
                if (shellCmd.isNotEmpty()) {
                    JarvisController.setState(JarvisState.RUNNING, shellCmd.take(24))
                    scope.launch {
                        val r = JarvisPtyBridge.runCommand(shellCmd)
                        auditLog.record("run_cmd", shellCmd, r.exitCode, r.stdout.take(140))
                        memoryStore.recordCommandContext("$shellCmd -> exit=${r.exitCode}")
                        appendLine("[exit=${r.exitCode} · ${r.durationMs}ms]\n${r.stdout}")
                        JarvisController.setState(JarvisState.IDLE, "exit=${r.exitCode}")
                    }
                }
            }
            else -> {
                val groups = toolRegistry.selectGroupsForPrompt(cmd)
                appendLine("[router] matched tool groups: $groups (prefix with ! to execute directly in bash)")
            }
        }
    }

    private fun appendLine(line: String) {
        if (transcriptLines.size >= maxMessages) transcriptLines.removeFirst()
        transcriptLines.addLast(secrets.redact(line))
        streamText?.text = transcriptLines.joinToString("\n")
        streamScroll?.post { streamScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun refreshApiBadge() {
        val ok = secrets.hasGeminiKey()
        apiChip?.text = if (ok) "KEY: ENCRYPTED" else "KEY: MISSING"
        apiChip?.setTextColor(if (ok) JarvisTheme.ACCENT else JarvisTheme.WARN)
        apiChip?.background = JarvisTheme.boxDrawable(
            if (ok) JarvisTheme.ACCENT_DIM else JarvisTheme.BG,
            if (ok) JarvisTheme.ACCENT else JarvisTheme.BORDER,
            ctx = context
        )
    }

    override fun onResume() {
        refreshApiBadge()
    }

    override fun onPause() {
        orbView?.stopAnim()
    }

    private fun toggleLiveVoice() {
        val existing = liveClient
        if (existing != null && existing.isConnected()) {
            existing.stop()
            micButton?.text = "MIC"
            appendLine("[voice] Disconnected.")
            return
        }
        if (!JarvisDiagnostics.isMicGranted(context)) {
            appendLine("[voice] RECORD_AUDIO missing — grant it in CFG -> Setup Wizard.")
            return
        }
        val client = existing ?: GeminiLiveClient(
            context = context,
            secrets = secrets,
            toolRegistry = toolRegistry,
            auditLog = auditLog,
            scope = scope,
            onTranscript = { who, text -> streamText?.post { appendLine("[$who] $text") } }
        ).also { liveClient = it }
        client.start()
        micButton?.text = "STOP"
    }

    private fun toggleFloatingBubble() {
        if (!JarvisDiagnostics.isOverlayGranted(context)) {
            appendLine("[orb] SYSTEM_ALERT_WINDOW missing — grant it in PHONE -> Layer 1.")
            return
        }
        val intent = Intent(context, JarvisBubbleService::class.java)
        if (JarvisBubbleService.isRunning) {
            context.stopService(intent)
            appendLine("[orb] Floating bubble stopped.")
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            appendLine("[orb] Floating bubble started.")
        }
    }

    override fun onEmergencyStop() {
        liveClient?.stop()
        micButton?.text = "MIC"
        appendLine("[KILL] Emergency Stop triggered — voice/bubble/PTY hooks cleared.")
        orbView?.setActive(false)
    }

    override fun onDestroy() {
        liveClient?.stop()
        JarvisController.removeStateListener(stateListener)
        orbView?.stopAnim()
    }

    private class MinimalOrbView(ctx: Context) : View(ctx) {
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = JarvisTheme.dp(ctx, 2).toFloat()
            color = JarvisTheme.ACCENT
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = JarvisTheme.ACCENT_DIM
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = JarvisTheme.ACCENT
        }
        private var pulse = 0f
        private var animator: ValueAnimator? = null
        private var active = false

        fun setActive(isActive: Boolean) {
            if (active == isActive) return
            active = isActive
            if (active) startAnim() else stopAnim()
        }

        private fun startAnim() {
            stopAnim()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1400L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                addUpdateListener {
                    pulse = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stopAnim() {
            animator?.cancel()
            animator = null
            pulse = 0f
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val baseR = minOf(cx, cy) * 0.62f
            val outerR = baseR + pulse * minOf(cx, cy) * 0.25f
            canvas.drawCircle(cx, cy, baseR, corePaint)
            ringPaint.alpha = if (active) (160 + (pulse * 95).toInt()) else 110
            canvas.drawCircle(cx, cy, outerR, ringPaint)
            canvas.drawCircle(cx, cy, JarvisTheme.dp(context, 4).toFloat(), dotPaint)
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            stopAnim()
        }
    }
}
