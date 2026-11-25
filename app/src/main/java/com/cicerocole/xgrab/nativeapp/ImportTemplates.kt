package com.cicerocole.xgrab.nativeapp

import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.regex.Pattern

internal data class TemplateField(val label: String, val key: String, val pattern: String)
internal data class TemplateResult(val matched: Boolean, val values: Map<String, String> = emptyMap(), val error: String? = null)
data class MediaTemplate(val enabled: Boolean = false, val text: String = "")

/** A small, literal template language, not user-authored regular expressions. */
internal object ImportTemplates {
    val fields = listOf(
        TemplateField("作者昵称", "author_name", ".+?"), TemplateField("作者账号", "author_id", ".+?"),
        TemplateField("帖子ID", "post_id", "[0-9]+"), TemplateField("页码", "media_index", "[0-9]+"),
        TemplateField("标题", "text", ".+?"), TemplateField("日期", "posted_at", ".+?"),
        TemplateField("画廊令牌", "gallery_token", "[0-9a-fA-F]{10}"),
        TemplateField("扩展名", "ext", "[A-Za-z0-9]+"), TemplateField("忽略", "ignore", ".+?"),
    )
    val token = Regex("\\{([^{}]+)\\}")
    fun parse(template: String, name: String): TemplateResult = try {
        val compiled = compile(template)
        val match = compiled.first.matcher(name)
        if (!match.matches()) TemplateResult(false)
        else TemplateResult(true, compiled.second.mapNotNull { (group, key) -> match.group(group)?.let { key to it } }.toMap())
    } catch (e: IllegalArgumentException) { TemplateResult(false, error = e.message ?: "模板无效") }

    fun validationError(template: String): String? = try { compile(template); null } catch (e: IllegalArgumentException) { e.message }

    private fun compile(template: String): Pair<Pattern, List<Pair<String, String>>> {
        require(template.isNotBlank()) { "请填写模板" }
        require(template.length <= 1000) { "模板不能超过 1000 字符" }
        val groups = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()
        val regex = StringBuilder("^")
        var i = 0; var depth = 0; var lastField = false
        while (i < template.length) {
            when (val char = template[i]) {
                '[' -> { require(depth == 0) { "可选片段不支持嵌套" }; regex.append("(?:"); depth++; lastField = false; i++ }
                ']' -> { require(depth == 1) { "可选片段括号不成对" }; regex.append(")?"); depth--; lastField = false; i++ }
                '{' -> {
                    val end = template.indexOf('}', i + 1)
                    require(end > i) { "字段缺少右括号" }
                    val label = template.substring(i + 1, end)
                    val field = requireNotNull(fields.firstOrNull { it.label == label }) { "未知字段：$label" }
                    require(!lastField) { "两个字段之间请加入分隔字符" }
                    require(field.key == "ignore" || seen.add(field.key)) { "字段重复：$label" }
                    if (field.key == "ignore") regex.append("(?:.+?)") else {
                        val group = "f" + groups.size
                        regex.append("(?<").append(group).append(">").append(field.pattern).append(")")
                        groups.add(group to field.key)
                    }
                    lastField = true; i = end + 1
                }
                '}' -> throw IllegalArgumentException("多余的字段右括号")
                else -> { regex.append(Pattern.quote(char.toString())); lastField = false; i++ }
            }
        }
        require(depth == 0) { "可选片段缺少 ]" }
        regex.append('$')
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE) to groups
    }

    data class Suggestion(val config: SyncConfig, val notice: String)
    fun suggest(config: SyncConfig, sample: File, link: String): Suggestion {
        require(sample.exists()) { "请选择存在的样例文件或文件夹" }
        val uri = runCatching { URI(link.trim()) }.getOrNull()
        require(uri?.scheme in listOf("https", "http")) { "请输入有效原帖链接" }
        val host = uri!!.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty()
        val source = config.sourceApp
        val id: String
        val urlTemplate: String
        when (source) {
            "x" -> {
                require(host in listOf("x.com", "www.x.com", "twitter.com", "www.twitter.com")) { "请使用 X 原帖链接" }
                id = Regex("/status/([0-9]+)").find(path)?.groupValues?.get(1) ?: error("链接缺少帖子 ID")
                urlTemplate = "https://x.com/i/status/{post_id}"
            }
            "shaft", "pixiv" -> {
                require(host in listOf("pixiv.net", "www.pixiv.net")) { "请使用 Pixiv 作品链接" }
                id = Regex("/artworks/([0-9]+)").find(path)?.groupValues?.get(1) ?: error("链接缺少作品 ID")
                urlTemplate = "https://www.pixiv.net/artworks/{post_id}"
            }
            "ehviewer" -> {
                require(host in listOf("e-hentai.org", "exhentai.org")) { "请使用画廊链接" }
                val m = Regex("/g/([0-9]+)/([0-9a-fA-F]{10})").find(path) ?: error("画廊链接缺少 ID 或令牌")
                id = m.groupValues[1]
                // Never generalize the sample's token to unrelated galleries.
                urlTemplate = "https://$host/g/{post_id}/{gallery_token}/"
            }
            else -> error("通用目录请直接编辑文件名模板")
        }
        val candidate = if (sample.isDirectory) sample.listFiles()?.filter { it.isFile && mediaExt(it.name) in importExtensions }?.sortedBy { it.name }?.firstOrNull() else sample
        val file = candidate ?: error("样例文件夹内没有可识别媒体，请选择含媒体的作品目录")
        fun idTemplate(name: String): String? {
            val occurrences = Regex("(?<![0-9])" + Pattern.quote(id) + "(?![0-9])").findAll(name).toList()
            if (occurrences.size != 1) return null
            val m = occurrences.single()
            val before = name.substring(0, m.range.first)
            val after = name.substring(m.range.last + 1)
            return (if (before.isEmpty()) "" else "{标题}" + before.takeLastWhile { !it.isLetterOrDigit() }) + "{帖子ID}" +
                (if (source == "ehviewer" && !name.contains('.')) after.replace(Regex("^-(.+)$"), "-{标题}") else after)
                    .replace(Regex("_p[0-9]+", RegexOption.IGNORE_CASE), "[_p{页码}]")
                    .replace(Regex("\\.[A-Za-z0-9]+$"), ".{扩展名}")
        }
        val known = analyzeMediaName(file.path, source)
        val fileTemplate = when {
            source == "x" && known.postId == id -> "{作者昵称}_@{作者账号}_{帖子ID}[_p{页码}].{扩展名}"
            else -> idTemplate(file.name)
        }
        val folder = if (sample.isDirectory) sample else sample.parentFile!!
        val folderTemplate = idTemplate(folder.name)
        require(fileTemplate != null || folderTemplate != null) { "链接 ID 与样例文件/目录不对应，请重新选择；未生成规则" }
        val updatedTemplates = config.mediaTemplates.toMutableMap()
        if (fileTemplate != null && parse(fileTemplate, file.name).matched) updatedTemplates[mediaKind(mediaExt(file.name))] = MediaTemplate(true, fileTemplate)
        val folderValue = folderTemplate?.takeIf { parse(it, folder.name).matched }.orEmpty()
        require(updatedTemplates[mediaKind(mediaExt(file.name))]?.let { it.enabled && parse(it.text, file.name).matched } == true || folderValue.isNotBlank()) { "样例格式存在歧义，请用字段模板手动配置" }
        return Suggestion(config.copy(wizardVersion = 1, mediaTemplates = updatedTemplates,
            folderTemplate = folderValue, postUrlTemplate = urlTemplate,
            groupMode = if (sample.isDirectory || source == "ehviewer") "folder" else "suffix",
            sampleLink = link.trim(), samplePath = sample.path),
            "已从样例推导候选规则；请检查其他文件的预览。链接只用于校验样例，不会批量填入同一原帖。" +
                if (source == "ehviewer") " 每个画廊的令牌将从各自 .ehviewer 文件读取。" else "")
    }
}

internal val importExtensions = setOf("jpg","jpeg","png","webp","gif","bmp","avif","heic","mp4","mov","webm","mkv","m4v","ts","mp3","m4a","aac","wav","flac","ogg","opus")
