package com.cicerocole.xgrab.nativeapp

import org.json.JSONObject
import java.io.File

/** Metadata inference belongs to external imports, never to captured post data. */
internal object ExternalImportRules {
    fun groupKey(path: String, mode: String, suffix: String, matcher: GalleryMatcher): String? {
        val file = File(path)
        return when (mode) {
            "file" -> null
            "folder" -> "folder|" + file.parent
            "suffix" -> runCatching {
                val regex = Regex(suffix, RegexOption.IGNORE_CASE)
                if (suffix.isBlank() || !regex.containsMatchIn(file.nameWithoutExtension)) null
                else "suffix|" + file.parent + "/" + regex.replace(file.nameWithoutExtension, "")
            }.getOrNull()
            else -> matcher.key(path)
        }
    }

    fun apply(obj: JSONObject, path: String, rule: String, template: String, sourceApp: String) {
        val file = File(path)
        val groupNames = HashMap<String, String>()
        val compatibleRule = Regex("\\(\\?<([A-Za-z][A-Za-z0-9_]*)>").replace(rule) { m ->
            val name = m.groupValues[1]
            val normalized = "g" + groupNames.size
            groupNames[name] = normalized
            "(?<$normalized>"
        }
        val match = rule.takeIf { it.isNotBlank() }?.let {
            runCatching { java.util.regex.Pattern.compile(compatibleRule).matcher(file.nameWithoutExtension).takeIf { matcher -> matcher.find() } }.getOrNull()
        }
        fun capture(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
            runCatching { match?.group(groupNames[name] ?: name) }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        fun fill(key: String, value: String?) {
            if (value != null && (obj.isNull(key) || obj.optString(key).isBlank())) obj.put(key, value)
        }
        fill("author_name", capture("author_name", "author", "nickname"))
        fill("author_id", capture("author_id", "uid", "screen"))
        fill("text", capture("text", "title"))
        fill("post_id", capture("post_id", "pid"))
        val inferred = analyzeMediaName(path, sourceApp)
        fill("post_id", inferred.postId)
        fill("author_name", inferred.author)
        fill("author_id", inferred.authorId)
        fill("text", inferred.title)
        fill("gender", inferred.gender)
        fill("style", inferred.style)
        val id = obj.optString("post_id").takeIf { !obj.isNull("post_id") && it.isNotBlank() }
        val url = if (template.isNotBlank() && id != null) template.replace("{post_id}", id).replace("{pid}", id) else inferred.postUrl
        // EhViewer requires the gallery token; a bare gid is not a valid URL.
        if (sourceApp != "ehviewer" || url?.matches(Regex("https?://(?:e-hentai\\.org|exhentai\\.org)/g/\\d+/[0-9a-fA-F]{10}/?")) == true) fill("post_url", url)
        fill("text", file.nameWithoutExtension)
    }
}
