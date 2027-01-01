package com.termuxultra.jarvis.ui

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.termuxultra.jarvis.audit.JarvisAuditLog
import com.termuxultra.jarvis.config.JarvisSecretsStore
import com.termuxultra.jarvis.core.JarvisController
import com.termuxultra.jarvis.core.JarvisState
import com.termuxultra.jarvis.memory.JarvisMemoryStore
import com.termuxultra.jarvis.pty.JarvisPtyBridge
import com.termuxultra.jarvis.tools.JarvisToolRegistry
import com.termuxultra.jarvis.ui.sections.CloudStudioSection
import com.termuxultra.jarvis.ui.sections.HomeSection
import com.termuxultra.jarvis.ui.sections.JarvisSection
import com.termuxultra.jarvis.ui.sections.McpSkillsSection
import com.termuxultra.jarvis.ui.sections.PhoneControlSection
import com.termuxultra.jarvis.ui.sections.SettingsSection
import com.termuxultra.jarvis.ui.sections.TerminalSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Pure #000000 minimal host Activity for the dedicated JARVIS subsystem.
 * Lazy-initializes each of the 6 section views on first visit to stay well within
 * the 4 GB RAM ARM64 budget.
 */
class JarvisActivity : AppCompatActivity() {

    private lateinit var secrets: JarvisSecretsStore
    private lateinit var scope: CoroutineScope
    private lateinit var sections: List<JarvisSection>
    private lateinit var sectionViews: Array<View?>
    private lateinit var tabViews: Array<TextView>

    private lateinit var contentFrame: FrameLayout
    private lateinit var headerTitle: TextView
    private lateinit var headerDot: TextView

    private var activeIndex = -1

    private val stateListener: (JarvisState, String) -> Unit = { state, _ ->
        headerDot.post {
            headerDot.text = "● ${state.label}"
            headerDot.setTextColor(
                when (state) {
                    JarvisState.ERROR -> JarvisTheme.ERR
                    JarvisState.CONFIRM -> JarvisTheme.WARN
                    JarvisState.IDLE -> JarvisTheme.MUTED
                    else -> JarvisTheme.ACCENT
                }
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = JarvisTheme.BG
        window.navigationBarColor = JarvisTheme.BG

        secrets = JarvisSecretsStore(applicationContext)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val auditLog = JarvisAuditLog(applicationContext)
        val memoryStore = JarvisMemoryStore(applicationContext)
        val toolRegistry = JarvisToolRegistry(auditLog, applicationContext)
        JarvisPtyBridge.ensureKillHook()

        sections = listOf(
            HomeSection(this, secrets, scope, toolRegistry, auditLog, memoryStore) { idx -> selectTab(idx) },
            TerminalSection(this, scope, auditLog),
            McpSkillsSection(this),
            CloudStudioSection(this, secrets),
            PhoneControlSection(this),
            SettingsSection(
                context = this,
                secrets = secrets,
                scope = scope,
                onRequestPermission = { perm ->
                    ActivityCompat.requestPermissions(this, arrayOf(perm), REQ_PERM)
                },
                onEmergencyStop = { triggerEmergencyStop() }
            )
        )
        sectionViews = arrayOfNulls(sections.size)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(JarvisTheme.BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top minimal header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(JarvisTheme.BG)
            setPadding(
                JarvisTheme.dp(this@JarvisActivity, 10),
                JarvisTheme.dp(this@JarvisActivity, 8),
                JarvisTheme.dp(this@JarvisActivity, 10),
                JarvisTheme.dp(this@JarvisActivity, 8)
            )
        }

        header.addView(JarvisTheme.button(this, "<") { finish() })

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(JarvisTheme.dp(this@JarvisActivity, 10), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(JarvisTheme.monoText(this, "JARVIS", 13f, JarvisTheme.ACCENT, bold = true))
        headerTitle = JarvisTheme.monoText(this, "COMMAND CENTER", 9.5f, JarvisTheme.MUTED)
        titleCol.addView(headerTitle)
        header.addView(titleCol)

        headerDot = JarvisTheme.monoText(this, "● IDLE", 10f, JarvisTheme.MUTED, bold = true).apply {
            setPadding(0, 0, JarvisTheme.dp(this@JarvisActivity, 10), 0)
        }
        header.addView(headerDot)

        header.addView(JarvisTheme.button(this, "KILL", danger = true) { triggerEmergencyStop() })
        root.addView(header)
        root.addView(JarvisTheme.hairline(this))

        // Main lazy content frame
        contentFrame = FrameLayout(this).apply {
            setBackgroundColor(JarvisTheme.BG)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(contentFrame)

        // Bottom hairline + 6-section tab bar
        root.addView(JarvisTheme.hairline(this))
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(JarvisTheme.BG)
            setPadding(
                JarvisTheme.dp(this@JarvisActivity, 4),
                JarvisTheme.dp(this@JarvisActivity, 6),
                JarvisTheme.dp(this@JarvisActivity, 4),
                JarvisTheme.dp(this@JarvisActivity, 6)
            )
        }
        tabViews = Array(sections.size) { idx ->
            JarvisTheme.monoText(this, sections[idx].tabLabel, 10.5f, JarvisTheme.MUTED, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, JarvisTheme.dp(this@JarvisActivity, 8), 0, JarvisTheme.dp(this@JarvisActivity, 8))
                isClickable = true
                isFocusable = true
                setOnClickListener { selectTab(idx) }
            }.also { tv ->
                tabBar.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
        }
        root.addView(tabBar)

        setContentView(root)
        JarvisController.addStateListener(stateListener)

        val initialTab = intent.getIntExtra(EXTRA_TAB, 0).coerceIn(0, sections.lastIndex)
        selectTab(initialTab)
    }

    private fun selectTab(index: Int) {
        if (index == activeIndex || index !in sections.indices) return
        if (activeIndex in sections.indices) {
            sections[activeIndex].onPause()
            sectionViews[activeIndex]?.visibility = View.GONE
        }

        var v = sectionViews[index]
        if (v == null) {
            v = sections[index].createView()
            sectionViews[index] = v
            contentFrame.addView(
                v,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        } else {
            v.visibility = View.VISIBLE
            sections[index].onResume()
        }

        activeIndex = index
        headerTitle.text = sections[index].title

        tabViews.forEachIndexed { idx, tv ->
            val selected = idx == index
            tv.setTextColor(if (selected) JarvisTheme.ACCENT else JarvisTheme.MUTED)
            tv.background = if (selected) {
                JarvisTheme.boxDrawable(JarvisTheme.ACCENT_DIM, JarvisTheme.ACCENT, 1, 2, this)
            } else {
                null
            }
        }
    }

    private fun triggerEmergencyStop() {
        val hooks = JarvisController.emergencyStop()
        sections.forEach { it.onEmergencyStop() }
        Toast.makeText(this, "Emergency Stop fired ($hooks hooks)", Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        if (activeIndex in sections.indices) {
            sections[activeIndex].onResume()
        }
    }

    override fun onPause() {
        super.onPause()
        if (activeIndex in sections.indices) {
            sections[activeIndex].onPause()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            Toast.makeText(this, if (granted) "Permission granted" else "Permission denied", Toast.LENGTH_SHORT).show()
            if (activeIndex in sections.indices) sections[activeIndex].onResume()
        }
    }

    override fun onDestroy() {
        JarvisController.removeStateListener(stateListener)
        sections.forEach { it.onDestroy() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TAB = "jarvis_tab"
        private const val REQ_PERM = 7401
    }
}
