package com.termuxultra.jarvis.mcp

import android.content.Context
import com.termuxultra.jarvis.pty.JarvisPtyBridge
import com.termuxultra.jarvis.safety.JarvisSafetyGuard
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class McpServerConfig(
    val id: String,
    val transport: String, // "stdio" or "sse"
    val target: String,    // command for stdio, URL for sse
    val enabled: Boolean = true
)

data class SkillEntry(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val type: String
)

/**
 * Local MCP Server Manager (stdio / SSE) + Modular JSON/Markdown Skills Library (~/.termux/jarvis/skills/).
 */
class McpSkillsManager(context: Context) {

    private val configFile = File(context.applicationContext.filesDir, "jarvis/mcp_servers.json").apply {
        parentFile?.mkdirs()
    }
    val skillsDir = File("/data/data/com.termux/files/home/.termux/jarvis/skills")
    private val runningJobIds = ConcurrentHashMap<String, String>()
    private val sseClient = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()

    fun listServers(): List<McpServerConfig> {
        if (!configFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(configFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                McpServerConfig(
                    id = o.getString("id"),
                    transport = o.optString("transport", "stdio"),
                    target = o.getString("target"),
                    enabled = o.optBoolean("enabled", true)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addServer(cfg: McpServerConfig) {
        val list = listServers().filterNot { it.id == cfg.id } + cfg
        saveServers(list)
    }

    fun removeServer(id: String) {
        stopServer(id)
        saveServers(listServers().filterNot { it.id == id })
    }

    private fun saveServers(list: List<McpServerConfig>) {
        val arr = JSONArray()
        list.forEach { s ->
            arr.put(JSONObject().put("id", s.id).put("transport", s.transport).put("target", s.target).put("enabled", s.enabled))
        }
        configFile.writeText(arr.toString(2))
    }

    fun startServer(id: String): Result<String> {
        val cfg = listServers().firstOrNull { it.id == id }
            ?: return Result.failure(IllegalArgumentException("Server not found: $id"))
        return if (cfg.transport.equals("sse", ignoreCase = true)) {
            try {
                val req = Request.Builder().url(cfg.target).get().build()
                sseClient.newCall(req).execute().use { resp ->
                    Result.success("SSE probe HTTP ${resp.code} (${cfg.target})")
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        } else {
            val res = JarvisPtyBridge.startBackgroundJob("mcp:${cfg.id}", cfg.target)
            res.map { info ->
                runningJobIds[cfg.id] = info.id
                "Started stdio MCP [${cfg.id}] job=${info.id}"
            }
        }
    }

    fun stopServer(id: String): Boolean {
        val jobId = runningJobIds.remove(id) ?: return false
        return JarvisPtyBridge.killJob(jobId)
    }

    fun getServerLogs(id: String): String {
        val jobId = runningJobIds[id] ?: return "Server [$id] is not running as a local stdio job."
        return JarvisSafetyGuard.sanitizeExternalText("mcp:$id", JarvisPtyBridge.readJobOutput(jobId, 40))
    }

    fun listSkills(): List<SkillEntry> {
        if (!skillsDir.exists()) return emptyList()
        return skillsDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in setOf("json", "md") }
            ?.sortedBy { it.name }
            ?.map { SkillEntry(it.nameWithoutExtension, it.absolutePath, it.length(), it.extension.uppercase()) }
            .orEmpty()
    }

    fun readSkill(name: String): String {
        val file = skillsDir.listFiles()?.firstOrNull {
            it.name.equals(name, ignoreCase = true) || it.nameWithoutExtension.equals(name, ignoreCase = true)
        } ?: return "Skill not found: $name"
        return JarvisSafetyGuard.sanitizeExternalText("skill:${file.name}", file.readText())
    }

    fun createSkill(fileName: String, content: String): File {
        skillsDir.mkdirs()
        val cleanName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val finalName = if (cleanName.endsWith(".md") || cleanName.endsWith(".json")) cleanName else "$cleanName.md"
        val f = File(skillsDir, finalName)
        f.writeText(content)
        return f
    }
}
