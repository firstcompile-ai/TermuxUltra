package com.termuxultra.jarvis.ui.sections

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.termuxultra.jarvis.cloud.FirebaseStudioManager
import com.termuxultra.jarvis.config.JarvisSecretsStore
import com.termuxultra.jarvis.ui.JarvisTheme

/**
 * Section 4: Cloud & Web Studio (Phase 5).
 * Encrypted Firebase Service Account JSON vault + IAM/API checks + site scaffolding + localhost dev server.
 */
class CloudStudioSection(
    private val context: Context,
    private val secrets: JarvisSecretsStore
) : JarvisSection {

    override val tabLabel = "CLOUD"
    override val title = "CLOUD & WEB STUDIO"

    private val studio = FirebaseStudioManager(secrets)
    private var vaultStatus: TextView? = null
    private var feedbackView: TextView? = null
    private var webStatusView: TextView? = null

    override fun createView(): View {
        val (scroll, col) = JarvisTheme.scrollColumn(context)

        // Encrypted Firebase Vault
        col.addView(JarvisTheme.sectionHeader(context, "Encrypted Firebase Service Account Vault"))
        val vaultCard = JarvisTheme.card(context, accentBorder = true)
        vaultStatus = JarvisTheme.monoText(context, "", 10.5f, JarvisTheme.ACCENT)
        vaultCard.addView(vaultStatus)

        val jsonInput = JarvisTheme.input(context, "Paste Service Account JSON (Keystore encrypted)", multiLine = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = JarvisTheme.dp(context, 8) }
        }
        vaultCard.addView(jsonInput)

        feedbackView = JarvisTheme.monoText(context, "Secrets never written plaintext to git or home dir.", 10f, JarvisTheme.MUTED).apply {
            setPadding(0, JarvisTheme.dp(context, 6), 0, 0)
        }
        vaultCard.addView(feedbackView)

        val btnRow = JarvisTheme.row(context, 8)
        btnRow.addView(
            JarvisTheme.button(context, "ENCRYPT & SAVE", accent = true) {
                val raw = jsonInput.text.toString().trim()
                if (raw.isEmpty()) {
                    feedbackView?.text = "ERR: JSON input is empty"
                    feedbackView?.setTextColor(JarvisTheme.ERR)
                    return@button
                }
                val saved = secrets.setFirebaseServiceAccountJson(raw)
                jsonInput.setText("")
                if (saved) {
                    feedbackView?.text = "OK: Saved in EncryptedSharedPreferences (input wiped)"
                    feedbackView?.setTextColor(JarvisTheme.ACCENT)
                    refreshVault()
                } else {
                    feedbackView?.text = "ERR: Keystore vault unavailable (${secrets.encryptionError})"
                    feedbackView?.setTextColor(JarvisTheme.ERR)
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = JarvisTheme.dp(context, 4) }
        )
        btnRow.addView(JarvisTheme.button(context, "CLEAR", danger = true) {
            secrets.clearFirebaseServiceAccountJson()
            feedbackView?.text = "Cleared encrypted Firebase Service Account JSON"
            feedbackView?.setTextColor(JarvisTheme.WARN)
            refreshVault()
        })
        vaultCard.addView(btnRow)
        col.addView(vaultCard)

        // Web Studio & Localhost Runner
        col.addView(JarvisTheme.sectionHeader(context, "Web Studio & Localhost Dev Server"))
        val webCard = JarvisTheme.card(context)
        val nameIn = JarvisTheme.input(context, "site name (e.g. portfolio)")
        webCard.addView(nameIn)
        webStatusView = JarvisTheme.monoText(context, "Scaffold a site or start localhost server.", 10.5f, JarvisTheme.MUTED).apply {
            setPadding(0, JarvisTheme.dp(context, 6), 0, 0)
        }
        webCard.addView(webStatusView)

        val wRow = JarvisTheme.row(context, 8)
        wRow.addView(
            JarvisTheme.button(context, "SCAFFOLD", accent = true) {
                val res = studio.scaffoldStaticSite(nameIn.text.toString().trim())
                res.onSuccess { d ->
                    webStatusView?.text = "Scaffolded: ${d.absolutePath}"
                    webStatusView?.setTextColor(JarvisTheme.ACCENT)
                }.onFailure { err ->
                    webStatusView?.text = "ERR: ${err.message}"
                    webStatusView?.setTextColor(JarvisTheme.ERR)
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = JarvisTheme.dp(context, 4) }
        )
        wRow.addView(
            JarvisTheme.button(context, "SERVE :8080") {
                val clean = nameIn.text.toString().trim().replace(Regex("[^a-zA-Z0-9_-]"), "-").ifBlank { "jarvis-site" }
                val res = studio.startDevServer("/data/data/com.termux/files/home/jarvis-web/$clean", 8080)
                webStatusView?.text = res.getOrElse { "ERR: ${it.message}" }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = JarvisTheme.dp(context, 4) }
        )
        wRow.addView(JarvisTheme.button(context, "STOP", danger = true) {
            val stopped = studio.stopDevServer()
            webStatusView?.text = if (stopped) "Dev server stopped." else "No dev server running."
        })
        webCard.addView(wRow)
        col.addView(webCard)

        refreshVault()
        return scroll
    }

    private fun refreshVault() {
        val check = studio.inspectVault()
        vaultStatus?.text = buildString {
            appendLine("STATUS   : ${if (check.validJson) "VALID ENCRYPTED SA" else if (check.configured) "INVALID JSON" else "NOT SET"}")
            if (check.projectId.isNotBlank()) appendLine("PROJECT  : ${check.projectId}")
            if (check.clientEmail.isNotBlank()) appendLine("ACCOUNT  : ${check.clientEmail}")
            appendLine("CLI      : ${check.firebaseCliPath}")
            check.warnings.forEach { appendLine("WARN     : $it") }
        }.trimEnd()
    }

    override fun onResume() {
        refreshVault()
    }

    override fun onEmergencyStop() {
        studio.stopDevServer()
        webStatusView?.text = "[KILL] Dev server halted."
    }
}
