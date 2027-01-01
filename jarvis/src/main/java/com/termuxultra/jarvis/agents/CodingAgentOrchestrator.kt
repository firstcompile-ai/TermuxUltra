package com.termuxultra.jarvis.agents

import com.termuxultra.jarvis.core.JarvisDiagnostics
import com.termuxultra.jarvis.pty.BackgroundJobInfo
import com.termuxultra.jarvis.pty.JarvisPtyBridge

enum class CodingAgent(val id: String, val binaryNames: List<String>, val displayName: String) {
    ANTIGRAVITY("antigravity", listOf("agy", "antigravity"), "Antigravity"),
    GEMINI("gemini", listOf("gemini"), "Gemini CLI"),
    CLAUDE("claude", listOf("claude"), "Claude Code"),
    OPENCODE("opencode", listOf("opencode"), "OpenCode"),
    CODEX("codex", listOf("codex"), "Codex CLI")
}

/**
 * Orchestrates local CLI coding agents via JarvisPtyBridge (hidden background job or visible Termux session).
 */
object CodingAgentOrchestrator {

    fun resolveBinary(agent: CodingAgent): String? {
        for (bin in agent.binaryNames) {
            val found = JarvisDiagnostics.probeCliBinary(bin)
            if (found != "missing") return found
        }
        return null
    }

    fun statusReport(): List<Pair<CodingAgent, String>> =
        CodingAgent.values().map { it to (resolveBinary(it) ?: "missing") }

    fun spawn(agentId: String, prompt: String, cwd: String? = null): Result<BackgroundJobInfo> {
        val agent = CodingAgent.values().firstOrNull {
            it.id.equals(agentId, ignoreCase = true) || it.binaryNames.any { b -> b.equals(agentId, ignoreCase = true) }
        } ?: return Result.failure(IllegalArgumentException("Unknown agent: $agentId"))

        val bin = resolveBinary(agent)
            ?: return Result.failure(IllegalStateException("${agent.displayName} binary not installed"))

        val safePrompt = prompt.replace("'", "'\"'\"'")
        val cmd = when (agent) {
            CodingAgent.ANTIGRAVITY -> "'$bin' -p '$safePrompt'"
            CodingAgent.GEMINI -> "'$bin' -p '$safePrompt'"
            CodingAgent.CLAUDE -> "'$bin' -p '$safePrompt'"
            CodingAgent.OPENCODE -> "'$bin' run '$safePrompt'"
            CodingAgent.CODEX -> "'$bin' exec '$safePrompt'"
        }
        return JarvisPtyBridge.startBackgroundJob("agent:${agent.id}", cmd, cwd)
    }
}
