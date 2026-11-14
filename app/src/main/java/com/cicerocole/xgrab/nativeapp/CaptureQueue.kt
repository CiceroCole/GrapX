package com.cicerocole.xgrab.nativeapp

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineExceptionHandler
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

    fun add(urls: List<String>): List<CaptureJob> {
        val jobs = list().toMutableList()
        for (url in urls) {
            val id = Regex("(\\d{15,20})").find(url)?.groupValues?.get(1) ?: continue
            val index = jobs.indexOfFirst { it.postId == id }
            if (index >= 0) {
                val old = jobs[index]
                if (old.state == "done" || old.state == "failed") {
                    jobs[index] = old.copy(state = "queued", error = null)
                }
                continue
            }
            jobs.add(CaptureJob("device-" + id, id, url, "queued", null))
        }
        val n = limit()
        save(if (n > 0) jobs.takeLast(n) else jobs)
        return if (n > 0) jobs.takeLast(n) else jobs
    }

    fun update(job: CaptureJob) {
        val jobs = list().toMutableList()
        val index = jobs.indexOfFirst { it.id == job.id }
        if (index >= 0) jobs[index] = job else jobs.add(job)
        save(jobs)
    }

    fun save(jobs: List<CaptureJob>) {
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

object CaptureProcessor {
    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
        android.util.Log.e("xgrab-capture", "capture worker failed", e)
    })

    fun start(activity: Activity, cookies: CookieStore, repo: NativeRepository, onChanged: () -> Unit) {
        if (!running.compareAndSet(false, true)) return
        scope.launch {
            val queue = CaptureQueue(activity)
            val client = XClient(activity, cookies)
            var changed = false
            try {
                while (true) {
                    val job = queue.list().firstOrNull { it.state == "queued" || it.state == "running" } ?: break
                    queue.update(job.copy(state = "running", error = null))
                    notify(onChanged)
                    try {
                        val post = client.resolve(job.postId)
                        client.download(post)
                        queue.update(job.copy(state = "done", error = null))
                        changed = true
                    } catch (e: Exception) {
                        queue.update(job.copy(state = "failed", error = e.message ?: "下载失败"))
                        notify(onChanged)
                    }
                }
                if (changed) runCatching { repo.scanAutoInclude() }
                    .onFailure { android.util.Log.e("xgrab-capture", "post-download scan failed", it) }
            } finally {
                running.set(false)
                notify(onChanged)
            }
        }
    }

    private fun notify(onChanged: () -> Unit) {
        Handler(Looper.getMainLooper()).post { onChanged() }
    }
}
