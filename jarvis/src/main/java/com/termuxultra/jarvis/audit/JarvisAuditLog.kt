package com.termuxultra.jarvis.audit

import android.content.Context
import com.termuxultra.jarvis.config.JarvisSecretsStore
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AuditEntry(
    val timestamp: Long,
    val toolName: String,
    val commandOrArgs: String,
    val exitCode: Int,
    val summary: String,
    val modifiedFiles: List<String> = emptyList()
)

/**
 * Live Activity Audit Log (capped at 200 entries in RAM + rotated JSONL in app-private storage).
 * Automatically redacts secrets before storing or displaying.
 */
class JarvisAuditLog(context: Context) {

    private val dir = File(context.applicationContext.filesDir, "jarvis").apply { mkdirs() }
    private val logFile = File(dir, "audit.jsonl")
    private val lock = Any()
    private val entries = ArrayDeque<AuditEntry>(MAX_MEM_ENTRIES)
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun record(
        toolName: String,
        commandOrArgs: String,
        exitCode: Int,
        summary: String,
        modifiedFiles: List<String> = emptyList()
    ) {
        val entry = AuditEntry(
            timestamp = System.currentTimeMillis(),
            toolName = toolName,
            commandOrArgs = JarvisSecretsStore.redactStatic(commandOrArgs).take(300),
            exitCode = exitCode,
            summary = JarvisSecretsStore.redactStatic(summary).take(300),
            modifiedFiles = modifiedFiles.take(10)
        )
        synchronized(lock) {
            if (entries.size >= MAX_MEM_ENTRIES) entries.removeFirst()
            entries.addLast(entry)
            try {
                if (logFile.exists() && logFile.length() > MAX_FILE_BYTES) {
                    val rotated = File(dir, "audit.prev.jsonl")
                    logFile.renameTo(rotated)
                }
                val json = JSONObject().apply {
                    put("ts", entry.timestamp)
                    put("tool", entry.toolName)
                    put("args", entry.commandOrArgs)
                    put("exit", entry.exitCode)
                    put("sum", entry.summary)
                }
                logFile.appendText(json.toString() + "\n")
            } catch (_: Exception) {
            }
        }
    }

    fun formatRecent(limit: Int = 25): String = synchronized(lock) {
        if (entries.isEmpty()) return "(no audit entries yet)"
        entries.takeLast(limit).reversed().joinToString("\n") { e ->
            val t = synchronized(fmt) { fmt.format(Date(e.timestamp)) }
            val tag = if (e.exitCode == 0) "OK" else "EX${e.exitCode}"
            "[$t][$tag] ${e.toolName}: ${e.commandOrArgs.take(60)}"
        }
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        if (logFile.exists()) logFile.delete()
    }

    companion object {
        private const val MAX_MEM_ENTRIES = 200
        private const val MAX_FILE_BYTES = 512_000L
    }
}
