package com.termuxultra.jarvis.ui.sections

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.termuxultra.jarvis.mcp.McpServerConfig
import com.termuxultra.jarvis.mcp.McpSkillsManager
import com.termuxultra.jarvis.ui.JarvisTheme

/**
 * Section 3: MCP & Skills Hub (Phase 4).
 * Full stdio/SSE MCP config manager + live logs + modular JSON/Markdown Skills library.
 */
class McpSkillsSection(private val context: Context) : JarvisSection {

    override val tabLabel = "MCP"
    override val title = "MCP & SKILLS HUB"

    private val manager = McpSkillsManager(context)
    private var mcpView: TextView? = null
    private var skillsView: TextView? = null
    private var logsView: TextView? = null

    override fun createView(): View {
        val (scroll, col) = JarvisTheme.scrollColumn(context)

        col.addView(JarvisTheme.sectionHeader(context, "MCP Servers (stdio / SSE)"))
        val mcpCard = JarvisTheme.card(context, accentBorder = true)
        mcpView = JarvisTheme.monoText(context, "", 10.5f, JarvisTheme.TEXT)
        mcpCard.addView(mcpView)
        val mRow = JarvisTheme.row(context, 8)
        mRow.addView(
            JarvisTheme.button(context, "ADD SERVER", accent = true) { showAddServerDialog() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = JarvisTheme.dp(context, 4) }
        )
        mRow.addView(JarvisTheme.button(context, "REFRESH") { refreshAll() })
        mcpCard.addView(mRow)
        col.addView(mcpCard)

        col.addView(JarvisTheme.sectionHeader(context, "MCP Logs / Output"))
        val lCard = JarvisTheme.card(context)
        logsView = JarvisTheme.monoText(context, "Add/start a server to inspect logs.", 10f, JarvisTheme.MUTED)
        lCard.addView(logsView)
        col.addView(lCard)

        col.addView(JarvisTheme.sectionHeader(context, "Local Skills (~/.termux/jarvis/skills/)"))
        val skillsCard = JarvisTheme.card(context)
        skillsView = JarvisTheme.monoText(context, "", 10.5f, JarvisTheme.TEXT)
        skillsCard.addView(skillsView)
        val sRow = JarvisTheme.row(context, 8)
        sRow.addView(
            JarvisTheme.button(context, "NEW SKILL", accent = true) { showAddSkillDialog() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = JarvisTheme.dp(context, 4) }
        )
        sRow.addView(JarvisTheme.button(context, "RELOAD") { refreshAll() })
        skillsCard.addView(sRow)
        col.addView(skillsCard)

        refreshAll()
        return scroll
    }

    private fun showAddServerDialog() {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = JarvisTheme.dp(context, 14)
            setPadding(p, p, p, p)
        }
        val idIn = JarvisTheme.input(context, "id (e.g. fs-mcp)")
        val trIn = JarvisTheme.input(context, "transport: stdio or sse").apply { setText("stdio") }
        val targetIn = JarvisTheme.input(context, "command or SSE URL")
        box.addView(idIn)
        box.addView(trIn)
        box.addView(targetIn)

        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Add MCP Server")
            .setView(box)
            .setPositiveButton("SAVE & START") { _, _ ->
                val id = idIn.text.toString().trim()
                val target = targetIn.text.toString().trim()
                if (id.isNotEmpty() && target.isNotEmpty()) {
                    manager.addServer(McpServerConfig(id, trIn.text.toString().trim().ifBlank { "stdio" }, target))
                    val res = manager.startServer(id)
                    logsView?.text = res.getOrElse { "ERR: ${it.message}" }
                    refreshAll()
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun showAddSkillDialog() {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = JarvisTheme.dp(context, 14)
            setPadding(p, p, p, p)
        }
        val nameIn = JarvisTheme.input(context, "skill filename (e.g. deploy.md)")
        val bodyIn = JarvisTheme.input(context, "Markdown or JSON skill instructions...", multiLine = true)
        box.addView(nameIn)
        box.addView(bodyIn)

        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Create Local Skill")
            .setView(box)
            .setPositiveButton("SAVE") { _, _ ->
                val n = nameIn.text.toString().trim()
                if (n.isNotEmpty()) {
                    val f = manager.createSkill(n, bodyIn.text.toString())
                    logsView?.text = "Created skill: ${f.absolutePath}"
                    refreshAll()
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun refreshAll() {
        val servers = manager.listServers()
        mcpView?.text = if (servers.isEmpty()) "No MCP servers configured yet."
        else servers.joinToString("\n") { "[${it.transport.uppercase()}] ${it.id} -> ${it.target}" }

        val skills = manager.listSkills()
        skillsView?.text = if (skills.isEmpty()) "No .json/.md skills yet in:\n${manager.skillsDir.absolutePath}"
        else skills.joinToString("\n") { "[${it.type}] ${it.name} (${it.sizeBytes}B)" }
    }

    override fun onResume() {
        refreshAll()
    }
}
