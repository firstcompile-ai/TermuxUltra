package com.termuxultra.jarvis.tools

import android.content.Context
import com.termuxultra.jarvis.agents.CodingAgentOrchestrator
import com.termuxultra.jarvis.audit.JarvisAuditLog
import com.termuxultra.jarvis.mcp.McpSkillsManager
import com.termuxultra.jarvis.phone.JarvisAccessibilityService
import com.termuxultra.jarvis.phone.JarvisNotificationListener
import com.termuxultra.jarvis.phone.PhoneControlTools
import com.termuxultra.jarvis.pty.JarvisPtyBridge
import com.termuxultra.jarvis.safety.JarvisSafetyGuard
import com.termuxultra.jarvis.safety.RiskLevel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class ToolGroup {
    CORE_SHELL,
    FILES_CODE,
    GIT_GITHUB,
    PKG_BUILD,
    DEVICE_APPS,
    COMMS,
    UI_AUTO,
    UTIL_SCHED,
    WEB_FETCH,
    CLOUD_FIREBASE,
    AGENTS_MCP,
    VISION_MEDIA
}

data class ToolResult(
    val ok: Boolean,
    val output: String,
    val exitCode: Int = if (ok) 0 else 1,
    val diffPreview: String? = null,
    val needsVoiceConfirm: Boolean = false,
    val requiredPhrase: String? = null
)

interface JarvisTool {
    val name: String
    val group: ToolGroup
    val description: String
    val parametersSchema: JSONObject
    suspend fun execute(args: JSONObject, voiceConfirmed: Boolean = false): ToolResult

    fun toFunctionDeclaration(): JSONObject = JSONObject().apply {
        put("name", name)
        put("description", description)
        put("parameters", parametersSchema)
    }
}

/**
 * Modular Tool Registry with Smart Dynamic Loading:
 * Sends ONLY task-relevant tool schemas to Gemini per request to keep context small, fast, and cheap.
 */
class JarvisToolRegistry(
    private val auditLog: JarvisAuditLog,
    private val appContext: Context? = null
) {

    private val tools = linkedMapOf<String, JarvisTool>()
    private val mcpManager: McpSkillsManager? = appContext?.let { McpSkillsManager(it) }

    init {
        registerCorePhase2Tools()
        registerPhase4Tools()
    }

    fun register(tool: JarvisTool) {
        tools[tool.name] = tool
    }

    fun get(name: String): JarvisTool? = tools[name]
    fun allNames(): List<String> = tools.keys.toList()
    fun count(): Int = tools.size

    fun selectGroupsForPrompt(prompt: String): Set<ToolGroup> {
        val p = prompt.lowercase()
        val chosen = mutableSetOf(ToolGroup.CORE_SHELL)
        if (Regex("file|read|write|edit|patch|diff|grep|search|dir|folder|delete|trash|code").containsMatchIn(p)) {
            chosen.add(ToolGroup.FILES_CODE)
        }
        if (Regex("git|github|gh|clone|commit|push|pull|pr|ci|actions|repo|branch").containsMatchIn(p)) {
            chosen.add(ToolGroup.GIT_GITHUB)
        }
        if (Regex("pkg|apt|npm|node|pip|python|gradle|build|server|port|localhost").containsMatchIn(p)) {
            chosen.add(ToolGroup.PKG_BUILD)
        }
        if (Regex("app|open|close|install|apk|clipboard|flash|torch|volume|shizuku").containsMatchIn(p)) {
            chosen.add(ToolGroup.DEVICE_APPS)
        }
        if (Regex("call|sms|message|contact|notif|reply").containsMatchIn(p)) {
            chosen.add(ToolGroup.COMMS)
        }
        if (Regex("tap|swipe|scroll|screen|ocr|click|back|home|recents|ui").containsMatchIn(p)) {
            chosen.add(ToolGroup.UI_AUTO)
        }
        if (Regex("alarm|timer|remind|battery|ram|storage|memory|disk").containsMatchIn(p)) {
            chosen.add(ToolGroup.UTIL_SCHED)
        }
        if (Regex("web|search|fetch|url|http|docs|download").containsMatchIn(p)) {
            chosen.add(ToolGroup.WEB_FETCH)
        }
        if (Regex("firebase|firestore|hosting|deploy|cloud|auth|storage|site|website").containsMatchIn(p)) {
            chosen.add(ToolGroup.CLOUD_FIREBASE)
        }
        if (Regex("agent|claude|gemini|codex|opencode|antigravity|agy|mcp|skill").containsMatchIn(p)) {
            chosen.add(ToolGroup.AGENTS_MCP)
        }
        if (Regex("camera|qr|barcode|photo|audio|inspect|vision").containsMatchIn(p)) {
            chosen.add(ToolGroup.VISION_MEDIA)
        }
        return chosen
    }

    fun getFunctionDeclarationsForPrompt(prompt: String): JSONArray {
        val groups = selectGroupsForPrompt(prompt)
        val arr = JSONArray()
        for (tool in tools.values) {
            if (tool.group in groups) arr.put(tool.toFunctionDeclaration())
        }
        return arr
    }

    suspend fun invoke(name: String, args: JSONObject, voiceConfirmed: Boolean = false): ToolResult {
        val tool = tools[name] ?: return ToolResult(false, "Unknown tool: $name", -1)
        val res = try {
            tool.execute(args, voiceConfirmed)
        } catch (e: Exception) {
            ToolResult(false, "Tool error: ${e.message}", -1)
        }
        auditLog.record(name, args.toString(), res.exitCode, res.output.take(180))
        return res
    }

    private fun objSchema(props: Map<String, Pair<String, String>>, required: List<String> = emptyList()): JSONObject {
        val pObj = JSONObject()
        props.forEach { (k, pair) ->
            pObj.put(k, JSONObject().put("type", pair.first).put("description", pair.second))
        }
        return JSONObject().apply {
            put("type", "OBJECT")
            put("properties", pObj)
            if (required.isNotEmpty()) put("required", JSONArray(required))
        }
    }

    private fun resolvePath(raw: String): File {
        val base = JarvisPtyBridge.currentDir
        return when {
            raw.startsWith("~/") -> File("/data/data/com.termux/files/home", raw.removePrefix("~/"))
            raw.startsWith("/") -> File(raw)
            else -> File(base, raw)
        }.canonicalFile
    }

    private fun registerCorePhase2Tools() {
        // ---- 1. Shell & PTY Tools ----
        register(object : JarvisTool {
            override val name = "run_cmd"
            override val group = ToolGroup.CORE_SHELL
            override val description = "Run a shell command in Termux bash with ANSI stripping, timeout, and safety guard."
            override val parametersSchema = objSchema(
                mapOf("command" to ("STRING" to "Shell command"), "timeout_sec" to ("INTEGER" to "Timeout seconds")),
                listOf("command")
            )
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val cmd = args.getString("command")
                val assess = JarvisSafetyGuard.assessCommand(cmd)
                if (assess.level == RiskLevel.BLOCKED) return ToolResult(false, "BLOCKED: ${assess.reason}", -1)
                if (!voiceConfirmed && (assess.level == RiskLevel.RISKY || assess.level == RiskLevel.HIGH_RISK)) {
                    return ToolResult(false, assess.reason, -2, needsVoiceConfirm = true, requiredPhrase = assess.requiredSpokenPhrase)
                }
                val r = JarvisPtyBridge.runCommand(cmd, timeoutSec = args.optLong("timeout_sec", 45L), bypassSafetyCheck = voiceConfirmed)
                return ToolResult(r.ok, r.stdout, r.exitCode)
            }
        })

        register(object : JarvisTool {
            override val name = "background_job"
            override val group = ToolGroup.CORE_SHELL
            override val description = "Start a long-running background shell job."
            override val parametersSchema = objSchema(
                mapOf("label" to ("STRING" to "Job label"), "command" to ("STRING" to "Command to run")),
                listOf("command")
            )
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val res = JarvisPtyBridge.startBackgroundJob(args.optString("label", "job"), args.getString("command"))
                return res.fold(
                    onSuccess = { ToolResult(true, "Started job id=${it.id} label=${it.label}") },
                    onFailure = { ToolResult(false, it.message ?: "Failed", -1) }
                )
            }
        })

        register(object : JarvisTool {
            override val name = "kill_job"
            override val group = ToolGroup.CORE_SHELL
            override val description = "Terminate a running background job by ID."
            override val parametersSchema = objSchema(mapOf("job_id" to ("STRING" to "Job ID")), listOf("job_id"))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val ok = JarvisPtyBridge.killJob(args.getString("job_id"))
                return ToolResult(ok, if (ok) "Killed job" else "Job not found")
            }
        })

        register(object : JarvisTool {
            override val name = "read_output"
            override val group = ToolGroup.CORE_SHELL
            override val description = "Read tail output of a background job."
            override val parametersSchema = objSchema(mapOf("job_id" to ("STRING" to "Job ID")), listOf("job_id"))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult =
                ToolResult(true, JarvisPtyBridge.readJobOutput(args.getString("job_id")))
        })

        register(object : JarvisTool {
            override val name = "cd"
            override val group = ToolGroup.CORE_SHELL
            override val description = "Change current working directory for JARVIS PTY."
            override val parametersSchema = objSchema(mapOf("path" to ("STRING" to "Directory path")), listOf("path"))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val r = JarvisPtyBridge.cd(args.getString("path"))
                return ToolResult(r.ok, r.stdout, r.exitCode)
            }
        })

        // ---- 2. File & Code Tools ----
        register(object : JarvisTool {
            override val name = "read_file"
            override val group = ToolGroup.FILES_CODE
            override val description = "Read text content of a file (capped for 4GB RAM)."
            override val parametersSchema = objSchema(mapOf("path" to ("STRING" to "File path")), listOf("path"))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val f = resolvePath(args.getString("path"))
                if (!f.exists() || !f.isFile) return ToolResult(false, "File not found: ${f.path}")
                val raw = f.readText()
                val trunc = JarvisSafetyGuard.truncateForModel(raw, f.name, 160)
                return ToolResult(true, if (trunc.truncated) "${trunc.summary}\n${trunc.tailText}" else trunc.tailText)
            }
        })

        register(object : JarvisTool {
            override val name = "write_file"
            override val group = ToolGroup.FILES_CODE
            override val description = "Write text content to a file and emit diff preview."
            override val parametersSchema = objSchema(
                mapOf("path" to ("STRING" to "File path"), "content" to ("STRING" to "File content")),
                listOf("path", "content")
            )
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val f = resolvePath(args.getString("path"))
                val old = if (f.exists()) f.readText() else ""
                val next = args.getString("content")
                f.parentFile?.mkdirs()
                f.writeText(next)
                val diff = JarvisSafetyGuard.unifiedDiff(old, next, f.name)
                return ToolResult(true, "Wrote ${next.length} bytes to ${f.path}\n$diff", diffPreview = diff)
            }
        })

        register(object : JarvisTool {
            override val name = "patch_file"
            override val group = ToolGroup.FILES_CODE
            override val description = "Replace exact target text inside a file with diff preview."
            override val parametersSchema = objSchema(
                mapOf(
                    "path" to ("STRING" to "File path"),
                    "target" to ("STRING" to "Exact target snippet"),
                    "replacement" to ("STRING" to "Replacement text")
                ),
                listOf("path", "target", "replacement")
            )
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val f = resolvePath(args.getString("path"))
                if (!f.exists()) return ToolResult(false, "File not found: ${f.path}")
                val old = f.readText()
                val target = args.getString("target")
                if (!old.contains(target)) return ToolResult(false, "Target text not found in ${f.name}")
                val next = old.replaceFirst(target, args.getString("replacement"))
                f.writeText(next)
                val diff = JarvisSafetyGuard.unifiedDiff(old, next, f.name)
                return ToolResult(true, "Patched ${f.name}\n$diff", diffPreview = diff)
            }
        })

        register(object : JarvisTool {
            override val name = "list_dir"
            override val group = ToolGroup.FILES_CODE
            override val description = "List directory entries."
            override val parametersSchema = objSchema(mapOf("path" to ("STRING" to "Directory path")))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val d = resolvePath(args.optString("path", JarvisPtyBridge.currentDir))
                if (!d.exists() || !d.isDirectory) return ToolResult(false, "Not a directory: ${d.path}")
                val list = d.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name }))?.take(120)
                    ?.joinToString("\n") { if (it.isDirectory) "[D] ${it.name}/" else "[F] ${it.name} (${it.length()}B)" }
                    .orEmpty()
                return ToolResult(true, list.ifBlank { "(empty)" })
            }
        })

        register(object : JarvisTool {
            override val name = "search_grep"
            override val group = ToolGroup.FILES_CODE
            override val description = "Search text recursively using grep."
            override val parametersSchema = objSchema(
                mapOf("pattern" to ("STRING" to "Search pattern"), "path" to ("STRING" to "Root dir")),
                listOf("pattern")
            )
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val pat = args.getString("pattern").replace("'", "'\"'\"'")
                val root = args.optString("path", ".").replace("'", "'\"'\"'")
                val r = JarvisPtyBridge.runCommand("grep -rnI --exclude-dir=.git --exclude-dir=node_modules '$pat' '$root' | head -n 60")
                return ToolResult(r.ok, r.stdout, r.exitCode)
            }
        })

        register(object : JarvisTool {
            override val name = "safe_delete"
            override val group = ToolGroup.FILES_CODE
            override val description = "Move a file or directory to Jarvis recycle bin (~/.termux/jarvis/trash)."
            override val parametersSchema = objSchema(mapOf("path" to ("STRING" to "Path to delete")), listOf("path"))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val target = resolvePath(args.getString("path"))
                if (!voiceConfirmed) {
                    return ToolResult(false, "Voice confirm required to move ${target.name} to trash", -2, needsVoiceConfirm = true)
                }
                return JarvisSafetyGuard.safeDelete(target).fold(
                    onSuccess = { ToolResult(true, "Moved to trash: ${it.path}") },
                    onFailure = { ToolResult(false, it.message ?: "Delete failed") }
                )
            }
        })

        // ---- 3. Git & GitHub Tools ----
        registerShellTool("git_status", ToolGroup.GIT_GITHUB, "Show git status.") { "git status -sb" }
        registerShellTool("git_diff", ToolGroup.GIT_GITHUB, "Show git diff summary.") { "git diff --stat && git diff | head -n 120" }
        register(object : JarvisTool {
            override val name = "git_clone"
            override val group = ToolGroup.GIT_GITHUB
            override val description = "Clone a git repository."
            override val parametersSchema = objSchema(mapOf("url" to ("STRING" to "Repo URL")), listOf("url"))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val url = args.getString("url").replace("'", "")
                val r = JarvisPtyBridge.runCommand("git clone '$url'", timeoutSec = 120)
                return ToolResult(r.ok, r.stdout, r.exitCode)
            }
        })
        register(object : JarvisTool {
            override val name = "git_commit"
            override val group = ToolGroup.GIT_GITHUB
            override val description = "Stage all changes and commit with message."
            override val parametersSchema = objSchema(mapOf("message" to ("STRING" to "Commit message")), listOf("message"))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val msg = args.getString("message").replace("'", "'\"'\"'")
                val r = JarvisPtyBridge.runCommand("git add -A && git commit -m '$msg'")
                return ToolResult(r.ok, r.stdout, r.exitCode)
            }
        })
        register(object : JarvisTool {
            override val name = "git_push"
            override val group = ToolGroup.GIT_GITHUB
            override val description = "Push commits to remote (requires voice confirmation)."
            override val parametersSchema = objSchema(mapOf("remote" to ("STRING" to "Remote"), "branch" to ("STRING" to "Branch")))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                if (!voiceConfirmed) return ToolResult(false, "Voice confirm required for git push", -2, needsVoiceConfirm = true)
                val remote = args.optString("remote", "origin")
                val branch = args.optString("branch", "HEAD")
                val r = JarvisPtyBridge.runCommand("git push $remote $branch", bypassSafetyCheck = true)
                return ToolResult(r.ok, r.stdout, r.exitCode)
            }
        })
        registerShellTool("gh_pr", ToolGroup.GIT_GITHUB, "List GitHub PRs via gh CLI.") { "gh pr list --limit 10" }
        registerShellTool("gh_ci", ToolGroup.GIT_GITHUB, "Check GitHub Actions CI run status.") { "gh run list --limit 8" }

        // ---- 4. Package & Build Tools ----
        registerArgShellTool("pkg_run", ToolGroup.PKG_BUILD, "Run Termux pkg command.", "pkg ")
        registerArgShellTool("npm_run", ToolGroup.PKG_BUILD, "Run npm command.", "npm ")
        registerArgShellTool("pip_run", ToolGroup.PKG_BUILD, "Run pip command.", "pip ")
        registerArgShellTool("gradle_build", ToolGroup.PKG_BUILD, "Run Gradle task.", "gradle --no-daemon ")
        registerShellTool("port_monitor", ToolGroup.PKG_BUILD, "Check listening local ports.") { "ss -tlnp 2>/dev/null || netstat -tlnp 2>/dev/null || echo 'no port tool'" }
    }

    private fun registerPhase4Tools() {
        // ---- Coding Agents & MCP Bridge ----
        register(object : JarvisTool {
            override val name = "spawn_agent"
            override val group = ToolGroup.AGENTS_MCP
            override val description = "Spawn a local CLI coding agent (antigravity, gemini, claude, opencode, codex)."
            override val parametersSchema = objSchema(
                mapOf("agent" to ("STRING" to "Agent id"), "prompt" to ("STRING" to "Task prompt")),
                listOf("agent", "prompt")
            )
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                return CodingAgentOrchestrator.spawn(args.getString("agent"), args.getString("prompt")).fold(
                    onSuccess = { ToolResult(true, "Spawned ${it.label} job=${it.id}") },
                    onFailure = { ToolResult(false, it.message ?: "Spawn failed") }
                )
            }
        })

        register(object : JarvisTool {
            override val name = "list_skills"
            override val group = ToolGroup.AGENTS_MCP
            override val description = "List modular JSON/Markdown skills in ~/.termux/jarvis/skills/."
            override val parametersSchema = objSchema(emptyMap())
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val mgr = mcpManager ?: return ToolResult(false, "Context unavailable")
                val skills = mgr.listSkills()
                return ToolResult(true, if (skills.isEmpty()) "(no skills)" else skills.joinToString("\n") { "[${it.type}] ${it.name}" })
            }
        })

        register(object : JarvisTool {
            override val name = "call_mcp_tool"
            override val group = ToolGroup.AGENTS_MCP
            override val description = "Start/inspect an MCP server log by server id."
            override val parametersSchema = objSchema(
                mapOf("server_id" to ("STRING" to "MCP server id"), "action" to ("STRING" to "start|stop|logs")),
                listOf("server_id")
            )
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val mgr = mcpManager ?: return ToolResult(false, "Context unavailable")
                val id = args.getString("server_id")
                return when (args.optString("action", "logs")) {
                    "start" -> mgr.startServer(id).fold({ ToolResult(true, it) }, { ToolResult(false, it.message ?: "err") })
                    "stop" -> ToolResult(mgr.stopServer(id), "Stopped $id")
                    else -> ToolResult(true, mgr.getServerLogs(id))
                }
            }
        })

        // ---- Cloud & Firebase Status ----
        register(object : JarvisTool {
            override val name = "firebase_status"
            override val group = ToolGroup.CLOUD_FIREBASE
            override val description = "Check encrypted Firebase Service Account vault status and CLI readiness."
            override val parametersSchema = objSchema(emptyMap())
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val ctx = appContext ?: return ToolResult(false, "Context unavailable")
                val mgr = com.termuxultra.jarvis.cloud.FirebaseStudioManager(com.termuxultra.jarvis.config.JarvisSecretsStore(ctx))
                val c = mgr.inspectVault()
                return ToolResult(c.validJson, "project=${c.projectId} cli=${c.firebaseCliPath} warnings=${c.warnings.joinToString("; ")}")
            }
        })

        // ---- Web Fetch (Prompt-Injection Safe) ----
        register(object : JarvisTool {
            override val name = "web_fetch"
            override val group = ToolGroup.WEB_FETCH
            override val description = "Fetch an HTTP(S) page wrapped as untrusted data."
            override val parametersSchema = objSchema(mapOf("url" to ("STRING" to "Target URL")), listOf("url"))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult =
                ToolResult(true, PhoneControlTools.fetchUrlSafe(args.getString("url")))
        })

        // ---- Device, Comms, UI Automation & Utilities ----
        val ctx = appContext ?: return
        register(object : JarvisTool {
            override val name = "device_status"
            override val group = ToolGroup.UTIL_SCHED
            override val description = "Get battery, RAM, and storage snapshot."
            override val parametersSchema = objSchema(emptyMap())
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult =
                ToolResult(true, PhoneControlTools.getDeviceSnapshot(ctx))
        })
        register(object : JarvisTool {
            override val name = "open_app"
            override val group = ToolGroup.DEVICE_APPS
            override val description = "Launch an Android app by package name."
            override val parametersSchema = objSchema(mapOf("package" to ("STRING" to "Package name")), listOf("package"))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult =
                ToolResult(true, PhoneControlTools.openApp(ctx, args.getString("package")))
        })
        register(object : JarvisTool {
            override val name = "flashlight"
            override val group = ToolGroup.DEVICE_APPS
            override val description = "Toggle device flashlight torch."
            override val parametersSchema = objSchema(mapOf("on" to ("BOOLEAN" to "True/false")))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val desired = if (args.has("on")) args.optBoolean("on") else null
                return ToolResult(true, PhoneControlTools.toggleFlashlight(ctx, desired))
            }
        })
        register(object : JarvisTool {
            override val name = "read_notifications"
            override val group = ToolGroup.COMMS
            override val description = "Read recent sanitized notifications."
            override val parametersSchema = objSchema(emptyMap())
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val svc = JarvisNotificationListener.instance
                    ?: return ToolResult(false, "NotificationListenerService not enabled in Android settings.")
                return ToolResult(true, svc.listRecentSanitized())
            }
        })
        register(object : JarvisTool {
            override val name = "reply_notification"
            override val group = ToolGroup.COMMS
            override val description = "Send RemoteInput reply to a notification (requires voice confirm)."
            override val parametersSchema = objSchema(
                mapOf("key" to ("STRING" to "Notification key"), "text" to ("STRING" to "Reply text")),
                listOf("key", "text")
            )
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                if (!voiceConfirmed) return ToolResult(false, "Voice confirmation required to reply to notification", -2, needsVoiceConfirm = true)
                val svc = JarvisNotificationListener.instance ?: return ToolResult(false, "NotificationListenerService disabled")
                val ok = svc.replyToNotification(args.getString("key"), args.getString("text"))
                return ToolResult(ok, if (ok) "Reply sent" else "Reply failed or no RemoteInput")
            }
        })
        register(object : JarvisTool {
            override val name = "ui_action"
            override val group = ToolGroup.UI_AUTO
            override val description = "Accessibility UI automation: dump|click|back|home|recents|tap|type."
            override val parametersSchema = objSchema(
                mapOf(
                    "action" to ("STRING" to "dump|click|back|home|recents|tap|type"),
                    "text" to ("STRING" to "Target label or text"),
                    "x" to ("NUMBER" to "X coord"),
                    "y" to ("NUMBER" to "Y coord")
                ),
                listOf("action")
            )
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val svc = JarvisAccessibilityService.instance
                    ?: return ToolResult(false, "AccessibilityService not enabled in Android settings.")
                return when (args.getString("action").lowercase()) {
                    "dump" -> ToolResult(true, svc.dumpVisibleNodes())
                    "back" -> ToolResult(svc.performGlobalBack(), "Global BACK")
                    "home" -> ToolResult(svc.performGlobalHome(), "Global HOME")
                    "recents" -> ToolResult(svc.performGlobalRecents(), "Global RECENTS")
                    "click" -> ToolResult(svc.clickText(args.optString("text")), "Click '${args.optString("text")}'")
                    "type" -> ToolResult(svc.typeIntoFocused(args.optString("text")), "Typed text")
                    "tap" -> ToolResult(svc.tap(args.optDouble("x").toFloat(), args.optDouble("y").toFloat()), "Tapped")
                    else -> ToolResult(false, "Unknown ui_action")
                }
            }
        })
    }

    private fun registerShellTool(name: String, group: ToolGroup, desc: String, cmdProvider: () -> String) {
        register(object : JarvisTool {
            override val name = name
            override val group = group
            override val description = desc
            override val parametersSchema = objSchema(emptyMap())
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val r = JarvisPtyBridge.runCommand(cmdProvider(), bypassSafetyCheck = voiceConfirmed)
                return ToolResult(r.ok, r.stdout, r.exitCode)
            }
        })
    }

    private fun registerArgShellTool(name: String, group: ToolGroup, desc: String, prefix: String) {
        register(object : JarvisTool {
            override val name = name
            override val group = group
            override val description = desc
            override val parametersSchema = objSchema(mapOf("args" to ("STRING" to "Command arguments")), listOf("args"))
            override suspend fun execute(args: JSONObject, voiceConfirmed: Boolean): ToolResult {
                val cmd = prefix + args.getString("args")
                val r = JarvisPtyBridge.runCommand(cmd, timeoutSec = 180, bypassSafetyCheck = voiceConfirmed)
                return ToolResult(r.ok, r.stdout, r.exitCode, needsVoiceConfirm = r.exitCode == -2)
            }
        })
    }
}
