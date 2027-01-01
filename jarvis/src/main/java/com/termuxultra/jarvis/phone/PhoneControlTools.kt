package com.termuxultra.jarvis.phone

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import com.termuxultra.jarvis.core.JarvisDiagnostics
import com.termuxultra.jarvis.safety.JarvisSafetyGuard
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Layer 1 (Android Intents) + device utility controls + Shizuku probe + safe web fetch.
 * Handles missing permissions/hardware gracefully with inline status strings (never crashes).
 */
object PhoneControlTools {

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var torchOn = false

    fun openApp(context: Context, packageName: String): String {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: return "App not found: $packageName"
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "Opened $packageName"
        } catch (e: Exception) {
            "Failed to open $packageName: ${e.message}"
        }
    }

    fun setClipboard(context: Context, text: String): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return "Clipboard unavailable"
        cm.setPrimaryClip(ClipData.newPlainText("jarvis", text))
        return "Copied ${text.length} chars to clipboard"
    }

    fun getClipboard(context: Context): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        return cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
    }

    fun toggleFlashlight(context: Context, enable: Boolean? = null): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return "Flashlight requires Android 6+"
        val target = enable ?: !torchOn
        return try {
            val cam = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cam.cameraIdList.firstOrNull() ?: return "No camera flash available"
            cam.setTorchMode(id, target)
            torchOn = target
            "Flashlight ${if (target) "ON" else "OFF"}"
        } catch (e: Exception) {
            "Flashlight error: ${e.message}"
        }
    }

    fun adjustVolume(context: Context, deltaSteps: Int): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "AudioManager unavailable"
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val next = (cur + deltaSteps).coerceIn(0, max)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
        return "Media volume: $next / $max"
    }

    fun setAlarm(context: Context, hour: Int, minute: Int, label: String): String {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Alarm intent launched for %02d:%02d".format(hour, minute)
        } catch (e: Exception) {
            "Alarm error: ${e.message}"
        }
    }

    fun dialNumber(context: Context, number: String): String {
        return try {
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Opened dialer for $number"
        } catch (e: Exception) {
            "Dialer error: ${e.message}"
        }
    }

    fun getBatteryInfo(context: Context): String {
        val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return "Battery info unavailable"
        val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val pct = if (scale > 0) (level * 100) / scale else -1
        val tempC = status.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
        val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        return "Battery: $pct% · ${tempC}°C · ${if (plugged) "Charging" else "Discharging"}"
    }

    fun getDeviceSnapshot(context: Context): String =
        "${getBatteryInfo(context)}\nRAM: ${JarvisDiagnostics.getMemorySummary(context)}\nStorage: ${JarvisDiagnostics.getStorageSummary()}"

    fun fetchUrlSafe(url: String): String {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return "Invalid URL scheme"
        return try {
            val req = Request.Builder().url(url).header("User-Agent", "TermuxUltra-Jarvis/1.0").get().build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty().take(5000)
                JarvisSafetyGuard.sanitizeExternalText(url, "HTTP ${resp.code}\n$body")
            }
        } catch (e: Exception) {
            "Fetch error: ${e.message}"
        }
    }
}
