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
        val mode = context.getSharedPreferences("xgrab.storage", android.content.Context.MODE_PRIVATE).getString("mode", "shared")
        val base = if (mode == "private") File(context.filesDir, "xgrab") else File(android.os.Environment.getExternalStorageDirectory(), "Download/xgrab")
        val root = File(base, ".auto_include/X/" + post.id)
        root.mkdirs()
        val out = ArrayList<File>()
        post.media.forEachIndexed { index, m ->
            val safeAuthor = post.author.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(32)
            val safeScreen = post.screen.replace(Regex("[^A-Za-z0-9_]"), "_")
            val suffix = if (post.media.size > 1) "_p" + index else ""
            val file = File(root, safeAuthor + "_@" + safeScreen + "_" + post.id + suffix + "." + m.ext)
            if (!file.isFile || file.length() == 0L) {
                val conn = URL(m.url).openConnection() as HttpURLConnection
                conn.connectTimeout = 25000
                conn.readTimeout = 60000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                conn.setRequestProperty("Referer", "https://x.com/")
                try {
                    if (conn.responseCode !in 200..299) throw IllegalStateException("媒体下载失败 HTTP " + conn.responseCode)
                    conn.inputStream.use { input -> FileOutputStream(file).use { output -> input.copyTo(output) } }
                } finally { conn.disconnect() }
            }
            out.add(file)
            onProgress(index + 1, post.media.size)
        }
        return out
    }
}
