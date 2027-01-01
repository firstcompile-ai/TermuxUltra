package com.termuxultra.jarvis.memory

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persistent local memory stored strictly in app-private storage (filesDir/jarvis/memory.json).
 * Tracks project paths, user preferences, recurring setups, and capped recent command context.
 */
class JarvisMemoryStore(context: Context) {

    private val dir = File(context.applicationContext.filesDir, "jarvis").apply { mkdirs() }
    private val file = File(dir, "memory.json")
    private val lock = Any()

    private fun readRoot(): JSONObject {
        if (!file.exists()) return JSONObject()
        return try {
            JSONObject(file.readText())
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun writeRoot(obj: JSONObject) {
        file.writeText(obj.toString(2))
    }

    fun rememberFact(key: String, value: String) = synchronized(lock) {
        val root = readRoot()
        val facts = root.optJSONObject("facts") ?: JSONObject().also { root.put("facts", it) }
        facts.put(key.trim().take(64), value.trim().take(500))
        writeRoot(root)
    }

    fun getFact(key: String): String? = synchronized(lock) {
        readRoot().optJSONObject("facts")?.optString(key)?.takeIf { it.isNotBlank() }
    }

    fun recordProjectPath(name: String, path: String) = synchronized(lock) {
        val root = readRoot()
        val projects = root.optJSONObject("projects") ?: JSONObject().also { root.put("projects", it) }
        projects.put(name.trim().take(48), path.trim().take(240))
        writeRoot(root)
    }

    fun recordCommandContext(summary: String) = synchronized(lock) {
        val root = readRoot()
        val arr = root.optJSONArray("recent") ?: JSONArray()
        val next = JSONArray()
        val start = (arr.length() - 49).coerceAtLeast(0)
        for (i in start until arr.length()) next.put(arr.get(i))
        next.put(JSONObject().apply {
            put("ts", System.currentTimeMillis())
            put("s", summary.take(240))
        })
        root.put("recent", next)
        writeRoot(root)
    }

    fun buildCompactContextPrompt(): String = synchronized(lock) {
        val root = readRoot()
        val sb = StringBuilder()
        root.optJSONObject("projects")?.let { projs ->
            if (projs.length() > 0) {
                sb.append("Known projects: ")
                val keys = projs.keys()
                val items = mutableListOf<String>()
                while (keys.hasNext()) {
                    val k = keys.next()
                    items.add("$k=${projs.optString(k)}")
                }
                sb.appendLine(items.joinToString(", "))
            }
        }
        root.optJSONObject("facts")?.let { facts ->
            if (facts.length() > 0) {
                sb.append("User prefs: ")
                val keys = facts.keys()
                val items = mutableListOf<String>()
                while (keys.hasNext()) {
                    val k = keys.next()
                    items.add("$k=${facts.optString(k)}")
                }
                sb.appendLine(items.joinToString(", "))
            }
        }
        sb.toString().trim()
    }

    fun clearAll() = synchronized(lock) {
        if (file.exists()) file.delete()
    }
}
