package com.cicerocole.xgrab.nativeapp

import java.io.File

/** Only infer fields actually encoded by a known filename or source directory. */
data class MediaNameInfo(
    val postId: String? = null,
    val postUrl: String? = null,
    val author: String? = null,
    val authorId: String? = null,
    val title: String? = null,
    val gender: String? = null,
    val style: String? = null,
)

private val xFilename = Regex("""^(.*?)_@([A-Za-z0-9_]{1,20})_(\d{15,20})(?:_|$)""")
private val pixivPage = Regex("""^(?:(.+)_)?(\d{6,10})_p\d+(?:_[^/]*)?$""", RegexOption.IGNORE_CASE)
private val pixivTitleId = Regex("""^(.+)_(\d{6,10})$""")
private val pixivPlainId = Regex("""^(\d{6,10})$""")
private val ehFolder = Regex("""^(\d{6,10})-(.+)$""")

fun analyzeMediaName(path: String, sourceApp: String = "auto"): MediaNameInfo {
    val file = File(path)
    val stem = file.nameWithoutExtension
    val parts = path.replace('\\', '/').split('/')
    val gender = when { "Boys" in parts -> "B"; "Girls" in parts -> "G"; else -> null }
    val style = when { "Comic" in parts -> "C"; "Real" in parts -> "R"; else -> null }
    xFilename.find(stem)?.let { m ->
        return MediaNameInfo(m.groupValues[3], "https://x.com/i/status/" + m.groupValues[3],
            m.groupValues[1].trim().takeIf { it.isNotEmpty() }, m.groupValues[2], gender = gender, style = style)
    }
    val folder = file.parentFile?.name.orEmpty()
    if ("EhViewer" in parts || sourceApp == "ehviewer") ehFolder.matchEntire(folder)?.let { m ->
        val id = m.groupValues[1]
        // EhViewer's download metadata stores gid and gallery token on lines 3/4.
        // A gid alone is not a usable gallery URL; never invent the missing token.
        val header = runCatching { File(file.parentFile, ".ehviewer").useLines { it.take(4).toList() } }.getOrNull()
        val token = header?.takeIf { it.getOrNull(2) == id }?.getOrNull(3)
            ?.takeIf { it.matches(Regex("[0-9a-fA-F]{10}")) }
        val title = m.groupValues[2]
        return MediaNameInfo(id, token?.let { "https://e-hentai.org/g/$id/$it/" },
            Regex("^\\[([^]]+)\\]").find(title)?.groupValues?.get(1), title = title, gender = gender, style = style)
    }
    val isPixivContext = mediaKind(mediaExt(path)) == "P" && (sourceApp in listOf("shaft", "pixiv") || parts.any { it in listOf(".media", "ShaftImages", "pixiv", "Pixiv") })
    if (isPixivContext) {
        val page = pixivPage.matchEntire(stem)
        val suffix = pixivTitleId.matchEntire(stem)
        val plain = pixivPlainId.matchEntire(stem)
        val id = page?.groupValues?.get(2) ?: suffix?.groupValues?.get(2) ?: plain?.groupValues?.get(1)
        if (id != null) return MediaNameInfo(id, "https://www.pixiv.net/artworks/$id",
            title = page?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: suffix?.groupValues?.get(1), gender = gender, style = style)
    }
    return MediaNameInfo(gender = gender, style = style)
}
