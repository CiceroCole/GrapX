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

class PostRuleStore {
    val file: File = File(Environment.getExternalStorageDirectory(), "Download/xgrab/post-rules.json")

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
        if (out.isEmpty()) {
            out.addAll(defaults())
            save(out)
        } else if (out.none { it.id == "pixiv-local" }) {
            out.add(defaults().first { it.id == "pixiv-local" })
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

    private val cachedRules by lazy { load().filter { it.enabled } }

    fun resolve(path: String, folderName: String, fileName: String): Pair<String, String>? {
        val rules = cachedRules
        for (rule in rules.sortedByDescending { it.scope.length }) {
            val scope = rule.scope.trim().trim('/')
            val normalized = path.replace('\\', '/')
            if (scope.isNotEmpty() && scope != "*" && !normalized.contains(scope)) continue
            val m = runCatching { Regex(rule.pattern).find(folderName) ?: Regex(rule.pattern).find(fileName) }.getOrNull() ?: continue
            val named = runCatching { m.groups["post_id"]?.value }.getOrNull()
            val value = named ?: m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: m.value
            if (value.isBlank()) continue
            return value to rule.template.replace("{post_id}", value)
        }
        return null
    }
}
