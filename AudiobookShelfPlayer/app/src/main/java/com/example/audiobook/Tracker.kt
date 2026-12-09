package com.example.audiobook

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Syncs listening progress into the tracker's GitHub gist (same JSON the tracker site/app uses). */
object Tracker {
    // ---- schema adapter: change these if your gist uses other field names ----
    private val PERCENT_KEYS = listOf("percent", "progress", "pct")
    private val TYPE_KEYS = listOf("type", "format", "kind", "medium")
    // --------------------------------------------------------------------------

    var status by mutableStateOf("")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient()
    private val mutex = Mutex()
    private val last = HashMap<String, Double>()

    private class Doc(val file: String, val root: Any, val items: JSONArray)

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun call(method: String, url: String, token: String, body: String? = null): String {
        val req = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .method(method, body?.toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { r ->
            val t = r.body?.string() ?: ""
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            return t
        }
    }

    private fun findItems(n: Any?): JSONArray? = when (n) {
        is JSONArray -> {
            val f = n.optJSONObject(0)
            if (f != null && f.has("title") && (f.has("tier") || f.has("type") || PERCENT_KEYS.any { f.has(it) })) n
            else (0 until n.length()).firstNotNullOfOrNull { findItems(n.opt(it)) }
        }
        is JSONObject -> n.keys().asSequence().firstNotNullOfOrNull { findItems(n.opt(it)) }
        else -> null
    }

    private fun load(token: String, gist: String): Doc {
        val files = JSONObject(call("GET", "https://api.github.com/gists/$gist", token)).getJSONObject("files")
        val name = files.keys().asSequence().firstOrNull { it.endsWith(".json") } ?: files.keys().next()
        val f = files.getJSONObject(name)
        var content = f.optString("content")
        if (f.optBoolean("truncated")) content = call("GET", f.getString("raw_url"), token)
        val root = JSONTokener(content).nextValue()
        val items = findItems(root) ?: throw RuntimeException("no item list found in gist")
        return Doc(name, root, items)
    }

    private fun isAudio(o: JSONObject): Boolean {
        val v = TYPE_KEYS.firstNotNullOfOrNull { k -> o.optString(k).takeIf { it.isNotEmpty() } }
        return v?.contains("audio", true) ?: true
    }

    private fun audioItems(d: Doc) =
        (0 until d.items.length()).mapNotNull { d.items.optJSONObject(it) }.filter { isAudio(it) }

    private fun match(items: List<JSONObject>, title: String, linked: String?): JSONObject? {
        linked?.let { l -> items.firstOrNull { it.optString("title") == l }?.let { return it } }
        val n = norm(title)
        items.firstOrNull { norm(it.optString("title")) == n }?.let { return it }
        return items.filter {
            val t = norm(it.optString("title"))
            t.length >= 4 && n.length >= 4 && (n.contains(t) || t.contains(n))
        }.maxByOrNull { it.optString("title").length }
    }

    /** Blocking; call off the main thread. */
    fun titles(token: String, gist: String): List<String> =
        audioItems(load(token, gist)).map { it.optString("title") }

    /** Fire-and-forget. onlyRaise = never lower the tracker's percent (used for books first opened in this player). */
    fun push(token: String, gist: String, title: String, linked: String?, pct: Double, onlyRaise: Boolean) {
        val key = "$gist|$title|$linked"
        if (last[key]?.let { Math.abs(it - pct) < 0.1 } == true) return
        scope.launch {
            mutex.withLock {
                try {
                    val d = load(token, gist) // always re-read so edits made in the tracker are kept
                    val o = match(audioItems(d), title, linked)
                    if (o == null) {
                        status = "No tracker entry matches \u201c$title\u201d \u2013 use Tracker in the player to link it"
                        return@withLock
                    }
                    val k = PERCENT_KEYS.firstOrNull { o.has(it) } ?: PERCENT_KEYS.first()
                    val cur = o.optDouble(k, 0.0)
                    val v = if (onlyRaise) maxOf(cur, pct) else pct
                    if (Math.abs(cur - v) >= 0.05) {
                        o.put(k, v)
                        val body = JSONObject().put("files",
                            JSONObject().put(d.file, JSONObject().put("content", d.root.toString()))).toString()
                        call("PATCH", "https://api.github.com/gists/$gist", token, body)
                    }
                    last[key] = pct
                    status = "Synced \u201c${o.optString("title")}\u201d \u2192 $v%"
                } catch (e: Exception) {
                    status = "Sync failed: ${e.message}"
                }
            }
        }
    }
}
