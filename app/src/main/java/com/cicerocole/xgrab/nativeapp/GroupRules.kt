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

class GroupRuleStore(val file: File = File(Environment.getExternalStorageDirectory(), "Download/xgrab/group-rules.json")) {

    fun defaults(): MutableList<GroupRule> = mutableListOf(
        GroupRule("pixiv-pages", "Pixiv 多页 _pN", "", true, "suffix", """_p\d+$"""),
        GroupRule("pixiv-local-pages", "Pixiv 本地多页", ".media", true, "suffix", """_p\d+(?:_[^/]*)?$"""),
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
        if (!file.isFile) {
            out.addAll(defaults())
            save(out)
        }
        val migration = File(file.parentFile, file.name + ".local-pages-v1")
        if (!migration.exists()) {
            if (out.none { it.id == "pixiv-local-pages" }) out.add(defaults().first { it.id == "pixiv-local-pages" })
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
        File(file.parentFile, file.name + ".local-pages-v1").writeText("1")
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

// Try rules in specificity order until one actually produces a key. A scope
// match alone must not mask a later rule whose filename pattern matches.
class GalleryMatcher(rules: List<GroupRule>) {
    private val compiled = rules.filter { it.enabled }.sortedByDescending { it.scope.length }.map { rule ->
        rule to runCatching { Regex(rule.pattern, RegexOption.IGNORE_CASE) }.getOrNull()
    }
    fun key(path: String): String? {
        val folder = path.substringBeforeLast('/', "")
        val stem = File(path).nameWithoutExtension
        for ((rule, regex) in compiled) {
            val scope = rule.scope.trim().trim('/')
            if (scope.isNotBlank() && scope != "*" && !path.contains(scope)) continue
            when (rule.mode) {
                "folder" -> if (rule.pattern.isBlank() || regex?.containsMatchIn(File(folder).name) == true) return rule.id + "|" + folder
                "suffix" -> if (rule.pattern.isNotBlank() && regex?.containsMatchIn(stem) == true) return rule.id + "|" + folder + "/" + regex.replace(stem, "")
                "regex" -> {
                    val match = regex?.find(stem) ?: continue
                    val value = runCatching { match.groups["work"]?.value }.getOrNull()
                        ?: match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: match.value
                    return rule.id + "|" + folder + "/" + value
                }
            }
        }
        return null
    }
}

private val pageSuffix = Regex("""(?:^|[_\s-])p(\d+)(?=$|[_\s.()\[\]-])""", RegexOption.IGNORE_CASE)
fun explicitGalleryPage(path: String): Int? = pageSuffix.findAll(File(path).nameWithoutExtension).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
    ?: File(path).nameWithoutExtension.toIntOrNull()
fun galleryPageNumber(path: String): Int = explicitGalleryPage(path) ?: 0

/** Compare digit runs by magnitude, without parsing potentially huge post IDs. */
internal fun naturalMediaCompare(left: String, right: String): Int {
    var a = 0; var b = 0
    while (a < left.length && b < right.length) {
        if (left[a].isDigit() && right[b].isDigit()) {
            val startA = a; val startB = b
            while (a < left.length && left[a].isDigit()) a++
            while (b < right.length && right[b].isDigit()) b++
            val numberA = left.substring(startA, a).trimStart('0').ifEmpty { "0" }
            val numberB = right.substring(startB, b).trimStart('0').ifEmpty { "0" }
            val size = numberA.length.compareTo(numberB.length)
            if (size != 0) return size
            val value = numberA.compareTo(numberB)
            if (value != 0) return value
        } else {
            val value = left[a].lowercaseChar().compareTo(right[b].lowercaseChar())
            if (value != 0) return value
            a++; b++
        }
    }
    return (left.length - a).compareTo(right.length - b).takeIf { it != 0 } ?: left.compareTo(right)
}

internal fun galleryPathComparator(orders: Map<String, Int> = emptyMap(), templatePaths: Set<String> = emptySet()): Comparator<String> = Comparator { a, b ->
    // Old libraries may contain zero or lexically-generated collection_order.
    // Recognizable page filenames repair that order immediately when loading.
    fun order(path: String): Int = if (path in templatePaths) orders[path] ?: galleryPageNumber(path)
        else explicitGalleryPage(path) ?: orders[path] ?: 0
    order(a).compareTo(order(b)).takeIf { it != 0 }
        ?: naturalMediaCompare(File(a).name, File(b).name).takeIf { it != 0 }
        ?: a.compareTo(b)
}
fun sortedGallery(paths: List<String>): List<String> = paths.distinct().sortedWith(galleryPathComparator())
