package org.freefall.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Jarvis-style long-term memory, kept in a private file
 * (filesDir/jarvis_memory.json) on the phone:
 * - notes: things the user told us / habits observed (partner memory)
 * - aliases: spoken/misspelled app names mapped to real apps
 *   ("watsapp" -> WhatsApp), learned from successful open_app calls
 * - appUsage: how often each app was opened (favourites)
 * - taskLog: recent tasks + how they ended (the AI's work diary)
 *
 * The memory feeds the brain prompt every step (compact), so the AI
 * knows the user better the more it works with them. Every operation is
 * crash-proof: any failure is a silent no-op.
 */
object MemoryStore {
    private var loaded = false
    private var file: File? = null
    private var root = JSONObject()
    private var cachedAppsLine: String? = null

    @Synchronized
    fun init(ctx: Context) {
        if (loaded) return
        loaded = true
        val f = runCatching {
            File(ctx.applicationContext.filesDir, "jarvis_memory.json")
        }.getOrNull() ?: return
        file = f
        root = runCatching {
            if (f.exists()) JSONObject(f.readText()) else JSONObject()
        }.getOrDefault(JSONObject())
        if (!root.has("notes")) root.put("notes", JSONArray())
        if (!root.has("aliases")) root.put("aliases", JSONObject())
        if (!root.has("appUsage")) root.put("appUsage", JSONObject())
        if (!root.has("taskLog")) root.put("taskLog", JSONArray())
        saveLocked()
    }

    @Synchronized
    private fun saveLocked() {
        val f = file ?: return
        runCatching { f.writeText(root.toString()) }
    }

    private fun notes(): JSONArray =
        root.optJSONArray("notes") ?: JSONArray().also { root.put("notes", it) }

    private fun aliases(): JSONObject =
        root.optJSONObject("aliases") ?: JSONObject().also { root.put("aliases", it) }

    private fun usage(): JSONObject =
        root.optJSONObject("appUsage") ?: JSONObject().also { root.put("appUsage", it) }

    private fun taskLog(): JSONArray =
        root.optJSONArray("taskLog") ?: JSONArray().also { root.put("taskLog", it) }

    /** Learned alias -> package, or null. Alias keys are lowercase. */
    @Synchronized
    fun aliasPkg(aliasLower: String): String? {
        if (!loaded) return null
        val entry = aliases().optJSONObject(aliasLower) ?: return null
        return entry.optString("pkg").ifEmpty { null }
    }

    @Synchronized
    fun learnAlias(alias: String, label: String, pkg: String) {
        if (!loaded) return
        runCatching {
            val key = alias.trim().lowercase()
            if (key.isEmpty() || key == label.trim().lowercase()) return
            aliases().put(key, JSONObject().put("label", label).put("pkg", pkg))
            saveLocked()
        }
    }

    @Synchronized
    fun bumpApp(label: String) {
        if (!loaded) return
        runCatching {
            val u = usage()
            u.put(label, u.optInt(label, 0) + 1)
            saveLocked()
        }
    }

    @Synchronized
    fun addNote(text: String) {
        if (!loaded) return
        runCatching {
            val t = text.trim()
            if (t.isEmpty()) return
            val arr = notes()
            for (i in 0 until arr.length()) {
                if (arr.optString(i) == t) return
            }
            arr.put(t)
            while (arr.length() > 12) arr.remove(0)
            saveLocked()
        }
    }

    @Synchronized
    fun recordTask(task: String, outcome: String, steps: Int) {
        if (!loaded) return
        runCatching {
            val arr = taskLog()
            arr.put(
                JSONObject()
                    .put("task", task.trim().take(80))
                    .put("outcome", outcome)
                    .put("steps", steps)
                    .put("at", System.currentTimeMillis()),
            )
            while (arr.length() > 40) arr.remove(0)
            saveLocked()
        }
    }

    @Synchronized
    fun clearAll() {
        root = JSONObject()
        root.put("notes", JSONArray())
        root.put("aliases", JSONObject())
        root.put("appUsage", JSONObject())
        root.put("taskLog", JSONArray())
        cachedAppsLine = null
        if (loaded) saveLocked()
    }

    /** Compact block injected into the brain prompt each step. */
    @Synchronized
    fun brainContext(): String {
        if (!loaded) return ""
        return runCatching {
            val sb = StringBuilder()
            val arr = taskLog()
            if (arr.length() > 0) {
                val recent = (maxOf(0, arr.length() - 5) until arr.length()).map { i ->
                    val o = arr.optJSONObject(i)
                    "'${o?.optString("task") ?: ""}' (${o?.optString("outcome") ?: ""})"
                }
                sb.append("Tumhari memory - pichle kaam: ")
                    .append(recent.joinToString(", ")).append("\n")
            }
            val favs = favApps(6)
            if (favs.isNotEmpty()) {
                sb.append("User ke pasandeeda apps: ")
                    .append(favs.joinToString(", ") { "${it.first}(${it.second})" })
                    .append("\n")
            }
            val n = notes()
            if (n.length() > 0) {
                val list = (0 until n.length()).map { n.optString(it) }
                sb.append("User ke baare me seekhi baatein: ")
                    .append(list.joinToString("; ")).append("\n")
            }
            sb.toString().trim()
        }.getOrDefault("")
    }

    private fun favApps(limit: Int): List<Pair<String, Int>> {
        val u = usage()
        val keys = u.keys()
        val favs = mutableListOf<Pair<String, Int>>()
        while (keys.hasNext()) {
            val k = keys.next()
            favs += k to u.optInt(k, 0)
        }
        return favs.sortedByDescending { it.second }.take(limit)
    }

    /** Human-readable summary for the Settings memory card. */
    @Synchronized
    fun summaryForUi(): String {
        if (!loaded) return "Memory load nahi hui."
        return runCatching {
            val sb = StringBuilder()
            val n = notes()
            if (n.length() > 0) {
                sb.append("Seekhi baatein:\n")
                for (i in 0 until n.length()) {
                    sb.append("• ").append(n.optString(i)).append("\n")
                }
            }
            val favs = favApps(8)
            if (favs.isNotEmpty()) {
                sb.append("Pasandeeda apps: ")
                    .append(favs.joinToString(", ") { "${it.first}(${it.second})" })
                    .append("\n")
            }
            val a = aliases()
            if (a.length() > 0) {
                val ks = a.keys()
                val parts = mutableListOf<String>()
                while (ks.hasNext()) {
                    val k = ks.next()
                    parts += "$k → ${a.optJSONObject(k)?.optString("label") ?: ""}"
                }
                sb.append("Seekhe naam: ").append(parts.joinToString(", ")).append("\n")
            }
            val log = taskLog()
            if (log.length() > 0) {
                sb.append("Pichle kaam:\n")
                val from = maxOf(0, log.length() - 6)
                for (i in from until log.length()) {
                    val o = log.optJSONObject(i)
                    sb.append("• ${o?.optString("task") ?: ""} → ${o?.optString("outcome") ?: ""}\n")
                }
            }
            if (sb.isEmpty()) {
                "Abhi koi memory nahi hai. Task karte-karte AI tumhari pasandeeda apps, seekhe naam (jaise watsapp→WhatsApp) aur aadat yaad rakhega."
            } else {
                sb.toString().trim()
            }
        }.getOrDefault("Memory padh nahi paya.")
    }

    /** All launchable app labels, comma-joined, for the brain prompt.
     *  Cached: the list changes rarely compared to task frequency.
     *  This is how the AI learns which apps exist on this phone. */
    fun appsPromptLine(ctx: Context): String {
        if (!loaded) return ""
        cachedAppsLine?.let { return it }
        val line = runCatching {
            val pm = ctx.applicationContext.packageManager
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            val apps = pm.queryIntentActivities(intent, 0)
            val labels = apps.mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == ctx.applicationContext.packageName) null
                else ri.loadLabel(pm).toString()
            }.distinct().sorted()
            labels.joinToString(", ").take(1800)
        }.getOrDefault("")
        cachedAppsLine = line
        return line
    }
}
