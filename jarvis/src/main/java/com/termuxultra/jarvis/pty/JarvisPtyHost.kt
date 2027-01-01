package com.termuxultra.jarvis.pty

/**
 * Cross-module bridge contract implemented by TermuxService in :app.
 * Keeps :jarvis decoupled from :app (zero circular Gradle dependencies).
 */
interface JarvisPtyHost {
    fun getActiveSessionCount(): Int
    fun openVisibleSession(sessionName: String, initialCommand: String?, cwd: String?): Boolean
    fun killJarvisSessions(): Int
}

object JarvisPtyRegistry {
    @Volatile
    var host: JarvisPtyHost? = null

    fun statusSummary(): String {
        val h = host ?: return "Standalone PTY (TermuxService not bound yet)"
        return "Bound to TermuxService (${h.getActiveSessionCount()} active sessions)"
    }
}
