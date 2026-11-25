package com.cicerocole.xgrab.nativeapp

import android.content.Context
import android.net.Uri
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DatabaseBackup {
    fun export(context: Context): File {
        val repo = NativeRepository(context)
        repo.openDb().use { db -> db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
        val source = repo.dbFile()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val dir = File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        dir.mkdirs()
        val dest = File(dir, "xgrab-local-" + stamp + ".db")
        source.copyTo(dest, overwrite = true)
        return dest
    }

    fun import(context: Context, uri: Uri): Int {
        val repo = NativeRepository(context)
        val temp = File(context.cacheDir, "xgrab-import.db")
        context.contentResolver.openInputStream(uri)?.use { input ->
            temp.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IllegalStateException("无法读取数据库文件")
        val db = repo.openDb()
        try {
            db.execSQL("ATTACH DATABASE ? AS incoming", arrayOf(temp.absolutePath))
            var added = 0
            for (table in listOf("local_media", "auto_media")) {
                try {
                    db.execSQL("INSERT OR IGNORE INTO " + table + "(id,path,payload) SELECT id,path,payload FROM incoming." + table)
                    added += db.rawQuery("SELECT changes()", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
                    android.util.Log.d("xgrab-backup", "import " + table + " ok")
                } catch (e: Exception) {
                    android.util.Log.e("xgrab-backup", "import " + table + " failed", e)
                }
            }
            try {
                db.execSQL("INSERT OR IGNORE INTO moves(id,payload) SELECT id,payload FROM incoming.moves")
                added += db.rawQuery("SELECT changes()", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            } catch (e: Exception) {
                android.util.Log.e("xgrab-backup", "import moves failed", e)
            }
            db.execSQL("DETACH DATABASE incoming")
            db.close()
            repo.normalizeContentIfEnabled()
            return added
        } finally {
            db.close()
            temp.delete()
        }
    }
}
