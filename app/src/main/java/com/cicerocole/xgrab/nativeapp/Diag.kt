package com.cicerocole.xgrab.nativeapp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object NativeDiag {
    private fun file(context: Context): File = File(context.filesDir, "xgrab-diag.jsonl")

    private val lock = Any()
    @Volatile private var installed = false
    fun install(context: Context) = synchronized(lock) {
        if (!installed) {
            val app = context.applicationContext
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                failure(app, "crash.uncaught thread=" + thread.name, error)
                previous?.uncaughtException(thread, error)
                    ?: android.os.Process.killProcess(android.os.Process.myPid())
            }
            installed = true
        }
    }
    fun log(context: Context, event: String, data: String = "") {
        runCatching {
            synchronized(lock) {
                val target = file(context)
                if (target.length() > 2 * 1024 * 1024) target.writeText("")
                target.appendText(org.json.JSONObject().apply {
                    put("t", System.currentTimeMillis()); put("event", event); put("data", data)
                }.toString() + "\n")
            }
        }
    }

    fun failure(context: Context, event: String, error: Throwable) {
        log(context, event, android.util.Log.getStackTraceString(error))
        android.util.Log.e("GrabX", event, error)
    }

    fun export(context: Context): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val dest = File(Environment.getExternalStorageDirectory(), "Download/xgrab/xgrab-diag-" + stamp + ".jsonl")
        dest.parentFile?.mkdirs()
        val source = file(context)
        if (source.isFile) source.copyTo(dest, overwrite = true) else dest.writeText("")
        return dest
    }

    fun share(context: Context, exported: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", exported)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享诊断日志"))
    }
}
