package com.cicerocole.xgrab.nativeapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class XMedia(val url: String, val category: String, val ext: String)
data class XPost(val id: String, val author: String, val screen: String, val text: String, val media: List<XMedia>)

class XClient(private val context: Context, private val cookies: CookieStore) {
    companion object {
        const val BEARER = "AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"
        const val ENDPOINT = "2ICDjqPd81tulZcYrtpTuQ/TweetResultByRestId"
        const val FEATURES = "{\"creator_subscriptions_tweet_preview_api_enabled\":true,\"tweetypie_unmention_optimization_enabled\":true,\"responsive_web_edit_tweet_api_enabled\":true,\"graphql_is_translatable_rweb_tweet_is_translatable_enabled\":true,\"view_counts_everywhere_api_enabled\":true,\"longform_notetweets_consumption_enabled\":true,\"responsive_web_twitter_article_tweet_consumption_enabled\":false,\"tweet_awards_web_tipping_enabled\":false,\"freedom_of_speech_not_reach_fetch_enabled\":true,\"standardized_nudges_misinfo\":true,\"tweet_with_visibility_results_prefer_gql_limited_actions_policy_enabled\":true,\"longform_notetweets_rich_text_read_enabled\":true,\"longform_notetweets_inline_media_enabled\":true,\"responsive_web_graphql_exclude_directive_enabled\":true,\"verified_phone_label_enabled\":false,\"responsive_web_media_download_video_enabled\":false,\"responsive_web_graphql_skip_user_profile_image_extensions_enabled\":false,\"responsive_web_graphql_timeline_navigation_enabled\":true,\"responsive_web_enhance_cards_enabled\":false}"
    }

    private fun request(url: String): String {
        val cookie = cookies.cookieHeader() ?: throw IllegalStateException("未导入 X Cookie")
        val csrf = cookie.split("; ").firstOrNull { it.startsWith("ct0=") }?.substringAfter('=') ?: ""
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 25000
        conn.readTimeout = 25000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Cookie", cookie)
        conn.setRequestProperty("Authorization", "Bearer " + BEARER)
        conn.setRequestProperty("x-csrf-token", csrf)
        conn.setRequestProperty("x-twitter-auth-type", "OAuth2Session")
        conn.setRequestProperty("x-twitter-active-user", "yes")
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
        return try {
            val status = conn.responseCode
            val text = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (status !in 200..299) {
                if (status == 401 || status == 403) throw IllegalStateException("X 登录已失效，请重新导入 Cookie")
                throw IllegalStateException("X 请求失败 HTTP " + status)
            }
            text
        } finally { conn.disconnect() }
    }

    fun resolve(id: String): XPost {
        val vars = JSONObject().apply {
            put("tweetId", id)
            put("withCommunity", false)
            put("includePromotedContent", false)
            put("withVoice", false)
        }
        val url = "https://x.com/i/api/graphql/" + ENDPOINT +
            "?variables=" + URLEncoder.encode(vars.toString(), "UTF-8") +
            "&features=" + URLEncoder.encode(FEATURES, "UTF-8")
        val root = JSONObject(request(url))
        root.optJSONArray("errors")?.let { errors ->
            val code = errors.optJSONObject(0)?.optInt("code")
            if (code in listOf(32, 89, 215)) throw IllegalStateException("X 登录已失效，请重新导入 Cookie")
            if (code == 88) throw IllegalStateException("X 请求过于频繁，请稍后重试")
        }
        var tweet = root.optJSONObject("data")?.optJSONObject("tweetResult")?.optJSONObject("result")
        if (tweet?.optJSONObject("tweet") != null) tweet = tweet.optJSONObject("tweet")
        val legacy = tweet?.optJSONObject("legacy") ?: throw IllegalStateException("帖子不可访问、已删除，或接口变化")
        val user = tweet.optJSONObject("core")?.optJSONObject("user_results")?.optJSONObject("result")
        val author = user?.optJSONObject("core")?.optString("name")?.takeIf { it.isNotBlank() }
            ?: user?.optJSONObject("legacy")?.optString("name") ?: "未知作者"
        val screen = user?.optJSONObject("core")?.optString("screen_name")?.takeIf { it.isNotBlank() }
            ?: user?.optJSONObject("legacy")?.optString("screen_name") ?: "unknown"
        val note = tweet.optJSONObject("note_tweet")?.optJSONObject("note_tweet_results")?.optJSONObject("result")?.optString("text")
        val text = note?.takeIf { it.isNotBlank() } ?: legacy.optString("full_text")
        val entities = legacy.optJSONObject("extended_entities") ?: legacy.optJSONObject("entities")
        val mediaArr = entities?.optJSONArray("media") ?: JSONArray()
        val media = ArrayList<XMedia>()
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.optJSONObject(i) ?: continue
            if (m.optString("type") == "photo") {
                val u = m.optString("media_url_https")
                if (u.isNotBlank()) {
                    val ext = if (u.contains(".png")) "png" else if (u.contains(".webp")) "webp" else "jpg"
                    media.add(XMedia(u + "?name=orig", "P", ext))
                }
            } else {
                val variants = m.optJSONObject("video_info")?.optJSONArray("variants") ?: JSONArray()
                var best: JSONObject? = null
                for (j in 0 until variants.length()) {
                    val v = variants.optJSONObject(j) ?: continue
                    if (v.optString("content_type") == "video/mp4" && v.optString("url").isNotBlank()) {
                        if (best == null || v.optLong("bitrate") > best.optLong("bitrate")) best = v
                    }
                }
                best?.optString("url")?.takeIf { it.isNotBlank() }?.let { media.add(XMedia(it, "V", "mp4")) }
            }
        }
        if (media.isEmpty()) throw IllegalStateException("帖子没有可下载媒体")
        return XPost(id, author, screen, text, media)
    }

    fun download(post: XPost, onProgress: (Int, Int) -> Unit = { _, _ -> }): List<File> {
        val root = downloadDirectory(context)
        check(root.isDirectory || root.mkdirs()) { "无法创建下载目录，请检查存储权限或空间" }
        val out = ArrayList<File>()
        post.media.forEachIndexed { index, m ->
            val safeAuthor = post.author.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").take(32)
            val safeScreen = post.screen.replace(Regex("[^A-Za-z0-9_]"), "_")
            val suffix = if (post.media.size > 1) "_p" + index else ""
            val file = File(root, safeAuthor + "_@" + safeScreen + "_" + post.id + suffix + "." + m.ext)
            // Retry actually re-downloads; a nonzero partial file is never accepted.
            val conn = URL(m.url).openConnection() as HttpURLConnection
            conn.connectTimeout = 25000
            conn.readTimeout = 60000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
            conn.setRequestProperty("Referer", "https://x.com/")
            conn.setRequestProperty("Accept-Encoding", "identity")
            val staging = File(root, ".download-" + java.util.UUID.randomUUID() + "." + m.ext)
            val stored = try {
                check(conn.responseCode == 200) { "媒体下载失败 HTTP " + conn.responseCode }
                val expected = conn.getHeaderFieldLong("Content-Length", -1)
                conn.inputStream.use { input -> saveMediaDownload(input, staging, expected) }
                NativeRepository(context).adoptDownload(staging, file)
            } finally { conn.disconnect(); staging.delete() }
            out.add(stored)
            onProgress(index + 1, post.media.size)
        }
        return out
    }
}

internal fun saveMediaDownload(input: java.io.InputStream, destination: File, expected: Long) {
    val temporary = File(destination.parentFile, "." + destination.name + ".part")
    try {
        val written = FileOutputStream(temporary).use { output ->
            val bytes = input.copyTo(output)
            output.fd.sync()
            bytes
        }
        check(written > 0L && (expected < 0L || written == expected)) { "下载文件不完整，请重试" }
        check(temporary.renameTo(destination)) { "下载完成但保存失败，请检查存储权限或空间" }
    } finally { temporary.delete() }
}

internal fun downloadDirectory(context: Context): File = NativeRepository(context).localMediaDir()
