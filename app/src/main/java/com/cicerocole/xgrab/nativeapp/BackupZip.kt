package com.cicerocole.xgrab.nativeapp

import android.app.Activity
import android.net.Uri
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object BackupZip {
    fun latest(): java.io.File? {
        val root = File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        return root.listFiles { f -> f.isFile && f.name.startsWith("xgrab-backup-") && f.name.endsWith(".zip") }
            ?.maxByOrNull { it.lastModified() }
    }

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    fun export(activity: Activity, repo: NativeRepository): File {
        repo.openDb().use { db -> db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
        val root = File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        root.mkdirs()
        val zip = File(root, "xgrab-backup-" + stamp() + ".zip")
        val media = repo.loadMedia()
        android.util.Log.d("xgrab-backup", "export start " + zip.absolutePath)
        ZipOutputStream(FileOutputStream(zip)).use { zos ->
            fun add(file: File, name: String) {
                if (!file.isFile) return
                zos.putNextEntry(ZipEntry(name))
                FileInputStream(file).use { it.copyTo(zos) }
                zos.closeEntry()
            }
            add(repo.dbFile(), "xgrab-local.db")
            val manifest = JSONArray()
            var index = 0
            for (item in media) {
                val file = File(item.path)
                if (!file.isFile) continue
                val name = "media/" + item.id + "_" + file.name
                add(file, name)
                manifest.put(JSONObject().apply {
                    put("id", item.id)
                    put("file", name)
                    put("filename", file.name)
                    put("category", item.category)
                    put("text", item.text)
                })
                index++
            }
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifest.toString().toByteArray())
            zos.closeEntry()
        }
        android.util.Log.d("xgrab-backup", "export done " + zip.length())
        return zip
    }

    fun import(activity: Activity, repo: NativeRepository, uri: Uri): Int {
        val temp = File(activity.cacheDir, "xgrab-restore-" + System.currentTimeMillis())
        temp.mkdirs()
        activity.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val target = File(temp, entry.name)
                    if (!target.canonicalPath.startsWith(temp.canonicalPath + File.separator)) {
                        throw IllegalStateException("非法压缩包路径")
                    }
                    if (entry.isDirectory) target.mkdirs() else {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { zis.copyTo(it) }
                    }
                    zis.closeEntry()
                }
            }
        } ?: throw IllegalStateException("无法读取 ZIP")
        android.util.Log.d("xgrab-backup", "import start " + temp.absolutePath)
        val dbFile = File(temp, "xgrab-local.db")
        if (dbFile.isFile) DatabaseBackup.import(activity, Uri.fromFile(dbFile))
        val manifestFile = File(temp, "manifest.json")
        var restored = 0
        if (manifestFile.isFile) {
            val mediaRoot = File(Environment.getExternalStorageDirectory(), "Download/xgrab/.media")
            mediaRoot.mkdirs()
            val db = repo.openDb()
            try {
                val arr = JSONArray(manifestFile.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val src = File(temp, o.optString("file"))
                    if (!src.isFile) continue
                    val dest = File(mediaRoot, o.optString("filename", src.name))
                    if (!dest.exists()) src.copyTo(dest)
                    val id = o.optLong("id")
                    val uriText = Uri.fromFile(dest).toString()
                    for (table in listOf("local_media", "auto_media")) {
                        db.rawQuery("SELECT payload FROM " + table + " WHERE id=?", arrayOf(id.toString())).use { c ->
                            if (c.moveToFirst()) {
                                val payload = JSONObject(c.getString(0))
                                payload.put("path", dest.absolutePath)
                                payload.put("uri", uriText)
                                payload.put("filename", dest.name)
                                val values = android.content.ContentValues().apply {
                                    put("path", dest.absolutePath)
                                    put("payload", payload.toString())
                                }
                                db.update(table, values, "id=?", arrayOf(id.toString()))
                            }
                        }
                    }
                    restored++
                }
            } finally { db.close() }
        }
        android.util.Log.d("xgrab-backup", "import done " + restored)
        temp.deleteRecursively()
        return restored
    }
}
