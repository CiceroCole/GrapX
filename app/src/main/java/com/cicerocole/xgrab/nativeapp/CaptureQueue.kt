package com.cicerocole.xgrab.nativeapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

data class CaptureJob(
    val id: String,
    val postId: String,
    val url: String,
    val state: String,
    val error: String?,
)

class CaptureQueue(context: Context) {
    companion object { private val lock = Any() }
    private val prefs = context.applicationContext.getSharedPreferences("xgrab.capture.queue", Context.MODE_PRIVATE)

    fun limit(): Int = prefs.getInt("limit", 0)

    fun setLimit(value: Int) { prefs.edit().putInt("limit", value.coerceAtLeast(0)).apply() }

    fun list(): List<CaptureJob> = runCatching {
        val arr = JSONArray(prefs.getString("jobs", "[]"))
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(CaptureJob(
                    id = o.optString("id"),
                    postId = o.optString("post_id"),
                    url = o.optString("url"),
                    state = o.optString("state", "queued"),
                    error = o.optString("error").takeIf { it.isNotBlank() },
                ))
            }
        }
    }.getOrDefault(emptyList())

    fun add(urls: List<String>): List<CaptureJob> = synchronized(lock) {
        val jobs = list().toMutableList()
        for (url in urls) {
            val id = capturePostIds(url).firstOrNull() ?: continue
            val index = jobs.indexOfFirst { it.postId == id }
            if (index >= 0) {
                val old = jobs[index]
                if (old.state != "queued" && old.state != "running") {
                    jobs.removeAt(index)
                    jobs.add(old.copy(url = url, state = "queued", error = null))
                }
                continue
            }
            jobs.add(CaptureJob("device-" + id, id, url, "queued", null))
        }
        val n = limit()
        val kept = if (n > 0) jobs.filter { it.state == "queued" || it.state == "running" } +
            jobs.filter { it.state != "queued" && it.state != "running" }.takeLast(n) else jobs
        save(kept)
        kept
    }

    fun update(job: CaptureJob) = synchronized(lock) {
        val jobs = list().toMutableList()
        val index = jobs.indexOfFirst { it.id == job.id }
        if (index >= 0) jobs[index] = job else jobs.add(job)
        save(jobs)
    }

    fun retryFailed() = synchronized(lock) {
        save(list().map { if (it.state == "failed") it.copy(state = "queued", error = null) else it })
    }

    fun clearFailed() = synchronized(lock) { save(list().filter { it.state != "failed" }) }

    fun save(jobs: List<CaptureJob>) = synchronized(lock) {
        val arr = JSONArray()
        for (job in jobs) {
            arr.put(JSONObject().apply {
                put("id", job.id)
                put("post_id", job.postId)
                put("url", job.url)
                put("state", job.state)
                put("error", job.error ?: "")
            })
        }
        prefs.edit().putString("jobs", arr.toString()).apply()
    }
}

fun capturePostIds(text: String): List<String> {
    val links = Regex("""(?:https?://)?(?:www\.|mobile\.)?(?:x\.com|twitter\.com)/[^\s/]+/status/(\d{15,20})(?!\d)""", RegexOption.IGNORE_CASE)
        .findAll(text.replace("%2F", "/", ignoreCase = true)).map { it.groupValues[1] }.toList()
    val bare = text.trim().takeIf { it.matches(Regex("""\d{15,20}""")) }
    return (links + listOfNotNull(bare)).distinct()
}

object CaptureProcessor {
    private val lock = Any()
    private var running = false
    private val mutableRevision = MutableStateFlow(0)
    val revision = mutableRevision.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context, cookies: CookieStore, repo: NativeRepository) {
        synchronized(lock) {
            if (running) return
            running = true
        }
        val app = context.applicationContext
        scope.launch {
            val queue = CaptureQueue(app)
            val client = XClient(app, cookies)
            var current: CaptureJob? = null
            try {
                while (true) {
                    val job = queue.list().firstOrNull { it.state == "queued" || it.state == "running" } ?: break
                    current = job
                    queue.update(job.copy(state = "running", error = null))
                    NativeDiag.log(app, "capture.start", job.postId)
                    try {
                        val post = client.resolve(job.postId)
                        val files = client.download(post)
                        check(repo.addDownloadedPost(post, files)) { "文件已下载，但媒体入库失败，请重试" }
                        queue.update(job.copy(state = "done", error = null))
                        mutableRevision.update { it + 1 }
                        NativeDiag.log(app, "capture.done", job.postId + " files=" + files.size)
                    } catch (e: Exception) {
                        queue.update(job.copy(state = "failed", error = e.message ?: "下载失败"))
                        NativeDiag.failure(app, "capture.failed " + job.postId, e)
                    }
                    current = null
                }
            } catch (e: Exception) {
                NativeDiag.failure(app, "capture.worker.failed", e)
                current?.let { job -> runCatching { queue.update(job.copy(state = "failed", error = "任务处理失败：" + (e.message ?: e.javaClass.simpleName))) } }
            } finally {
                synchronized(lock) { running = false }
                // Covers enqueue between the empty-queue check and worker shutdown.
                if (queue.list().any { it.state == "queued" || it.state == "running" }) start(app, cookies, repo)
            }
        }
    }
}
