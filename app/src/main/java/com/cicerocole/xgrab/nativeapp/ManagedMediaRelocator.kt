package com.cicerocole.xgrab.nativeapp

import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** Repository lock must be held. The journal survives a process exit between rename and commit. */
internal class ManagedMediaRelocator(private val repo: NativeRepository) {
    private data class Move(val source: String, val target: String, val hash: String)

    fun consolidate(): Int {
        val media = repo.localMediaDir().apply { mkdirs() }.absoluteFile
        val mediaCanonical = media.canonicalFile
        val legacy = File(repo.storageRoot(), ".auto_include/X").canonicalFile
        val candidates = LinkedHashSet<String>()
        repo.openDb().use { db ->
            for (table in listOf("local_media", "auto_media")) {
                db.rawQuery("SELECT payload FROM $table", null).use { c -> while (c.moveToNext()) {
                    val obj = JSONObject(c.getString(0))
                    val gallery = obj.optJSONArray("gallery")
                    val paths = buildList {
                        add(obj.getString("path"))
                        if (gallery != null) for (i in 0 until gallery.length()) add(gallery.getString(i))
                    }
                    for (path in paths) {
                        val file = File(path)
                        // External import folders remain in place; compare canonical roots
                        // because Android exposes both /data/data and /data/user/0 aliases.
                        if (!file.isFile) continue
                        val canonical = file.canonicalFile
                        if ((canonical.path.startsWith(mediaCanonical.path + "/") && canonical.parentFile != mediaCanonical) || canonical.path.startsWith(legacy.path + "/")) candidates.add(path)
                    }
                } }
            }
        }
        if (candidates.isEmpty()) return 0
        snapshot()
        val moves = ArrayList<Move>()
        val reserved = HashMap<String, String>()
        for (path in candidates.sorted()) {
            val source = File(path)
            if (!source.isFile) continue
            val hash = contentSha256(source)
            var target = File(media, source.name)
            fun conflicts(file: File): Boolean = reserved[file.path]?.let { it != hash }
                ?: (file.exists() && (!file.isFile || contentSha256(file) != hash))
            if (conflicts(target)) target = File(media, hash + "_" + source.name)
            check(!conflicts(target)) { "目标文件冲突：${source.name}" }
            reserved[target.path] = hash
            moves.add(Move(path, target.path, hash))
        }
        repo.openDb().use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS media_relocation(source TEXT PRIMARY KEY,target TEXT NOT NULL,sha256 TEXT NOT NULL)")
            db.beginTransaction()
            try {
                for (move in moves) db.execSQL("INSERT INTO media_relocation VALUES(?,?,?)", arrayOf(move.source, move.target, move.hash))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return resume()
    }

    fun resume(): Int {
        val moves = repo.openDb().use { db ->
            val exists = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='media_relocation'", null).use { it.moveToFirst() }
            if (!exists) return 0
            buildList { db.rawQuery("SELECT source,target,sha256 FROM media_relocation ORDER BY source", null).use { c ->
                while (c.moveToNext()) add(Move(c.getString(0), c.getString(1), c.getString(2)))
            } }
        }
        if (moves.isEmpty()) return 0
        for (move in moves) materialize(move)
        commitPaths(moves)
        repo.openDb().use { db ->
            db.beginTransaction()
            try {
                for (move in moves) {
                    val source = File(move.source)
                    val target = File(move.target)
                    // Cross-filesystem copies are removed only after the path transaction commits.
                    if (source.exists()) {
                        check(source.isFile && contentSha256(source) == move.hash && contentSha256(target) == move.hash) { "迁移源文件已变化，保留两份文件" }
                        check(source.delete()) { "旧文件清理失败，稍后会重试：${source.name}" }
                    }
                    db.delete("media_relocation", "source=?", arrayOf(move.source))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return moves.size
    }

    private fun snapshot() {
        repo.openDb().use { db -> db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
        val source = repo.dbFile()
        val dest = File(source.parentFile, source.name + ".before-flatten-${System.currentTimeMillis()}.bak")
        source.copyTo(dest, overwrite = false)
    }

    private fun materialize(move: Move) {
        val source = File(move.source)
        val target = File(move.target)
        if (!target.exists()) {
            check(source.isFile && contentSha256(source) == move.hash) { "迁移源文件缺失或已变化：${source.name}" }
            target.parentFile?.mkdirs()
            if (!source.renameTo(target)) {
                val temp = File(target.parentFile, ".${move.hash}.relocating")
                try {
                    FileOutputStream(temp).use { output -> source.inputStream().use { it.copyTo(output) }; output.fd.sync() }
                    check(contentSha256(temp) == move.hash) { "迁移副本校验失败" }
                    temp.setLastModified(source.lastModified())
                    check(!target.exists() && temp.renameTo(target)) { "迁移文件保存失败" }
                } finally { temp.delete() }
            }
        }
        check(target.isFile && contentSha256(target) == move.hash) { "迁移目标校验失败：${target.name}" }
    }

    private fun commitPaths(moves: List<Move>) {
        val bySource = moves.associateBy { it.source }
        val matcher = repo.mediaGalleryMatcher()
        repo.openDb().use { db ->
            db.beginTransaction()
            try {
                for (table in listOf("local_media", "auto_media")) {
                    val updates = ArrayList<Pair<Long, JSONObject>>()
                    db.rawQuery("SELECT id,payload FROM $table", null).use { c -> while (c.moveToNext()) {
                        val obj = JSONObject(c.getString(1))
                        val oldPath = obj.getString("path")
                        val gallery = obj.optJSONArray("gallery")
                        if (oldPath !in bySource && (gallery == null || (0 until gallery.length()).none { gallery.optString(it) in bySource })) continue
                        // Freeze grouping before folder names change, including per-page legacy rows.
                        if (obj.optString("category") == "P" && obj.optString("collection_key").isBlank()) {
                            val key = matcher.key(oldPath) ?: if (gallery != null && gallery.length() > 1) "$table|${c.getLong(0)}" else null
                            if (key != null) obj.put("collection_key", key)
                        }
                        if (obj.optString("category") == "P" && obj.isNull("collection_order")) obj.put("collection_order", galleryPageNumber(oldPath))
                        bySource[oldPath]?.let { move ->
                            val target = File(move.target)
                            obj.put("path", move.target).put("uri", Uri.fromFile(target).toString()).put("filename", target.name)
                            if (!obj.has("original_path")) obj.put("original_path", move.source)
                        }
                        if (gallery != null) for (i in 0 until gallery.length()) bySource[gallery.optString(i)]?.let { gallery.put(i, it.target) }
                        updates.add(c.getLong(0) to obj)
                    } }
                    for ((id, obj) in updates) db.execSQL("UPDATE $table SET path=?,payload=? WHERE id=?", arrayOf(obj.getString("path"), obj.toString(), id))
                }
                val hasContent = hasTable(db, "media_content")
                val hasCache = hasTable(db, "content_hash_cache")
                val hasCleanup = hasTable(db, "duplicate_cleanup")
                for (move in moves) {
                    if (hasContent) db.execSQL("UPDATE media_content SET path=? WHERE path=?", arrayOf(move.target, move.source))
                    if (hasCache) db.delete("content_hash_cache", "path=?", arrayOf(move.source))
                    if (hasCleanup) db.execSQL("UPDATE duplicate_cleanup SET keeper=? WHERE keeper=?", arrayOf(move.target, move.source))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }

        }
    }

    private fun hasTable(db: android.database.sqlite.SQLiteDatabase, name: String): Boolean =
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(name)).use { it.moveToFirst() }
}
