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

    fun log(context: Context, event: String, data: String = "") {
        runCatching {
            val line = "{\"t\":" + System.currentTimeMillis() + ",\"event\":\"" + event.replace("\"", "'") + "\",\"data\":\"" + data.replace("\"", "'") + "\"}\n"
            file(context).appendText(line)
        }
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
