package com.termuxultra.jarvis.ui.sections

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.termuxultra.jarvis.core.JarvisDiagnostics
import com.termuxultra.jarvis.phone.JarvisNotificationListener
import com.termuxultra.jarvis.phone.PhoneControlTools
import com.termuxultra.jarvis.ui.JarvisTheme

/**
 * Section 5: Phone & System Control.
 * Real live status dashboard for all 4 control layers:
 * 1) Android Intents  2) Shizuku  3) AccessibilityService  4) NotificationListenerService
 */
class PhoneControlSection(private val context: Context) : JarvisSection {

    override val tabLabel = "PHONE"
    override val title = "PHONE & SYSTEM CONTROL"

    private var layersContainer: LinearLayout? = null

    override fun createView(): View {
        val (scroll, col) = JarvisTheme.scrollColumn(context)

        col.addView(JarvisTheme.sectionHeader(context, "4-Layer Control Architecture"))
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }.also { layersContainer = it }
        col.addView(container)

        val refreshRow = JarvisTheme.row(context, 4)
        refreshRow.addView(JarvisTheme.button(context, "REFRESH STATUS", accent = true) { renderLayers() })
        col.addView(refreshRow)

        col.addView(JarvisTheme.sectionHeader(context, "Quick Device Controls"))
        val quickCard = JarvisTheme.card(context)
        val outText = JarvisTheme.monoText(context, PhoneControlTools.getDeviceSnapshot(context), 10.5f, JarvisTheme.MUTED)
        quickCard.addView(outText)
        val qRow = JarvisTheme.row(context, 8)
        qRow.addView(
            JarvisTheme.button(context, "TORCH") { outText.text = PhoneControlTools.toggleFlashlight(context) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = JarvisTheme.dp(context, 4) }
        )
        qRow.addView(
            JarvisTheme.button(context, "VOL-") { outText.text = PhoneControlTools.adjustVolume(context, -1) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = JarvisTheme.dp(context, 4) }
        )
        qRow.addView(
            JarvisTheme.button(context, "VOL+") { outText.text = PhoneControlTools.adjustVolume(context, +1) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = JarvisTheme.dp(context, 4) }
        )
        qRow.addView(
            JarvisTheme.button(context, "NOTIFS") {
                val nls = JarvisNotificationListener.instance
                outText.text = nls?.listRecentSanitized(8) ?: "NotificationListener not active."
            }
        )
        quickCard.addView(qRow)
        col.addView(quickCard)

        renderLayers()
        return scroll
    }

    private fun renderLayers() {
        val c = layersContainer ?: return
        c.removeAllViews()

        val shizukuInstalled = JarvisDiagnostics.isShizukuInstalled(context)
        val a11yEnabled = JarvisDiagnostics.isAccessibilityEnabled(context)
        val notifListenerEnabled = JarvisDiagnostics.isNotificationListenerEnabled(context)
        val overlayEnabled = JarvisDiagnostics.isOverlayGranted(context)
        val micEnabled = JarvisDiagnostics.isMicGranted(context)

        addLayerCard(
            c,
            title = "LAYER 1 // ANDROID INTENTS",
            ok = true,
            badge = "READY",
            detail = "Open apps, dialer, SMS, alarms, timers, clipboard, share.\nMIC=${yn(micEnabled)} · OVERLAY=${yn(overlayEnabled)}",
            actionLabel = if (!overlayEnabled) "GRANT OVERLAY" else "APP SETTINGS"
        ) {
            if (!overlayEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                safeStart(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
            } else {
                safeStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
            }
        }

        addLayerCard(
            c,
            title = "LAYER 2 // SHIZUKU (PRIVILEGED)",
            ok = shizukuInstalled,
            badge = if (shizukuInstalled) "INSTALLED" else "MISSING",
            detail = if (shizukuInstalled)
                "Shizuku package detected. Phase 4 binds binder for silent APK install & shell."
            else
                "Optional: install Shizuku for privileged system actions without root.",
            actionLabel = if (shizukuInstalled) "OPEN SHIZUKU" else "SYSTEM APPS"
        ) {
            val launch = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            safeStart(launch ?: Intent(Settings.ACTION_APPLICATION_SETTINGS))
        }

        addLayerCard(
            c,
            title = "LAYER 3 // ACCESSIBILITY SERVICE",
            ok = a11yEnabled,
            badge = if (a11yEnabled) "ENABLED" else "OFF",
            detail = "UI node tree, tap, swipe, scroll, type, back/home/recents.\nService implementation attaches in Phase 4.",
            actionLabel = "OPEN A11Y SETTINGS"
        ) {
            safeStart(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        addLayerCard(
            c,
            title = "LAYER 4 // NOTIFICATION LISTENER",
            ok = notifListenerEnabled,
            badge = if (notifListenerEnabled) "ENABLED" else "OFF",
            detail = "Read incoming notifications and send RemoteInput replies.\nService implementation attaches in Phase 4.",
            actionLabel = "OPEN NOTIF ACCESS"
        ) {
            safeStart(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    private fun addLayerCard(
        parent: LinearLayout,
        title: String,
        ok: Boolean,
        badge: String,
        detail: String,
        actionLabel: String,
        onAction: () -> Unit
    ) {
        val card = JarvisTheme.card(context, accentBorder = ok)
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        topRow.addView(
            JarvisTheme.monoText(context, title, 11f, JarvisTheme.TEXT, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        topRow.addView(JarvisTheme.chip(context, badge, ok))
        card.addView(topRow)

        val d = JarvisTheme.monoText(context, detail, 10.5f, JarvisTheme.MUTED).apply {
            setPadding(0, JarvisTheme.dp(context, 6), 0, JarvisTheme.dp(context, 6))
        }
        card.addView(d)
        card.addView(JarvisTheme.button(context, actionLabel, accent = !ok, onClick = onAction))
        parent.addView(card)
    }

    private fun yn(flag: Boolean): String = if (flag) "OK" else "NO"

    private fun safeStart(intent: Intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    override fun onResume() {
        renderLayers()
    }
}
