package com.termuxultra.jarvis.pty

import com.termuxultra.jarvis.config.JarvisSecretsStore
import com.termuxultra.jarvis.core.JarvisController
import com.termuxultra.jarvis.safety.JarvisSafetyGuard
import com.termuxultra.jarvis.safety.RiskLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class PtyResult(
    val ok: Boolean,
    val exitCode: Int,
    val stdout: String,
    val fullLogPath: String?,
    val truncated: Boolean,
    val durationMs: Long,
    val blockedOrError: String? = null
)

data class BackgroundJobInfo(
    val id: String,
    val label: String,
    val command: String,
    val startedAt: Long,
    @Volatile var running: Boolean = true,
    @Volatile var exitCode: Int? = null
)

/**
 * Internal Termux PTY Bridge for JARVIS.
 * - Uses Termux Ultra's ultra-login / bash environment with strict memory caps (4 GB RAM).
 * - Strips ANSI escape sequences, enforces timeouts, auto-truncates long outputs.
 * - Supports hidden background jobs, kill controls, cd state, and opening visible TermuxService sessions.
 */
object JarvisPtyBridge {

    private const val TERMUX_FILES = "/data/data/com.termux/files"
    private const val TERMUX_HOME = "$TERMUX_FILES/home"
    private const val TERMUX_PREFIX = "$TERMUX_FILES/usr"
    private const val MAX_JOB_BUFFER_CHARS = 32_000
    private val ANSI_REGEX = Regex("\u001B\\[[;?0-9]*[a-zA-Z]|\u001B\\][^\u0007]*\u0007")

    @Volatile
    var currentDir: String = TERMUX_HOME
        private set

    private data class ActiveJob(
        val info: BackgroundJobInfo,
        val process: Process,
        val buffer: StringBuilder = StringBuilder()
    )

    private val jobs = ConcurrentHashMap<String, ActiveJob>()
    private var hookRegistered = false

    fun ensureKillHook() {
        if (!hookRegistered) {
            hookRegistered = true
            JarvisController.registerKillHook { killAll() }
        }
    }

    fun stripAnsi(text: String): String = ANSI_REGEX.replace(text, "")

    fun cd(dir: String): PtyResult {
        val target = when {
            dir == "~" || dir.isBlank() -> File(TERMUX_HOME)
            dir.startsWith("~/") -> File(TERMUX_HOME, dir.removePrefix("~/"))
            dir.startsWith("/") -> File(dir)
            else -> File(currentDir, dir)
        }.canonicalFile

        return if (target.exists() && target.isDirectory) {
            currentDir = target.absolutePath
            PtyResult(true, 0, "cwd=$currentDir", null, false, 0)
        } else {
            PtyResult(false, 1, "Directory not found: ${target.path}", null, false, 0, "Directory not found")
        }
    }

    suspend fun runCommand(
        command: String,
        cwd: String? = null,
        timeoutSec: Long = 45L,
        bypassSafetyCheck: Boolean = false
    ): PtyResult = withContext(Dispatchers.IO) {
        ensureKillHook()
        val assessment = JarvisSafetyGuard.assessCommand(command)
        if (assessment.level == RiskLevel.BLOCKED) {
            JarvisController.log("BLOCK", "${assessment.reason}: $command")
            return@withContext PtyResult(
                ok = false,
                exitCode = -1,
                stdout = "BLOCKED by Hard Blocklist: ${assessment.reason}",
                fullLogPath = null,
                truncated = false,
                durationMs = 0,
                blockedOrError = assessment.reason
            )
        }
        if (!bypassSafetyCheck && (assessment.level == RiskLevel.RISKY || assessment.level == RiskLevel.HIGH_RISK)) {
            return@withContext PtyResult(
                ok = false,
                exitCode = -2,
                stdout = "CONFIRM_REQUIRED (${assessment.level}): ${assessment.reason}" +
                    (assessment.requiredSpokenPhrase?.let { "\nRequired voice phrase: \"$it\"" } ?: ""),
                fullLogPath = null,
                truncated = false,
                durationMs = 0,
                blockedOrError = "CONFIRM_REQUIRED"
            )
        }

        val start = System.currentTimeMillis()
        val workDir = File(cwd ?: currentDir).takeIf { it.exists() && it.isDirectory } ?: File(TERMUX_HOME)
        val process = try {
            buildShellProcess(command, workDir)
        } catch (e: Exception) {
            return@withContext PtyResult(
                ok = false,
                exitCode = -1,
                stdout = "Failed to launch shell: ${e.message}",
                fullLogPath = null,
                truncated = false,
                durationMs = System.currentTimeMillis() - start,
                blockedOrError = e.message
            )
        }

        val rawOut = StringBuilder()
        val readerThread = Thread {
            try {
                BufferedReader(InputStreamReader(process.inputStream)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        synchronized(rawOut) {
                            if (rawOut.length < 250_000) {
                                rawOut.append(stripAnsi(line!!)).append('\n')
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        readerThread.start()

        val finished = process.waitFor(timeoutSec.coerceIn(3L, 600L), TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            readerThread.join(1000)
            val dur = System.currentTimeMillis() - start
            val partial = synchronized(rawOut) { rawOut.toString() }
            val trunc = JarvisSafetyGuard.truncateForModel(partial + "\n[TIMEOUT after ${timeoutSec}s]", "timeout", 80, -3)
            return@withContext PtyResult(false, -3, "${trunc.summary}\n${trunc.tailText}", trunc.fullLogPath, trunc.truncated, dur, "Timeout")
        }

        readerThread.join(2000)
        val code = process.exitValue()
        val dur = System.currentTimeMillis() - start
        val clean = synchronized(rawOut) { JarvisSecretsStore.redactStatic(rawOut.toString().trimEnd()) }
        val trunc = JarvisSafetyGuard.truncateForModel(clean, command.take(20), 80, code)
        val display = if (trunc.truncated) "${trunc.summary}\n${trunc.tailText}" else trunc.tailText
        PtyResult(code == 0, code, display.ifBlank { "(exit $code, no output)" }, trunc.fullLogPath, trunc.truncated, dur)
    }

    fun startBackgroundJob(label: String, command: String, cwd: String? = null): Result<BackgroundJobInfo> {
        ensureKillHook()
        val assessment = JarvisSafetyGuard.assessCommand(command)
        if (assessment.level == RiskLevel.BLOCKED) {
            return Result.failure(SecurityException("Blocked: ${assessment.reason}"))
        }
        return try {
            val id = UUID.randomUUID().toString().take(8)
            val workDir = File(cwd ?: currentDir).takeIf { it.exists() && it.isDirectory } ?: File(TERMUX_HOME)
            val proc = buildShellProcess(command, workDir)
            val info = BackgroundJobInfo(id, label.ifBlank { command.take(24) }, command, System.currentTimeMillis())
            val job = ActiveJob(info, proc)
            jobs[id] = job

            Thread {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            val clean = JarvisSecretsStore.redactStatic(stripAnsi(line!!))
                            synchronized(job.buffer) {
                                if (job.buffer.length > MAX_JOB_BUFFER_CHARS) {
                                    job.buffer.delete(0, job.buffer.length - MAX_JOB_BUFFER_CHARS / 2)
                                }
                                job.buffer.append(clean).append('\n')
                            }
                        }
                    }
                    info.exitCode = proc.waitFor()
                } catch (_: Exception) {
                    info.exitCode = -1
                } finally {
                    info.running = false
                }
            }.start()

            JarvisController.log("JOB", "Started [$id] ${info.label}")
            Result.success(info)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun readJobOutput(jobId: String, tailLines: Int = 60): String {
        val job = jobs[jobId] ?: return "No job found with id=$jobId"
        val raw = synchronized(job.buffer) { job.buffer.toString() }
        val state = if (job.info.running) "RUNNING" else "EXIT ${job.info.exitCode}"
        val tail = raw.lines().takeLast(tailLines).joinToString("\n")
        return "[JOB $jobId · ${job.info.label} · $state]\n${tail.ifBlank { "(no output yet)" }}"
    }

    fun listJobs(): List<BackgroundJobInfo> = jobs.values.map { it.info }.sortedByDescending { it.startedAt }

    fun killJob(jobId: String): Boolean {
        val job = jobs[jobId] ?: return false
        job.process.destroyForcibly()
        job.info.running = false
        job.info.exitCode = -137
        JarvisController.log("JOB", "Killed [$jobId]")
        return true
    }

    fun killAll(): Int {
        var killed = 0
        for (job in jobs.values) {
            if (job.info.running) {
                job.process.destroyForcibly()
                job.info.running = false
                job.info.exitCode = -137
                killed++
            }
        }
        killed += JarvisPtyRegistry.host?.killJarvisSessions() ?: 0
        return killed
    }

    fun openVisibleSession(name: String, initialCommand: String? = null): Boolean {
        val host = JarvisPtyRegistry.host ?: return false
        return host.openVisibleSession(name, initialCommand, currentDir)
    }

    private fun buildShellProcess(command: String, workDir: File): Process {
        val bash = File("$TERMUX_PREFIX/bin/bash")
        val sh = if (bash.canExecute()) bash.absolutePath else "/system/bin/sh"
        val pb = ProcessBuilder(sh, "-c", command)
        pb.directory(workDir)
        pb.redirectErrorStream(true)
        val env = pb.environment()
        env["HOME"] = TERMUX_HOME
        env["PREFIX"] = TERMUX_PREFIX
        env["TMPDIR"] = "$TERMUX_PREFIX/tmp"
        env["PATH"] = "$TERMUX_PREFIX/bin:$TERMUX_HOME/.local/bin:/system/bin:/system/xbin"
        env["LD_LIBRARY_PATH"] = "$TERMUX_PREFIX/lib"
        env["TERM"] = "xterm-256color"
        env["LANG"] = "en_US.UTF-8"
        return pb.start()
    }
}
