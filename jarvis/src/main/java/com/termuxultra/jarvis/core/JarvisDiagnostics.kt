package com.termuxultra.jarvis.core

import android.Manifest
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.File

data class SetupCheckItem(
    val id: String,
    val title: String,
    val granted: Boolean,
    val detail: String,
    val actionLabel: String
)

object JarvisDiagnostics {

    fun isMicGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun isOverlayGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    fun isNotificationsGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(context, "android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isBatteryOptIgnored(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        } else true
    }

    fun isCameraGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains(context.packageName, ignoreCase = true)
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        return flat.split(":").any { raw ->
            val cn = ComponentName.unflattenFromString(raw)
            cn != null && cn.packageName == context.packageName
        }
    }

    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun getMemorySummary(context: Context): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        return if (am != null) {
            am.getMemoryInfo(mi)
            val availMb = mi.availMem / (1024 * 1024)
            val totalMb = mi.totalMem / (1024 * 1024)
            val lowFlag = if (mi.lowMemory) " [LOW]" else ""
            "${availMb}MB free / ${totalMb}MB total$lowFlag"
        } else "unknown"
    }

    fun getStorageSummary(): String {
        return try {
            val path = Environment.getDataDirectory()
            val stat = StatFs(path.path)
            val availGb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)
            val totalGb = (stat.blockCountLong * stat.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)
            String.format("%.1fGB free / %.1fGB total", availGb, totalGb)
        } catch (e: Exception) {
            "unknown"
        }
    }

    fun probeCliBinary(name: String): String {
        val dirs = listOf(
            "/data/data/com.termux/files/usr/bin",
            "/data/data/com.termux/files/home/.local/bin",
            "/system/bin"
        )
        for (d in dirs) {
            val f = File(d, name)
            if (f.exists() && f.canExecute()) return f.absolutePath
        }
        return "missing"
    }

    fun buildHealthReport(context: Context, apiStatus: String, ptyStatus: String): String {
        val abis = Build.SUPPORTED_ABIS.joinToString(",")
        return buildString {
            appendLine("DEVICE   : ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("ANDROID  : ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · ABI=$abis")
            appendLine("RAM      : ${getMemorySummary(context)}")
            appendLine("STORAGE  : ${getStorageSummary()}")
            appendLine("PTY      : $ptyStatus")
            appendLine("API      : $apiStatus")
            appendLine("MIC      : ${if (isMicGranted(context)) "GRANTED" else "DENIED"}")
            appendLine("OVERLAY  : ${if (isOverlayGranted(context)) "GRANTED" else "DENIED"}")
            appendLine("SHIZUKU  : ${if (isShizukuInstalled(context)) "INSTALLED" else "MISSING"}")
            appendLine("A11Y     : ${if (isAccessibilityEnabled(context)) "ENABLED" else "OFF"}")
            appendLine("NOTIF_LS : ${if (isNotificationListenerEnabled(context)) "ENABLED" else "OFF"}")
            appendLine("CLI git  : ${probeCliBinary("git")}")
            appendLine("CLI gh   : ${probeCliBinary("gh")}")
            appendLine("CLI node : ${probeCliBinary("node")}")
            appendLine("CLI python: ${probeCliBinary("python3")}")
            appendLine("CLI agy  : ${probeCliBinary("agy")}")
            appendLine("CLI gemini: ${probeCliBinary("gemini")}")
            appendLine("CLI claude: ${probeCliBinary("claude")}")
        }.trimEnd()
    }
}
