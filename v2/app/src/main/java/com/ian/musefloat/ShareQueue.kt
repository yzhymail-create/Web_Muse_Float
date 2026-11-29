package com.ian.musefloat

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ShareItem(val id: String, val url: String, val createdAt: Long)

class ShareQueue(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("share_queue_v2", Context.MODE_PRIVATE)

    @Synchronized fun addFromIntent(intent: Intent?): ShareItem? {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return null
        val text = listOfNotNull(
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
            intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()
        ).joinToString("\n")
        val url = extractUrl(text) ?: return null
        all().firstOrNull { it.url == url }?.let { return it }
        val item = ShareItem(UUID.randomUUID().toString(), url, System.currentTimeMillis())
        save(all() + item)
        return item
    }

    @Synchronized fun all(): List<ShareItem> = runCatching {
        val data = JSONArray(prefs.getString(KEY, "[]") ?: "[]")
        (0 until data.length()).mapNotNull { i ->
            val obj = data.optJSONObject(i) ?: return@mapNotNull null
            val url = extractUrl(obj.optString("url")) ?: return@mapNotNull null
            ShareItem(obj.optString("id"), url, obj.optLong("createdAt"))
        }
    }.getOrDefault(emptyList())

    @Synchronized fun first(): ShareItem? = all().firstOrNull()
    @Synchronized fun remove(id: String) = save(all().filterNot { it.id == id })
    @Synchronized fun clear() = save(emptyList())

    private fun save(items: List<ShareItem>) {
        val array = JSONArray()
        items.forEach { array.put(JSONObject().put("id", it.id).put("url", it.url).put("createdAt", it.createdAt)) }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    companion object {
        private const val KEY = "items"
        fun extractUrl(text: String): String? {
            val candidate = Regex("""https?://[^\\s<>"']+""", RegexOption.IGNORE_CASE)
                .find(text.take(16_384))?.value?.trimEnd('.', ',', ';', ')', ']', '}') ?: return null
            if (candidate.length > 8192) return null
            return runCatching {
                val uri = Uri.parse(candidate)
                candidate.takeIf {
                    (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
                    !uri.host.isNullOrBlank() && uri.userInfo == null
                }
            }.getOrNull()
        }
    }
}
