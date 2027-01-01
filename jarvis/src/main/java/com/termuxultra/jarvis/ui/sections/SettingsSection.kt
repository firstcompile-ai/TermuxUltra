package com.termuxultra.jarvis.ui.sections

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.termuxultra.jarvis.config.GeminiConnectionTester
import com.termuxultra.jarvis.config.JarvisConfig
import com.termuxultra.jarvis.config.JarvisSecretsStore
import com.termuxultra.jarvis.core.JarvisController
import com.termuxultra.jarvis.core.JarvisDiagnostics
import com.termuxultra.jarvis.core.SetupCheckItem
import com.termuxultra.jarvis.ui.JarvisTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Section 6: Settings, Onboarding & Diagnostics.
 * - Encrypted Gemini API key (Android Keystore / EncryptedSharedPreferences), masked ••••••••
 * - Working Eye Toggle (show/hide)
 * - Real Test API Connection button (status + model + latency ms)
 * - Model selector, Voice selector, Mood preset, Custom Persona / System Prompt editor
 * - Interactive Setup Wizard (step-by-step live permission checks)
 * - Health Diagnostics (RAM, storage, ABI, SDK, API latency, CLI versions)
 * - Encrypted Backup / Restore (passphrase AES-256-GCM; secrets excluded unless confirmed)
 * - Redacted Debug Log Export
 * - One-Tap Emergency Stop / Kill All
 */
class SettingsSection(
    private val context: Context,
    private val secrets: JarvisSecretsStore,
    private val scope: CoroutineScope,
    private val onRequestPermission: (String) -> Unit,
    private val onEmergencyStop: () -> Unit
) : JarvisSection {

    override val tabLabel = "CFG"
    override val title = "SETTINGS & DIAGNOSTICS"

    private var apiKeyInput: EditText? = null
    private var eyeButton: TextView? = null
    private var apiTestResult: TextView? = null
    private var keyVisible = false

    private var modelValueText: TextView? = null
    private var voiceValueText: TextView? = null
    private var moodValueText: TextView? = null
    private var personaInput: EditText? = null
    private var wizardContainer: LinearLayout? = null
    private var healthText: TextView? = null
    private var backupFeedback: TextView? = null

    override fun createView(): View {
        val (scroll, col) = JarvisTheme.scrollColumn(context)

        // 1. Encrypted Gemini API Key
        col.addView(JarvisTheme.sectionHeader(context, "Encrypted Gemini API Key (Keystore)"))
        val keyCard = JarvisTheme.card(context, accentBorder = true)

        if (!secrets.encryptionAvailable) {
            keyCard.addView(
                JarvisTheme.monoText(
                    context,
                    "WARN: EncryptedSharedPreferences unavailable (${secrets.encryptionError})",
                    10.5f,
                    JarvisTheme.ERR
                )
            )
        } else {
            keyCard.addView(
                JarvisTheme.monoText(
                    context,
                    "Vault: AES-256-GCM EncryptedSharedPreferences · masked by default",
                    10.5f,
                    JarvisTheme.MUTED
                )
            )
        }

        val keyRow = JarvisTheme.row(context, 6)
        val keyInput = JarvisTheme.input(context, "•••••••• (paste Gemini API key)", secret = true).apply {
            setText(secrets.getGeminiApiKey())
        }.also { apiKeyInput = it }

        val eyeBtn = JarvisTheme.button(context, "SHOW") { toggleKeyVisibility() }.also { eyeButton = it }

        keyRow.addView(keyInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = JarvisTheme.dp(context, 6)
        })
        keyRow.addView(eyeBtn)
        keyCard.addView(keyRow)

        val keyActions = JarvisTheme.row(context, 6)
        keyActions.addView(
            JarvisTheme.button(context, "SAVE KEY", accent = true) {
                val valKey = keyInput.text.toString().trim()
                if (valKey.isEmpty()) {
                    setTestStatus("ERR: Enter a valid Gemini API key first", JarvisTheme.ERR)
                } else if (secrets.setGeminiApiKey(valKey)) {
                    setTestStatus("OK: Key saved to encrypted Keystore vault", JarvisTheme.ACCENT)
                    JarvisController.log("CFG", "Gemini API key updated (encrypted)")
                    renderWizard()
                } else {
                    setTestStatus("ERR: Failed to write encrypted vault", JarvisTheme.ERR)
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = JarvisTheme.dp(context, 4)
            }
        )
        keyActions.addView(
            JarvisTheme.button(context, "TEST API") { runConnectionTest() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = JarvisTheme.dp(context, 4)
            }
        )
        keyActions.addView(
            JarvisTheme.button(context, "CLEAR", danger = true) {
                secrets.clearGeminiApiKey()
                keyInput.setText("")
                setTestStatus("Cleared encrypted Gemini API key", JarvisTheme.WARN)
                renderWizard()
            }
        )
        keyCard.addView(keyActions)

        val testOut = JarvisTheme.monoText(context, "Status: ${secrets.getLastApiStatus()}", 11f, JarvisTheme.MUTED).apply {
            setPadding(0, JarvisTheme.dp(context, 8), 0, 0)
        }.also { apiTestResult = it }
        keyCard.addView(testOut)
        col.addView(keyCard)

        // 2. Model, Voice, Mood & Persona
        col.addView(JarvisTheme.sectionHeader(context, "Model, Voice & Persona"))
        val cfgCard = JarvisTheme.card(context)
        val snap = secrets.getSnapshot()

        val mv = addPickerRow(cfgCard, "MODEL", snap.textModel) {
            showListPicker("Select Gemini Model", JarvisConfig.AVAILABLE_MODELS) { chosen ->
                secrets.saveSettings(textModel = chosen)
                modelValueText?.text = chosen
                toast("Model: $chosen")
            }
        }.also { modelValueText = it }

        val vv = addPickerRow(cfgCard, "VOICE", snap.voiceName) {
            showListPicker("Select Live Voice", JarvisConfig.AVAILABLE_VOICES) { chosen ->
                secrets.saveSettings(voiceName = chosen)
                voiceValueText?.text = chosen
                toast("Voice: $chosen")
            }
        }.also { voiceValueText = it }

        val mdKeys = JarvisConfig.MOOD_PRESETS.keys.toList()
        val mo = addPickerRow(cfgCard, "MOOD", snap.moodPreset) {
            showListPicker("Select Tone Preset", mdKeys) { chosen ->
                secrets.saveSettings(moodPreset = chosen)
                moodValueText?.text = chosen
                toast("Mood: $chosen")
            }
        }.also { moodValueText = it }

        cfgCard.addView(JarvisTheme.monoText(context, "CUSTOM SYSTEM PROMPT:", 10f, JarvisTheme.MUTED).apply {
            setPadding(0, JarvisTheme.dp(context, 8), 0, JarvisTheme.dp(context, 4))
        })
        val pInput = JarvisTheme.input(context, "System prompt...", multiLine = true).apply {
            setText(snap.systemPrompt)
        }.also { personaInput = it }
        cfgCard.addView(pInput)

        val savePersonaRow = JarvisTheme.row(context, 6)
        savePersonaRow.addView(
            JarvisTheme.button(context, "SAVE PERSONA", accent = true) {
                secrets.saveSettings(systemPrompt = pInput.text.toString().trim())
                toast("Persona saved")
                JarvisController.log("CFG", "Persona prompt updated")
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = JarvisTheme.dp(context, 4)
            }
        )
        savePersonaRow.addView(
            JarvisTheme.button(context, "RESET DEFAULT") {
                pInput.setText(JarvisConfig.DEFAULT_SYSTEM_PROMPT)
                secrets.saveSettings(systemPrompt = JarvisConfig.DEFAULT_SYSTEM_PROMPT)
                toast("Reset to default prompt")
            }
        )
        cfgCard.addView(savePersonaRow)
        col.addView(cfgCard)
        // keep references used
        if (mv.text.isEmpty() && vv.text.isEmpty() && mo.text.isEmpty()) Unit

        // 3. Interactive Setup Wizard
        col.addView(JarvisTheme.sectionHeader(context, "Interactive Setup Wizard"))
        val wCard = JarvisTheme.card(context)
        val wCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }.also { wizardContainer = it }
        wCard.addView(wCol)
        col.addView(wCard)

        // 4. Health Diagnostics
        col.addView(JarvisTheme.sectionHeader(context, "Health Diagnostics"))
        val hCard = JarvisTheme.card(context)
        val ht = JarvisTheme.monoText(context, "Collecting...", 10.5f, JarvisTheme.TEXT).apply {
            setTextIsSelectable(true)
        }.also { healthText = it }
        hCard.addView(ht)
        val hRow = JarvisTheme.row(context, 8)
        hRow.addView(
            JarvisTheme.button(context, "REFRESH DIAG", accent = true) { refreshDiagnostics() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = JarvisTheme.dp(context, 4)
            }
        )
        hRow.addView(JarvisTheme.button(context, "EXPORT LOGS") { exportRedactedLogs() })
        hCard.addView(hRow)
        col.addView(hCard)

        // 5. Encrypted Backup & Restore
        col.addView(JarvisTheme.sectionHeader(context, "Encrypted Backup & Restore"))
        val bCard = JarvisTheme.card(context)
        val bRow = JarvisTheme.row(context, 0)
        bRow.addView(
            JarvisTheme.button(context, "EXPORT BACKUP") { showBackupDialog(isExport = true) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = JarvisTheme.dp(context, 4)
            }
        )
        bRow.addView(
            JarvisTheme.button(context, "RESTORE BACKUP") { showBackupDialog(isExport = false) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        bCard.addView(bRow)
        val bf = JarvisTheme.monoText(context, "AES-256-GCM PBKDF2 passphrase envelope. Secrets excluded unless confirmed.", 10.5f, JarvisTheme.MUTED).apply {
            setPadding(0, JarvisTheme.dp(context, 6), 0, 0)
        }.also { backupFeedback = it }
        bCard.addView(bf)
        col.addView(bCard)

        // 6. One-Tap Emergency Stop / Kill All
        col.addView(JarvisTheme.sectionHeader(context, "Emergency Control"))
        val kCard = JarvisTheme.card(context)
        kCard.addView(JarvisTheme.button(context, "EMERGENCY STOP / KILL ALL", danger = true) {
            onEmergencyStop()
        })
        kCard.addView(
            JarvisTheme.monoText(
                context,
                "Immediately halts voice session, floating bubble jobs, and active PTY processes.",
                10.5f,
                JarvisTheme.MUTED
            ).apply { setPadding(0, JarvisTheme.dp(context, 6), 0, 0) }
        )
        col.addView(kCard)

        renderWizard()
        refreshDiagnostics()
        return scroll
    }

    private fun toggleKeyVisibility() {
        val input = apiKeyInput ?: return
        keyVisible = !keyVisible
        val sel = input.selectionEnd.coerceAtLeast(0)
        input.inputType = if (keyVisible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        input.typeface = android.graphics.Typeface.MONOSPACE
        input.setSelection(minOf(sel, input.text.length))
        eyeButton?.text = if (keyVisible) "HIDE" else "SHOW"
    }

    private fun runConnectionTest() {
        val typedKey = apiKeyInput?.text?.toString()?.trim().orEmpty()
        val keyToTest = typedKey.ifBlank { secrets.getGeminiApiKey() }
        val model = secrets.getSnapshot().textModel
        setTestStatus("Testing $model ...", JarvisTheme.WARN)

        scope.launch {
            val result = GeminiConnectionTester.test(keyToTest, model)
            secrets.recordApiTestResult(result)
            if (result.ok) {
                setTestStatus(
                    "OK · ${result.modelId} (${result.displayName}) · ${result.latencyMs}ms",
                    JarvisTheme.ACCENT
                )
                JarvisController.log("API_TEST", "OK ${result.modelId} ${result.latencyMs}ms")
            } else {
                setTestStatus(
                    "FAIL (${result.statusCode}) · ${result.latencyMs}ms · ${result.message}",
                    JarvisTheme.ERR
                )
                JarvisController.log("API_TEST", "FAIL ${result.statusCode}: ${result.message}")
            }
            refreshDiagnostics()
        }
    }

    private fun setTestStatus(msg: String, color: Int) {
        apiTestResult?.post {
            apiTestResult?.text = msg
            apiTestResult?.setTextColor(color)
        }
    }

    private fun addPickerRow(parent: LinearLayout, label: String, value: String, onClick: () -> Unit): TextView {
        val row = JarvisTheme.row(context, 4)
        row.addView(
            JarvisTheme.monoText(context, label, 10.5f, JarvisTheme.MUTED, bold = true),
            LinearLayout.LayoutParams(JarvisTheme.dp(context, 64), ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        val valView = JarvisTheme.monoText(context, value, 11.5f, JarvisTheme.ACCENT).apply {
            background = JarvisTheme.boxDrawable(JarvisTheme.BG, JarvisTheme.BORDER, ctx = context)
            setPadding(JarvisTheme.dp(context, 8), JarvisTheme.dp(context, 6), JarvisTheme.dp(context, 8), JarvisTheme.dp(context, 6))
            setOnClickListener { onClick() }
        }
        row.addView(valView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        parent.addView(row)
        return valView
    }

    private fun showListPicker(title: String, items: List<String>, onSelect: (String) -> Unit) {
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setItems(items.toTypedArray()) { _, which -> onSelect(items[which]) }
            .show()
    }

    private fun renderWizard() {
        val c = wizardContainer ?: return
        c.removeAllViews()

        val checks = listOf(
            SetupCheckItem("api", "Gemini API Key", secrets.hasGeminiKey(), "Encrypted Keystore vault", "SET ABOVE"),
            SetupCheckItem("mic", "Microphone (RECORD_AUDIO)", JarvisDiagnostics.isMicGranted(context), "Required for Gemini Live voice", "GRANT"),
            SetupCheckItem("overlay", "Floating Overlay", JarvisDiagnostics.isOverlayGranted(context), "Persistent draggable bubble", "OPEN"),
            SetupCheckItem("notif", "Notifications", JarvisDiagnostics.isNotificationsGranted(context), "Foreground service & progress", "GRANT"),
            SetupCheckItem("batt", "Battery Opt Exempt", JarvisDiagnostics.isBatteryOptIgnored(context), "Prevent Android 16 bg kill", "OPEN"),
            SetupCheckItem("shizuku", "Shizuku (optional)", JarvisDiagnostics.isShizukuInstalled(context), "Privileged shell/APK install", "CHECK"),
            SetupCheckItem("a11y", "Accessibility (optional)", JarvisDiagnostics.isAccessibilityEnabled(context), "UI automation layer", "OPEN"),
            SetupCheckItem("nls", "Notif Listener (optional)", JarvisDiagnostics.isNotificationListenerEnabled(context), "Read/reply notifications", "OPEN")
        )

        checks.forEachIndexed { idx, item ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, JarvisTheme.dp(context, 5), 0, JarvisTheme.dp(context, 5))
            }
            val marker = if (item.granted) "[OK]" else "[  ]"
            val labelCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            labelCol.addView(JarvisTheme.monoText(context, "$marker ${item.title}", 11f, if (item.granted) JarvisTheme.ACCENT else JarvisTheme.TEXT, bold = item.granted))
            labelCol.addView(JarvisTheme.monoText(context, item.detail, 9.5f, JarvisTheme.MUTED))
            row.addView(labelCol)

            if (!item.granted && item.id != "api") {
                row.addView(JarvisTheme.button(context, item.actionLabel) { handleWizardAction(item.id) })
            }
            c.addView(row)
            if (idx < checks.lastIndex) c.addView(JarvisTheme.hairline(context))
        }
    }

    private fun handleWizardAction(id: String) {
        when (id) {
            "mic" -> onRequestPermission(android.Manifest.permission.RECORD_AUDIO)
            "notif" -> if (Build.VERSION.SDK_INT >= 33) onRequestPermission("android.permission.POST_NOTIFICATIONS")
            "overlay" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                safeStart(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
            }
            "batt" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                safeStart(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
            }
            "a11y" -> safeStart(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "nls" -> safeStart(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            "shizuku" -> toast("Install Shizuku app for privileged Layer 2 control")
        }
    }

    private fun refreshDiagnostics() {
        healthText?.text = JarvisDiagnostics.buildHealthReport(
            context = context,
            apiStatus = secrets.getLastApiStatus(),
            ptyStatus = com.termuxultra.jarvis.pty.JarvisPtyRegistry.statusSummary()
        )
    }

    private fun exportRedactedLogs() {
        val report = buildString {
            appendLine("=== JARVIS REDACTED DEBUG LOG ===")
            appendLine(JarvisDiagnostics.buildHealthReport(context, secrets.getLastApiStatus(), "Phase 1 shell"))
            appendLine("--- RING BUFFER ---")
            appendLine(secrets.redact(JarvisController.getRedactedLogs()))
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("jarvis_redacted_log", report))
        toast("Redacted debug log copied to clipboard")
    }

    private fun showBackupDialog(isExport: Boolean) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = JarvisTheme.dp(context, 16)
            setPadding(p, p, p, p)
        }
        val passInput = JarvisTheme.input(context, "Passphrase (min 6 chars)", secret = true)
        container.addView(passInput)

        val payloadInput = if (!isExport) {
            JarvisTheme.input(context, "Paste encrypted backup JSON envelope", multiLine = true).also {
                it.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = JarvisTheme.dp(context, 8) }
                container.addView(it)
            }
        } else null

        val includeSecretsBox = android.widget.CheckBox(context).apply {
            text = if (isExport) "Include encrypted API keys & Firebase vault" else "Restore secrets from backup"
            isChecked = false
            setTextColor(JarvisTheme.TEXT)
        }
        container.addView(includeSecretsBox)

        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (isExport) "Export Encrypted Backup" else "Restore Encrypted Backup")
            .setView(container)
            .setPositiveButton(if (isExport) "ENCRYPT & COPY" else "DECRYPT & RESTORE") { _, _ ->
                val pass = passInput.text.toString()
                if (pass.length < 6) {
                    backupFeedback?.text = "ERR: Passphrase must be >= 6 chars"
                    backupFeedback?.setTextColor(JarvisTheme.ERR)
                    return@setPositiveButton
                }
                if (isExport) {
                    try {
                        val blob = secrets.exportEncryptedBackup(pass, includeSecretsBox.isChecked)
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("jarvis_encrypted_backup", blob))
                        backupFeedback?.text = "OK: Encrypted backup copied (${blob.length} chars)"
                        backupFeedback?.setTextColor(JarvisTheme.ACCENT)
                    } catch (e: Exception) {
                        backupFeedback?.text = "ERR: ${e.message}"
                        backupFeedback?.setTextColor(JarvisTheme.ERR)
                    }
                } else {
                    val res = secrets.importEncryptedBackup(
                        payloadInput?.text?.toString().orEmpty(),
                        pass,
                        includeSecretsBox.isChecked
                    )
                    res.onSuccess { msg ->
                        backupFeedback?.text = "OK: $msg"
                        backupFeedback?.setTextColor(JarvisTheme.ACCENT)
                        apiKeyInput?.setText(secrets.getGeminiApiKey())
                        val s = secrets.getSnapshot()
                        modelValueText?.text = s.textModel
                        voiceValueText?.text = s.voiceName
                        moodValueText?.text = s.moodPreset
                        personaInput?.setText(s.systemPrompt)
                        renderWizard()
                    }.onFailure { err ->
                        backupFeedback?.text = "ERR: Decrypt failed (${err.message})"
                        backupFeedback?.setTextColor(JarvisTheme.ERR)
                    }
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun safeStart(intent: Intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
            toast("Unable to open Android settings screen")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        renderWizard()
        refreshDiagnostics()
    }
}
