package com.cicerocole.xgrab.nativeapp

import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class GroupRule(
    val id: String,
    val name: String,
    val scope: String,
    val enabled: Boolean,
    val mode: String,
    val pattern: String,
)

class GroupRuleStore {
    val file: File = File(Environment.getExternalStorageDirectory(), "Download/xgrab/group-rules.json")

    fun defaults(): MutableList<GroupRule> = mutableListOf(
        GroupRule("pixiv-pages", "Pixiv 多页 _pN", ".auto_include", true, "suffix", """_p\d+$"""),
        GroupRule("pixiv-master", "Pixiv _pN_作者", "", true, "suffix", """_p\d+_[^/]+$"""),
        GroupRule("x-tweet", "X 推文目录", ".auto_include/X", true, "folder", """^\d{15,20}$"""),
        GroupRule("eh-folder", "EhViewer 画廊目录", ".auto_include/EhViewer", true, "folder", """^\d{6,}-"""),
        GroupRule("shaft-pages", "Shaft 多页 _pN", ".auto_include/ShaftImages", true, "suffix", """_p\d+$"""),
        GroupRule("generic-folder", "按文件夹分组（可选）", "", false, "folder", ""),
        GroupRule("generic-suffix", "通用多页后缀（可选）", "", false, "suffix", """(?:_p|-)\d+$"""),
        GroupRule("regex-work", "自定义正则捕获 work（可选）", "", false, "regex", """^(?<work>.+?)(?:_p\d+)?$"""),
    )

    fun load(): MutableList<GroupRule> {
        val out = ArrayList<GroupRule>()
        if (file.isFile) {
            runCatching {
                val arr = JSONArray(file.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        GroupRule(
                            id = o.optString("id", "rule-" + i),
                            name = o.optString("name", "规则 " + (i + 1)),
                            scope = o.optString("scope"),
                            enabled = o.optBoolean("enabled", true),
                            mode = o.optString("mode", "suffix"),
                            pattern = o.optString("pattern"),
                        )
                    )
                }
            }
        }
        if (out.isEmpty()) {
            out.addAll(defaults())
            save(out)
        } else if (out.none { it.id == "pixiv-master" }) {
            out.add(defaults().first { it.id == "pixiv-master" })
            save(out)
        }
        return out
    }

    fun save(items: List<GroupRule>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("name", item.name)
                put("scope", item.scope)
                put("enabled", item.enabled)
                put("mode", item.mode)
                put("pattern", item.pattern)
            })
        }
        file.parentFile?.mkdirs()
        file.writeText(arr.toString())
    }

    fun update(item: GroupRule): MutableList<GroupRule> {
        val items = load()
        val index = items.indexOfFirst { it.id == item.id }
        if (index >= 0) items[index] = item else items.add(item)
        save(items)
        return items
    }

    fun toggle(id: String): MutableList<GroupRule> {
        val items = load()
        val index = items.indexOfFirst { it.id == id }
        if (index >= 0) items[index] = items[index].copy(enabled = !items[index].enabled)
        save(items)
        return items
    }

    fun remove(id: String): MutableList<GroupRule> {
        val items = load()
        items.removeAll { it.id == id }
        save(items)
        return items
    }

    fun matches(rule: GroupRule, path: String, folderName: String): Boolean {
        if (!rule.enabled) return false
        val scope = rule.scope.trim().trim('/')
        if (scope.isNotEmpty() && scope != "*") {
            val p = path.replace('\\', '/')
            if (!(p.contains("/" + scope + "/") || p.startsWith(scope + "/") || p.contains(scope))) return false
        }
        if (rule.mode == "folder" && rule.pattern.isNotBlank()) {
            return runCatching { Regex(rule.pattern, RegexOption.IGNORE_CASE).containsMatchIn(folderName) }.getOrDefault(false)
        }
        return true
    }

    fun key(rule: GroupRule, path: String, folder: String, stem: String): String? {
        return when (rule.mode) {
            "folder" -> folder
            "suffix" -> {
                if (rule.pattern.isBlank()) null
                else runCatching {
                    val regex = Regex(rule.pattern, RegexOption.IGNORE_CASE)
                    if (!regex.containsMatchIn(stem)) return null
                    val base = regex.replace(stem, "")
                    if (base == stem) null else folder + "/" + base
                }.getOrNull()
            }
            "regex" -> {
                val match = runCatching { Regex(rule.pattern).find(stem) }.getOrNull() ?: return null
                val named = runCatching { match.groups["work"]?.value }.getOrNull()
                val value = named ?: match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: match.value
                folder + "/" + value
            }
            else -> null
        }
    }
}
