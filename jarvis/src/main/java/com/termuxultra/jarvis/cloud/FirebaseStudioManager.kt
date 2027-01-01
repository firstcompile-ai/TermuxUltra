package com.termuxultra.jarvis.cloud

import com.termuxultra.jarvis.config.JarvisSecretsStore
import com.termuxultra.jarvis.core.JarvisDiagnostics
import com.termuxultra.jarvis.pty.JarvisPtyBridge
import org.json.JSONObject
import java.io.File

data class FirebaseVaultCheck(
    val configured: Boolean,
    val validJson: Boolean,
    val projectId: String,
    val clientEmail: String,
    val firebaseCliPath: String,
    val warnings: List<String>
)

/**
 * Cloud & Web Studio backend (Phase 5).
 * Validates encrypted Firebase Service Account JSON (never exposing raw private_key),
 * detects missing IAM/API prerequisites, scaffolds web projects, and manages localhost dev servers.
 */
class FirebaseStudioManager(private val secrets: JarvisSecretsStore) {

    @Volatile
    private var devServerJobId: String? = null

    @Volatile
    var activeDevUrl: String? = null
        private set

    fun inspectVault(): FirebaseVaultCheck {
        val raw = secrets.getFirebaseServiceAccountJson()
        val cli = JarvisDiagnostics.probeCliBinary("firebase")
        if (raw.isBlank()) {
            return FirebaseVaultCheck(
                configured = false,
                validJson = false,
                projectId = "",
                clientEmail = "",
                firebaseCliPath = cli,
                warnings = listOf("Service Account JSON not set in encrypted vault.")
            )
        }
        return try {
            val obj = JSONObject(raw)
            val type = obj.optString("type")
            val projectId = obj.optString("project_id")
            val email = obj.optString("client_email")
            val hasKey = obj.optString("private_key").contains("BEGIN PRIVATE KEY")
            val warnings = mutableListOf<String>()
            if (type != "service_account") warnings.add("Expected type='service_account'.")
            if (projectId.isBlank()) warnings.add("Missing project_id.")
            if (!hasKey) warnings.add("Missing valid private_key PEM block.")
            if (cli == "missing") warnings.add("firebase CLI not installed (npm install -g firebase-tools).")
            warnings.add("Verify IAM roles in GCP Console: Owner/Project Creator + required APIs enabled (Firestore/Hosting/Auth/Storage).")

            FirebaseVaultCheck(
                configured = true,
                validJson = projectId.isNotBlank() && hasKey,
                projectId = projectId,
                clientEmail = email,
                firebaseCliPath = cli,
                warnings = warnings
            )
        } catch (e: Exception) {
            FirebaseVaultCheck(
                configured = true,
                validJson = false,
                projectId = "",
                clientEmail = "",
                firebaseCliPath = cli,
                warnings = listOf("Invalid JSON: ${e.message}")
            )
        }
    }

    fun scaffoldStaticSite(siteName: String): Result<File> {
        return try {
            val clean = siteName.replace(Regex("[^a-zA-Z0-9_-]"), "-").ifBlank { "jarvis-site" }
            val dir = File("/data/data/com.termux/files/home/jarvis-web/$clean")
            dir.mkdirs()
            File(dir, "index.html").writeText(
                """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8" />
                  <meta name="viewport" content="width=device-width,initial-scale=1" />
                  <title>$clean</title>
                  <link rel="stylesheet" href="styles.css" />
                </head>
                <body>
                  <main>
                    <h1>$clean</h1>
                    <p>Scaffolded by JARVIS · Termux Ultra</p>
                  </main>
                  <script src="app.js"></script>
                </body>
                </html>
                """.trimIndent()
            )
            File(dir, "styles.css").writeText(
                "body{margin:0;min-height:100vh;display:grid;place-items:center;background:#000;color:#e6e6e6;font-family:monospace}h1{color:#00e676}\n"
            )
            File(dir, "app.js").writeText("console.log('$clean ready');\n")
            Result.success(dir)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun startDevServer(dirPath: String, port: Int = 8080): Result<String> {
        stopDevServer()
        val cleanPort = port.coerceIn(1024, 65535)
        val cmd = if (JarvisDiagnostics.probeCliBinary("python3") != "missing") {
            "python3 -m http.server $cleanPort --directory '$dirPath'"
        } else {
            "npx --yes serve -l $cleanPort '$dirPath'"
        }
        return JarvisPtyBridge.startBackgroundJob("web:$cleanPort", cmd, dirPath).map { info ->
            devServerJobId = info.id
            activeDevUrl = "http://localhost:$cleanPort"
            "Dev server running at $activeDevUrl (job=${info.id})"
        }
    }

    fun stopDevServer(): Boolean {
        val id = devServerJobId ?: return false
        devServerJobId = null
        activeDevUrl = null
        return JarvisPtyBridge.killJob(id)
    }

    fun getDevServerLogs(): String {
        val id = devServerJobId ?: return "No dev server running."
        return JarvisPtyBridge.readJobOutput(id, 40)
    }
}
