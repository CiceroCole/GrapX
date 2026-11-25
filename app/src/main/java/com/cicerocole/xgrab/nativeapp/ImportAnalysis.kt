package com.cicerocole.xgrab.nativeapp

import org.json.JSONObject
import java.io.File

internal data class ImportPreview(val file: File, val matched: Boolean, val fields: Map<String, String>, val sources: Map<String, String>, val notice: String)

/** Preview and actual indexing use the same parser. Existing values are never overwritten. */
internal object ImportAnalysis {
    fun apply(config: SyncConfig, file: File, obj: JSONObject): ImportPreview {
        val values = LinkedHashMap<String, String>()
        val sources = LinkedHashMap<String, String>()
        var matched = false
        var notice = ""
        fun accept(result: TemplateResult, source: String) {
            if (result.error != null) notice = result.error
            if (result.matched) matched = true
            result.values.forEach { (key, value) -> if (key !in values) { values[key] = value; sources[key] = source } }
        }
        val template = config.mediaTemplates[mediaKind(mediaExt(file.name))]
        if (template?.enabled == true) accept(ImportTemplates.parse(template.text, file.name), "文件名模板")
        if (config.folderTemplate.isNotBlank()) {
            val root = File(config.path).absoluteFile
            var parent = file.parentFile
            while (parent != null && (parent.absolutePath == root.path || parent.absolutePath.startsWith(root.path + "/"))) {
                accept(ImportTemplates.parse(config.folderTemplate, parent.name), "目录模板")
                if (parent == root) break
                parent = parent.parentFile
            }
        }
        if (config.wizardVersion == 0) {
            val legacy = JSONObject()
            ExternalImportRules.apply(legacy, file.path, config.rule, config.postUrlTemplate, config.sourceApp)
            legacy.keys().forEach { key -> if (!legacy.isNull(key)) { values.putIfAbsent(key, legacy.get(key).toString()); sources.putIfAbsent(key, "兼容规则") } }
            matched = true
        } else if (config.sourceApp != "generic") {
            val inferred = analyzeMediaName(file.path, config.sourceApp)
            val inferredFields = mapOf("post_id" to inferred.postId, "post_url" to inferred.postUrl, "author_name" to inferred.author,
                "author_id" to inferred.authorId, "text" to inferred.title, "gender" to inferred.gender, "style" to inferred.style)
            inferredFields.forEach { (key, value) -> if (value != null && key !in values) { values[key] = value; sources[key] = "来源预设"; matched = true } }
        }
        val postId = values["post_id"]
        var url = config.postUrlTemplate
        if (url.isNotBlank() && postId != null) {
            url = url.replace("{post_id}", postId).replace("{pid}", postId)
            values["gallery_token"]?.let { url = url.replace("{gallery_token}", it) }
            if (!url.contains('{') && runCatching { java.net.URI(url).let { it.scheme in listOf("http", "https") && !it.host.isNullOrBlank() } }.getOrDefault(false)) {
                values["post_url"] = url; sources["post_url"] = "链接模板"
            }
        }
        val storedSources = obj.optJSONObject("field_sources") ?: JSONObject()
        values.forEach { (key, value) ->
            if (key !in setOf("ext", "ignore", "gallery_token") && (obj.isNull(key) || obj.optString(key).isBlank())) {
                obj.put(key, if (key == "media_index") value.toIntOrNull() ?: 0 else value)
                storedSources.put(key, sources[key])
            }
        }
        obj.put("field_sources", storedSources)
        val fields = listOf("author_name", "author_id", "post_id", "post_url", "text", "media_index").mapNotNull { key ->
            obj.optString(key).takeIf { !obj.isNull(key) && it.isNotBlank() }?.let { key to it }
        }.toMap()
        val pending = listOf("post_url", "author_name", "author_id").filter { fields[it].isNullOrBlank() }
        return ImportPreview(file, matched, fields, sources, notice.ifBlank {
            if (!matched) "模板未匹配；文件仍可导入，资料待补全" else if (pending.isNotEmpty()) "部分信息待补全" else "匹配成功"
        })
    }

    fun groupKey(config: SyncConfig, file: File, matcher: GalleryMatcher): String? {
        if (config.wizardVersion > 0 && config.groupMode == "suffix") {
            val obj = JSONObject(); apply(config, file, obj)
            val id = obj.optString("post_id")
            if (id.isNotBlank()) return "import|${config.id}|${file.parent}|$id"
        }
        return ExternalImportRules.groupKey(file.path, config.groupMode, config.suffixPattern, matcher)
    }

    fun preview(config: SyncConfig, limit: Int = 60): List<ImportPreview> {
        val root = File(config.path)
        require(root.isDirectory) { "请选择可读取的导入目录" }
        return root.walkTopDown().onEnter { it == root || (!it.name.startsWith(".") && config.recursive) }
            .filter { it.isFile && !it.name.startsWith(".") && mediaExt(it.name) in importExtensions }.take(limit)
            .map { apply(config, it, JSONObject()) }.toList()
    }
}
