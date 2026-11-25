package com.cicerocole.xgrab.nativeapp

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.content.ContentValues
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object BackupZip {
    fun latest(): File? = File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        .listFiles { f -> f.isFile && f.name.startsWith("xgrab-backup-") && f.name.endsWith(".zip") }
        ?.maxByOrNull { it.lastModified() }

    fun export(context: Context, repo: NativeRepository): File {
        val root = File(Environment.getExternalStorageDirectory(), "Download/xgrab").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val zip = File(root, "xgrab-backup-$stamp.zip")
        try {
            repo.openDb().use { db ->
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                ZipOutputStream(zip.outputStream()).use { output ->
                    fun add(file: File, name: String) {
                        check(file.isFile) { "备份媒体缺失：${file.name}" }
                        output.putNextEntry(ZipEntry(name))
                        file.inputStream().use { it.copyTo(output) }
                        output.closeEntry()
                    }
                    add(repo.dbFile(), "xgrab-local.db")
                    val manifest = JSONArray()
                    for (table in listOf("local_media", "auto_media")) {
                        db.rawQuery("SELECT id,payload FROM $table", null).use { c -> while(c.moveToNext()) {
                            val payload = JSONObject(c.getString(1))
                            val gallery = payload.optJSONArray("gallery")
                            val paths = buildList {
                                add(payload.optString("path").removePrefix("file://"))
                                if (gallery != null) for (i in 0 until gallery.length()) add(gallery.getString(i).removePrefix("file://"))
                            }.filter { it.isNotBlank() }.distinct()
                            val pages = JSONArray()
                            paths.forEachIndexed { page, path ->
                                val file = File(path)
                                val name = "media/$table/${c.getLong(0)}/$page/${file.name}"
                                add(file, name)
                                pages.put(JSONObject().put("file", name).put("filename", file.name))
                            }
                            manifest.put(JSONObject().put("id", c.getLong(0)).put("table", table)
                                .put("payload", payload).put("pages", pages))
                        } }
                    }
                    output.putNextEntry(ZipEntry("manifest.json"))
                    output.write(manifest.toString().toByteArray())
                    output.closeEntry()
                }
            }
        } catch (e: Exception) { zip.delete(); throw e }
        return zip
    }

    fun import(context: Context, repo: NativeRepository, uri: Uri): Int {
        val temp = File(context.cacheDir, "xgrab-restore-${System.nanoTime()}").apply { mkdirs() }
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                ZipInputStream(input).use { zip -> while(true) {
                    val entry = zip.nextEntry ?: break
                    val target = safeFile(temp, entry.name)
                    if (entry.isDirectory) target.mkdirs() else {
                        target.parentFile?.mkdirs()
                        target.outputStream().use { zip.copyTo(it) }
                    }
                    zip.closeEntry()
                } }
            } ?: error("无法读取 ZIP")
            val manifestFile = File(temp, "manifest.json")
            check(manifestFile.isFile) { "备份缺少媒体清单" }
            val legacyDb = File(temp, "xgrab-local.db")
            val entries = JSONArray(manifestFile.readText())
            val legacy = entries.length() > 0 && !entries.getJSONObject(0).has("pages")
            // Legacy archives keep metadata only in their database. Merge never overwrites rows.
            val existing = HashSet<String>()
            repo.openDb().use { db -> for(table in listOf("local_media", "auto_media")) {
                db.rawQuery("SELECT id FROM $table", null).use { c -> while(c.moveToNext()) existing.add("$table|${c.getLong(0)}") }
            } }
            if (legacy && legacyDb.isFile) DatabaseBackup.import(context, Uri.fromFile(legacyDb))
            val restoreRoot = File(repo.storageRoot(), ".auto_include/restored").apply { mkdirs() }
            var restored = 0
            repo.openDb().use { db ->
                db.beginTransaction()
                try {
                    for (i in 0 until entries.length()) {
                        val entry = entries.getJSONObject(i)
                        val id = entry.getLong("id")
                        val tables = if(legacy) listOf("local_media", "auto_media") else listOf(entry.getString("table"))
                        for(table in tables) {
                            check(table in listOf("local_media", "auto_media")) { "非法备份表名" }
                            if ("$table|$id" in existing) continue
                            val payload = if(!legacy) entry.getJSONObject("payload") else {
                                db.rawQuery("SELECT payload FROM $table WHERE id=?", arrayOf(id.toString())).use { c ->
                                    if(c.moveToFirst()) JSONObject(c.getString(0)) else null
                                } ?: continue
                            }
                            val pages = entry.optJSONArray("pages") ?: JSONArray().put(entry)
                            val paths = ArrayList<String>()
                            for(page in 0 until pages.length()) {
                                val p = pages.getJSONObject(page)
                                val source = safeFile(temp, p.getString("file"))
                                check(source.isFile) { "备份媒体缺失" }
                                // Each restore gets its own directory, so an existing file is never overwritten.
                                val mediaRoot = if (payload.optString("source_kind") == "download") repo.localMediaDir() else restoreRoot
                                val dest = if (mediaRoot == restoreRoot) File(restoreRoot, "${temp.name}/$table/$id/$page/${File(p.optString("filename", source.name)).name}")
                                    else File(mediaRoot, "${temp.name}_${id}_${page}_${File(p.optString("filename", source.name)).name}")
                                dest.parentFile?.mkdirs()
                                source.copyTo(dest, overwrite = false)
                                paths.add(dest.absolutePath)
                            }
                            if(paths.isEmpty()) continue
                            payload.put("path", paths.first()).put("uri", Uri.fromFile(File(paths.first())).toString())
                                .put("filename", File(paths.first()).name).put("gallery", if(paths.size > 1) JSONArray(paths) else JSONArray())
                            val values = ContentValues().apply { put("id", id); put("path", paths.first()); put("payload", payload.toString()) }
                            if(legacy) db.update(table, values, "id=?", arrayOf(id.toString()))
                            else check(db.insertOrThrow(table, null, values) != -1L)
                            restored++
                        }
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            repo.normalizeContentIfEnabled()
            return restored
        } finally { temp.deleteRecursively() }
    }

    private fun safeFile(root: File, name: String): File = File(root, name).also {
        check(it.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "非法压缩包路径" }
    }
}
