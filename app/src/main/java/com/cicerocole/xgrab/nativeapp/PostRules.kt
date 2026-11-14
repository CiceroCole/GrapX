package com.cicerocole.xgrab.nativeapp

import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class PostRule(
    val id: String,
    val name: String,
    val scope: String,
    val enabled: Boolean,
    val pattern: String,
    val template: String,
)

class PostRuleStore(val file: File = File(Environment.getExternalStorageDirectory(), "Download/xgrab/post-rules.json")) {

    fun defaults(): MutableList<PostRule> = mutableListOf(
        PostRule("x-post", "X 推文", ".auto_include/X", true, """^(\d{15,20})$""", "https://x.com/i/status/{post_id}"),
        PostRule("pixiv-post", "Pixiv 作品", ".auto_include/pixiv", true, """^(\d{6,})""", "https://www.pixiv.net/artworks/{post_id}"),
        PostRule("pixiv-local", "Pixiv 本地媒体", ".media", true, """^(\d{6,})""", "https://www.pixiv.net/artworks/{post_id}"),
        PostRule("eh-post", "EhViewer 画廊", ".auto_include/EhViewer", true, """^(\d{6,})-""", "https://e-hentai.org/g/{post_id}/"),
    )

    fun load(): MutableList<PostRule> {
        val out = ArrayList<PostRule>()
        if (file.isFile) {
            runCatching {
                val arr = JSONArray(file.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        PostRule(
                            id = o.optString("id", "post-" + i),
                            name = o.optString("name", "原帖规则 " + (i + 1)),
                            scope = o.optString("scope"),
                            enabled = o.optBoolean("enabled", true),
                            pattern = o.optString("pattern"),
                            template = o.optString("template"),
                        )
                    )
                }
            }
        }
        if (!file.isFile) {
            out.addAll(defaults())
            save(out)
        }
        return out
    }

    fun save(items: List<PostRule>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("name", item.name)
                put("scope", item.scope)
                put("enabled", item.enabled)
                put("pattern", item.pattern)
                put("template", item.template)
            })
        }
        file.parentFile?.mkdirs()
        file.writeText(arr.toString())
        cachedRules = null
    }

    fun update(item: PostRule): MutableList<PostRule> {
        val items = load()
        val index = items.indexOfFirst { it.id == item.id }
        if (index >= 0) items[index] = item else items.add(item)
        save(items)
        return items
    }

    fun toggle(id: String): MutableList<PostRule> {
        val items = load()
        val index = items.indexOfFirst { it.id == id }
        if (index >= 0) items[index] = items[index].copy(enabled = !items[index].enabled)
        save(items)
        return items
    }

    fun remove(id: String): MutableList<PostRule> {
        val items = load()
        items.removeAll { it.id == id }
        save(items)
        return items
    }

    private var cachedRules: List<Pair<PostRule, Regex?>>? = null
    private var cacheStamp: Pair<Long, Long>? = null

    fun resolve(path: String, folderName: String, fileName: String): Pair<String, String>? {
        val stamp = file.lastModified() to file.length()
        if (cacheStamp != stamp) { cachedRules = null; cacheStamp = stamp }
        val rules = cachedRules ?: load().filter { it.enabled }.sortedByDescending { it.scope.length }
            .map { it to runCatching { Regex(it.pattern) }.getOrNull() }.also { cachedRules = it }
        val inferred by lazy { analyzeMediaName(path) }
        for ((rule, regex) in rules) {
            val scope = rule.scope.trim().trim('/')
            val normalized = path.replace('\\', '/')
            if (scope.isNotEmpty() && scope != "*" && !normalized.contains(scope)) continue
            // Keep user-edited rules authoritative. Legacy shipped rules need
            // filename-aware IDs (author_ID_pN, ID_pN_master1200, X legacy names).
            val legacyDefault = (rule.id == "pixiv-local" || rule.id == "pixiv-post") && rule.pattern == "^(\\d{6,})" && rule.template == "https://www.pixiv.net/artworks/{post_id}"
            if (legacyDefault) {
                if (inferred.postUrl?.contains("pixiv.net/") == true) return inferred.postId!! to inferred.postUrl!!
                continue
            }
            if (rule.id == "eh-post" && rule.pattern == "^(\\d{6,})-" && rule.template == "https://e-hentai.org/g/{post_id}/") {
                if (inferred.postUrl != null) return inferred.postId!! to inferred.postUrl!!
                continue
            }
            val m = regex?.find(folderName) ?: regex?.find(fileName) ?: continue
            val named = runCatching { m.groups["post_id"]?.value }.getOrNull()
            val value = named ?: m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: m.value
            if (value.isBlank()) continue
            return value to rule.template.replace("{post_id}", value).replace("{pid}", value)
        }
        return inferred.postId?.let { id -> inferred.postUrl?.let { id to it } }
    }
}
