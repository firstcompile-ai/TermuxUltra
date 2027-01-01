package com.termuxultra.jarvis.config

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted secret vault + non-secret config store for JARVIS.
 * Secrets (Gemini API key, GitHub token, Firebase Service Account JSON) are stored strictly in
 * Android Keystore backed EncryptedSharedPreferences — never written plaintext to git or home dir.
 */
class JarvisSecretsStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var encryptionAvailable: Boolean = true
        private set
    var encryptionError: String? = null
        private set

    private val encryptedPrefs: SharedPreferences? = initEncryptedPrefs()

    private fun initEncryptedPrefs(): SharedPreferences? {
        return try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                ENCRYPTED_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (t: Throwable) {
            encryptionAvailable = false
            encryptionError = t.message ?: t.javaClass.simpleName
            null
        }
    }

    // ---- Encrypted Secrets ----

    fun getGeminiApiKey(): String = encryptedPrefs?.getString(KEY_GEMINI_API_KEY, "") ?: ""

    fun setGeminiApiKey(key: String): Boolean {
        val store = encryptedPrefs ?: return false
        return store.edit().putString(KEY_GEMINI_API_KEY, key.trim()).commit()
    }

    fun clearGeminiApiKey(): Boolean {
        val store = encryptedPrefs ?: return false
        return store.edit().remove(KEY_GEMINI_API_KEY).commit()
    }

    fun getGithubToken(): String = encryptedPrefs?.getString(KEY_GITHUB_TOKEN, "") ?: ""

    fun setGithubToken(token: String): Boolean {
        val store = encryptedPrefs ?: return false
        return store.edit().putString(KEY_GITHUB_TOKEN, token.trim()).commit()
    }

    fun getFirebaseServiceAccountJson(): String =
        encryptedPrefs?.getString(KEY_FIREBASE_SA_JSON, "") ?: ""

    fun setFirebaseServiceAccountJson(json: String): Boolean {
        val store = encryptedPrefs ?: return false
        return store.edit().putString(KEY_FIREBASE_SA_JSON, json.trim()).commit()
    }

    fun clearFirebaseServiceAccountJson(): Boolean {
        val store = encryptedPrefs ?: return false
        return store.edit().remove(KEY_FIREBASE_SA_JSON).commit()
    }

    fun getFirebaseSummary(): String {
        val raw = getFirebaseServiceAccountJson()
        if (raw.isBlank()) return "Not configured"
        return try {
            val obj = JSONObject(raw)
            val projectId = obj.optString("project_id", "unknown")
            val email = obj.optString("client_email", "unknown")
            "project=$projectId · sa=$email"
        } catch (e: Exception) {
            "Invalid JSON (${e.message})"
        }
    }

    fun hasGeminiKey(): Boolean = getGeminiApiKey().isNotBlank()

    // ---- Non-Secret Preferences ----

    fun getSnapshot(): JarvisSettingsSnapshot = JarvisSettingsSnapshot(
        textModel = prefs.getString(KEY_TEXT_MODEL, JarvisConfig.DEFAULT_TEXT_MODEL) ?: JarvisConfig.DEFAULT_TEXT_MODEL,
        liveModel = prefs.getString(KEY_LIVE_MODEL, JarvisConfig.DEFAULT_LIVE_MODEL) ?: JarvisConfig.DEFAULT_LIVE_MODEL,
        voiceName = prefs.getString(KEY_VOICE_NAME, JarvisConfig.DEFAULT_VOICE) ?: JarvisConfig.DEFAULT_VOICE,
        moodPreset = prefs.getString(KEY_MOOD_PRESET, "concise_engineer") ?: "concise_engineer",
        systemPrompt = prefs.getString(KEY_SYSTEM_PROMPT, JarvisConfig.DEFAULT_SYSTEM_PROMPT) ?: JarvisConfig.DEFAULT_SYSTEM_PROMPT,
        safetyMode = prefs.getString(KEY_SAFETY_MODE, JarvisConfig.DEFAULT_SAFETY_MODE) ?: JarvisConfig.DEFAULT_SAFETY_MODE,
        bubbleEnabled = prefs.getBoolean(KEY_BUBBLE_ENABLED, false),
        autoTruncateLogs = prefs.getBoolean(KEY_AUTO_TRUNCATE, true),
        maxLogLinesToModel = prefs.getInt(KEY_MAX_LOG_LINES, 80)
    )

    fun saveSettings(
        textModel: String? = null,
        liveModel: String? = null,
        voiceName: String? = null,
        moodPreset: String? = null,
        systemPrompt: String? = null,
        safetyMode: String? = null,
        bubbleEnabled: Boolean? = null,
        autoTruncateLogs: Boolean? = null,
        maxLogLinesToModel: Int? = null
    ) {
        val e = prefs.edit()
        textModel?.let { e.putString(KEY_TEXT_MODEL, it.trim()) }
        liveModel?.let { e.putString(KEY_LIVE_MODEL, it.trim()) }
        voiceName?.let { e.putString(KEY_VOICE_NAME, it.trim()) }
        moodPreset?.let { e.putString(KEY_MOOD_PRESET, it.trim()) }
        systemPrompt?.let { e.putString(KEY_SYSTEM_PROMPT, it.trim()) }
        safetyMode?.let { e.putString(KEY_SAFETY_MODE, it.trim()) }
        bubbleEnabled?.let { e.putBoolean(KEY_BUBBLE_ENABLED, it) }
        autoTruncateLogs?.let { e.putBoolean(KEY_AUTO_TRUNCATE, it) }
        maxLogLinesToModel?.let { e.putInt(KEY_MAX_LOG_LINES, it.coerceIn(20, 400)) }
        e.apply()
    }

    fun getLastApiLatencyMs(): Long = prefs.getLong(KEY_LAST_LATENCY_MS, -1L)
    fun getLastApiStatus(): String = prefs.getString(KEY_LAST_API_STATUS, "Untested") ?: "Untested"

    fun recordApiTestResult(result: ConnectionTestResult) {
        prefs.edit()
            .putLong(KEY_LAST_LATENCY_MS, result.latencyMs)
            .putString(KEY_LAST_API_STATUS, if (result.ok) "OK (${result.latencyMs}ms · ${result.modelId})" else "ERR ${result.statusCode}: ${redact(result.message)}")
            .apply()
    }

    // ---- Passphrase-Encrypted Backup / Restore ----

    fun exportEncryptedBackup(passphrase: String, includeSecrets: Boolean): String {
        val payload = JSONObject().apply {
            put("schema", 1)
            put("exportedAt", System.currentTimeMillis())
            put("settings", JSONObject().apply {
                val s = getSnapshot()
                put("textModel", s.textModel)
                put("liveModel", s.liveModel)
                put("voiceName", s.voiceName)
                put("moodPreset", s.moodPreset)
                put("systemPrompt", s.systemPrompt)
                put("safetyMode", s.safetyMode)
                put("autoTruncateLogs", s.autoTruncateLogs)
                put("maxLogLinesToModel", s.maxLogLinesToModel)
            })
            if (includeSecrets) {
                put("secrets", JSONObject().apply {
                    put("geminiApiKey", getGeminiApiKey())
                    put("githubToken", getGithubToken())
                    put("firebaseServiceAccountJson", getFirebaseServiceAccountJson())
                })
            }
        }
        return encryptWithPassphrase(payload.toString(), passphrase)
    }

    fun importEncryptedBackup(blob: String, passphrase: String, restoreSecrets: Boolean): Result<String> {
        return try {
            val jsonStr = decryptWithPassphrase(blob.trim(), passphrase)
            val root = JSONObject(jsonStr)
            val s = root.optJSONObject("settings")
            if (s != null) {
                saveSettings(
                    textModel = s.optString("textModel", JarvisConfig.DEFAULT_TEXT_MODEL),
                    liveModel = s.optString("liveModel", JarvisConfig.DEFAULT_LIVE_MODEL),
                    voiceName = s.optString("voiceName", JarvisConfig.DEFAULT_VOICE),
                    moodPreset = s.optString("moodPreset", "concise_engineer"),
                    systemPrompt = s.optString("systemPrompt", JarvisConfig.DEFAULT_SYSTEM_PROMPT),
                    safetyMode = s.optString("safetyMode", JarvisConfig.DEFAULT_SAFETY_MODE),
                    autoTruncateLogs = s.optBoolean("autoTruncateLogs", true),
                    maxLogLinesToModel = s.optInt("maxLogLinesToModel", 80)
                )
            }
            var restoredSecrets = false
            if (restoreSecrets) {
                val sec = root.optJSONObject("secrets")
                if (sec != null) {
                    sec.optString("geminiApiKey").takeIf { it.isNotBlank() }?.let { setGeminiApiKey(it) }
                    sec.optString("githubToken").takeIf { it.isNotBlank() }?.let { setGithubToken(it) }
                    sec.optString("firebaseServiceAccountJson").takeIf { it.isNotBlank() }?.let { setFirebaseServiceAccountJson(it) }
                    restoredSecrets = true
                }
            }
            Result.success(if (restoredSecrets) "Restored settings + encrypted secrets" else "Restored settings (secrets skipped)")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun encryptWithPassphrase(plainText: String, passphrase: String): String {
        require(passphrase.length >= 6) { "Passphrase must be at least 6 characters" }
        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val key = deriveAesKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        return JSONObject().apply {
            put("v", 1)
            put("alg", "AES-256-GCM-PBKDF2")
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
        }.toString()
    }

    private fun decryptWithPassphrase(envelopeJson: String, passphrase: String): String {
        val env = JSONObject(envelopeJson)
        val salt = Base64.decode(env.getString("salt"), Base64.NO_WRAP)
        val iv = Base64.decode(env.getString("iv"), Base64.NO_WRAP)
        val ct = Base64.decode(env.getString("ct"), Base64.NO_WRAP)
        val key = deriveAesKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 60_000, 256)
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    // ---- Secret Redaction ----

    fun redact(text: String): String {
        var out = text
        val apiKey = getGeminiApiKey()
        if (apiKey.length >= 6) out = out.replace(apiKey, "[REDACTED_GEMINI_KEY]")
        val ghToken = getGithubToken()
        if (ghToken.length >= 6) out = out.replace(ghToken, "[REDACTED_GH_TOKEN]")
        return redactStatic(out)
    }

    companion object {
        private const val PREFS_NAME = "jarvis_prefs"
        private const val ENCRYPTED_PREFS_NAME = "jarvis_encrypted_vault"

        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GITHUB_TOKEN = "github_token"
        private const val KEY_FIREBASE_SA_JSON = "firebase_service_account_json"

        private const val KEY_TEXT_MODEL = "text_model"
        private const val KEY_LIVE_MODEL = "live_model"
        private const val KEY_VOICE_NAME = "voice_name"
        private const val KEY_MOOD_PRESET = "mood_preset"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_SAFETY_MODE = "safety_mode"
        private const val KEY_BUBBLE_ENABLED = "bubble_enabled"
        private const val KEY_AUTO_TRUNCATE = "auto_truncate_logs"
        private const val KEY_MAX_LOG_LINES = "max_log_lines_to_model"
        private const val KEY_LAST_LATENCY_MS = "last_api_latency_ms"
        private const val KEY_LAST_API_STATUS = "last_api_status"

        private val REGEX_GEMINI = Regex("AIza[0-9A-Za-z\\-_]{20,}")
        private val REGEX_GH = Regex("(gh[pousr]_[0-9A-Za-z_]{20,}|github_pat_[0-9A-Za-z_]{20,})")
        private val REGEX_SK = Regex("sk-[0-9A-Za-z\\-_]{20,}")
        private val REGEX_PRIV_KEY_PEM = Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----")
        private val REGEX_PRIV_KEY_JSON = Regex("\"private_key\"\\s*:\\s*\"[^\"]*\"")
        private val REGEX_CLIENT_SECRET = Regex("\"client_secret\"\\s*:\\s*\"[^\"]*\"")
        private val REGEX_HEADER_KEY = Regex("(?i)(x-goog-api-key\\s*[:=]\\s*)\\S+")
        private val REGEX_BEARER = Regex("(?i)(Authorization\\s*[:=]\\s*Bearer\\s+)\\S+")
        private val REGEX_QUERY_KEY = Regex("([?&]key=)[^&\\s]+")

        fun redactStatic(input: String): String {
            var s = input
            s = REGEX_PRIV_KEY_PEM.replace(s, "[REDACTED_PRIVATE_KEY]")
            s = REGEX_PRIV_KEY_JSON.replace(s, "\"private_key\":\"[REDACTED]\"")
            s = REGEX_CLIENT_SECRET.replace(s, "\"client_secret\":\"[REDACTED]\"")
            s = REGEX_GEMINI.replace(s, "[REDACTED_GEMINI_KEY]")
            s = REGEX_GH.replace(s, "[REDACTED_GH_TOKEN]")
            s = REGEX_SK.replace(s, "[REDACTED_API_KEY]")
            s = REGEX_HEADER_KEY.replace(s, "$1[REDACTED]")
            s = REGEX_BEARER.replace(s, "$1[REDACTED]")
            s = REGEX_QUERY_KEY.replace(s, "$1[REDACTED]")
            return s
        }
    }
}
