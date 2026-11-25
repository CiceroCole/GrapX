package com.cicerocole.xgrab.nativeapp

import android.app.Activity
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Environment
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val MEDIA_EXT = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic",
    "mp4", "mov", "webm", "mkv", "m4v", "ts",
    "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus",
)

fun mediaKind(ext: String): String = when (ext.lowercase()) {
    "mp4", "mov", "webm", "mkv", "m4v", "ts" -> "V"
    "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus" -> "A"
    else -> "P"
}

fun mediaExt(path: String): String = path.substringAfterLast('.', "").lowercase()

fun stableMediaId(path: String): Long {
    var hash = -2128831035
    for (c in path) {
        hash = hash xor c.code
        hash *= 16777619
    }
    return -(1_000_000_000L + (hash.toLong() and 0xffffffffL) % 800_000_000L)
}

private fun JSONObject.optText(key: String): String? {
    if (isNull(key)) return null
    return optString(key).takeIf { it.isNotBlank() }
}

class NativeRepository(
    private val activity: Context,
    private val groupStore: GroupRuleStore = GroupRuleStore(),
    private val postStore: PostRuleStore = PostRuleStore(),
    private val syncFile: File = File(Environment.getExternalStorageDirectory(), "Download/xgrab/sync-folders.json"),
    private val databaseOverride: File? = null,
) {
    companion object { private val scanLock = Any() }
    private data class FolderSpec(
        val path: File,
        val recursive: Boolean,
        val groupMode: String,
        val suffix: String,
    )

    private val prefs = activity.getSharedPreferences("xgrab.storage", Context.MODE_PRIVATE)

    fun storageMode(): String {
        prefs.getString("mode", null)?.let { return it }
        val shared = File(Environment.getExternalStorageDirectory(), "Download/xgrab/xgrab-local.db")
        return if (shared.isFile) "shared" else "private"
    }

    fun sharedDbFile(): File = File(Environment.getExternalStorageDirectory(), "Download/xgrab/xgrab-local.db")
    fun privateDbFile(): File = activity.getDatabasePath("xgrab-local.db")

    fun dbFile(): File = databaseOverride ?: if (storageMode() == "shared") sharedDbFile() else privateDbFile()

    fun storageRoot(): File {
        return if (storageMode() == "shared") {
            File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        } else {
            File(activity.filesDir, "xgrab")
        }
    }

    fun migrateAutoInclude(): Int {
        val sourceRoot = if (storageMode() == "shared") File(activity.filesDir, "xgrab")
            else File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        return migrateMediaPaths { path ->
            val source = File(sourceRoot, ".auto_include")
            if (path.startsWith(source.absolutePath + "/")) {
                File(File(storageRoot(), ".auto_include"), path.removePrefix(source.absolutePath + "/"))
            } else null
        }
    }

    // Copy every gallery page before updating either the indexed path or payload.
    // Sources remain available if a copy or database update fails.
    private fun migrateMediaPaths(destination: (String) -> File?): Int {
        var moved = 0
        val copied = HashMap<String, String>()
        openDb().use { db ->
            db.beginTransaction()
            try {
                for (table in listOf("local_media", "auto_media")) {
                    val updates = ArrayList<Pair<Long, JSONObject>>()
                    db.rawQuery("SELECT id,payload FROM $table", null).use { c -> while(c.moveToNext()) {
                        val obj = JSONObject(c.getString(1))
                        var changed = false
                        fun copy(path: String): String {
                            copied[path]?.let { changed = true; return it }
                            val dest = destination(path) ?: return path
                            if (dest.absolutePath == path || !File(path).isFile) return path
                            dest.parentFile?.mkdirs()
                            var target = dest
                            if (target.exists()) {
                                // Keep an unrelated file with the same name intact.
                                val sourceHash = File(path).inputStream().use { stream ->
                                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                                    val buffer = ByteArray(8192)
                                    while(true) { val n = stream.read(buffer); if(n < 0) break; digest.update(buffer, 0, n) }
                                    digest.digest().joinToString("") { "%02x".format(it) }
                                }
                                target = File(dest.parentFile, sourceHash + "_" + dest.name)
                            }
                            if (!target.exists()) File(path).copyTo(target, overwrite = false)
                            changed = true
                            copied[path] = target.absolutePath
                            return target.absolutePath
                        }
                        val path = copy(obj.getString("path"))
                        val gallery = obj.optJSONArray("gallery")
                        if(gallery != null) for(i in 0 until gallery.length()) gallery.put(i, copy(gallery.getString(i)))
                        if(changed) {
                            obj.put("path", path).put("uri", Uri.fromFile(File(path)).toString()).put("filename", File(path).name)
                            updates.add(c.getLong(0) to obj)
                        }
                    } }
                    for((id, obj) in updates) {
                        db.update(table, android.content.ContentValues().apply {
                            put("path", obj.getString("path")); put("payload", obj.toString())
                        }, "id=?", arrayOf(id.toString()))
                        moved++
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return moved
    }

    fun autoFileCount(): Int {
        val root = File(storageRoot(), ".auto_include")
        if (!root.isDirectory) return 0
        return root.walkTopDown().count { it.isFile }
    }

    fun localFileCount(): Int = localMediaDir().takeIf { it.isDirectory }?.walkTopDown()?.count { it.isFile } ?: 0

    fun localMediaDir(): File {
        val root = if (storageMode() == "shared") {
            File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        } else {
            File(activity.filesDir, "xgrab")
        }
        return File(root, ".media")
    }

    fun migrateLocalMedia(): Int = migrateMediaPaths { path ->
        val dir = localMediaDir()
        if(path.startsWith(dir.absolutePath + "/")) null else File(dir, File(path).name)
    }

    fun consolidateManagedMedia(): Int = synchronized(scanLock) {
        val relocator = ManagedMediaRelocator(this)
        val resumed = relocator.resume()
        scanAutoInclude()
        // X is our legacy download directory, even if its import switch is off.
        val legacy = File(storageRoot(), ".auto_include/X")
        if (legacy.isDirectory && readFolders().none { legacy.absolutePath.startsWith(it.path.absolutePath + "/") || it.path == legacy }) {
            scanConfiguredFolders(listOf(FolderSpec(legacy, true, "suffix", "_p\\d+$")))
        }
        normalizeContentIfEnabled()
        resumed + relocator.consolidate()
    }

    internal fun mediaGalleryMatcher(): GalleryMatcher = GalleryMatcher(groupStore.load())

    fun setStorageMode(mode: String): File {
        require(mode in listOf("shared", "private"))
        val current = dbFile()
        val target = if (mode == "shared") sharedDbFile() else privateDbFile()
        if (target != current && current.isFile) {
            openDb().use { db -> db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
            openDb(target).use { db ->
                db.execSQL("ATTACH DATABASE ? AS previous", arrayOf(current.absolutePath))
                try {
                    db.beginTransaction()
                    try {
                        for(table in listOf("local_media", "auto_media", "moves", "app_state")) {
                            db.execSQL("INSERT OR IGNORE INTO $table SELECT * FROM previous.$table")
                        }
                        db.setTransactionSuccessful()
                    } finally { db.endTransaction() }
                } finally { db.execSQL("DETACH DATABASE previous") }
            }
        }
        prefs.edit().putString("mode", mode).apply()
        return target
    }

    fun openDb(file: File = dbFile()): SQLiteDatabase {
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS local_media (id INTEGER PRIMARY KEY, path TEXT NOT NULL, payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS auto_media (id INTEGER PRIMARY KEY, path TEXT NOT NULL, payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS moves (id INTEGER PRIMARY KEY, payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS app_state (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        return db
    }

    fun loadMedia(validate: Boolean = true): List<NativeMedia> {
        val db = runCatching { openDb() }.getOrElse { return emptyList() }
        val out = ArrayList<NativeMedia>()
        try {
            for (table in listOf("local_media", "auto_media")) {
                db.rawQuery("SELECT payload FROM " + table, null).use { c ->
                    while (c.moveToNext()) parse(c.getString(0))?.let(out::add)
                }
            }
        } finally { db.close() }
        val grouped = groupGalleryPages(out.sortedByDescending { it.id })
        return if (validate) grouped.filter { File(it.path).isFile } else grouped
    }

    private fun groupGalleryPages(input: List<NativeMedia>): List<NativeMedia> {
        val matcher = GalleryMatcher(groupStore.load())
        val grouped = LinkedHashMap<String, MutableList<NativeMedia>>()
        for (item in input) {
            val key = if (item.category == "P") item.collectionKey?.let { "collection|" + it } ?: matcher.key(item.path) else null
            grouped.getOrPut(key ?: "file|" + item.path) { ArrayList() }.add(item)
        }
        return grouped.values.map { group ->
            val pageOrder = group.filter { it.collectionOrder != null }.associate { it.path to it.collectionOrder!! }
            val paths = group.flatMap { it.gallery.ifEmpty { listOf(it.path) } }.distinct()
                .sortedWith(compareBy<String> { pageOrder[it] ?: galleryPageNumber(it) }.thenBy { it })
            val first = group.firstOrNull { it.path == paths.first() } ?: group.first()
            if (first.category != "P" || paths.size <= 1) first
            else first.copy(gallery = paths, favorite = group.any { it.favorite })
        }
    }

    private fun readFolders(): List<FolderSpec> {
        val config = syncFile
        val out = ArrayList<FolderSpec>()
        runCatching {
            val array = JSONArray(config.readText())
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                if (!o.optBoolean("enabled", true)) continue
                val path = o.optString("path").ifBlank { continue }
                var root = File(path.removePrefix("file://"))
                if (storageMode() == "private") {
                    val shared = File(Environment.getExternalStorageDirectory(), "Download/xgrab").absolutePath
                    if (root.absolutePath.startsWith(shared + "/")) {
                        root = File(File(activity.filesDir, "xgrab"), root.absolutePath.removePrefix(shared + "/"))
                    }
                }
                if (!root.isDirectory) continue
                val mode = o.optString("groupMode").ifBlank {
                    if (root.name == ".auto_include") "suffix" else "file"
                }
                val suffix = o.optString("suffixPattern").ifBlank { "_p\\d+$" }
                out.add(FolderSpec(root, o.optBoolean("recursive", true), mode, suffix))
            }
        }
        if (out.isEmpty() && !config.isFile) {
            val root = File(storageRoot(), ".auto_include")
            if (root.isDirectory) out.add(FolderSpec(root, true, "suffix", "_p\\d+$"))
        }
        return out
    }

    private fun importSignature(): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fun add(value: String) { digest.update(value.toByteArray()); digest.update(0.toByte()) }
        add("content-sha256-v1")
        for (config in listOf(syncFile, groupStore.file, postStore.file)) add(if(config.isFile) config.readText() else "missing:" + config.path)
        val roots = (readFolders().map { it.path } + localMediaDir()).distinctBy { it.absolutePath }
        for (root in roots) {
            add(root.absolutePath)
            if(root.isDirectory) root.walkTopDown().onEnter { it == root || !it.name.startsWith(".") }
                .filter { it.isFile }.forEach { add(it.absolutePath + "|" + it.length() + "|" + it.lastModified()) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun syncImportsIfChanged(): Boolean = synchronized(scanLock) {
        val signature = importSignature()
        if (prefs.getString("import_signature", null) == signature) return@synchronized false
        scanAutoInclude()
        prefs.edit().putString("import_signature", signature).apply()
        true
    }

    fun scanAutoInclude(): Int = synchronized(scanLock) {
        ManagedMediaRelocator(this).resume()
        // .media is owned by the app: discover orphan files as well as configured imports.
        val localAdded = scanLocalMedia()
        val count = scanConfiguredFolders()
        val updated = enrichExistingMetadata()
        if(prefs.getBoolean("content_dedup", true)) deduplicateMedia()
        NativeDiag.log(activity, "catalog.sync.done", "local_added=$localAdded metadata_updated=$updated auto_groups=$count")
        count
    }

    private fun applyNameMetadata(obj: JSONObject, path: String) {
        val info = analyzeMediaName(path)
        val resolved = postStore.resolve(path, File(path).parentFile?.name.orEmpty(), File(path).name)
        val id = resolved?.first ?: info.postId
        val url = resolved?.second ?: info.postUrl
        if (id != null) obj.put("post_id", id)
        if (url != null) obj.put("post_url", url)
        if (obj.optText("author_name") == null && info.author != null) obj.put("author_name", info.author)
        if (obj.optText("author_id") == null && info.authorId != null) obj.put("author_id", info.authorId)
        if (obj.optText("text") == null && info.title != null) obj.put("text", info.title)
        if (obj.optText("gender") == null && info.gender != null) obj.put("gender", info.gender)
        if (obj.optText("style") == null && info.style != null) obj.put("style", info.style)
    }

    private fun enrichExistingMetadata(): Int {
        var count = 0
        openDb().use { db ->
            db.beginTransaction()
            try {
                for (table in listOf("local_media", "auto_media")) {
                    val updates = ArrayList<Pair<Long, String>>()
                    db.rawQuery("SELECT id,payload FROM $table", null).use { c -> while(c.moveToNext()) {
                        val raw = c.getString(1)
                        val obj = JSONObject(raw)
                        applyNameMetadata(obj, obj.getString("path"))
                        val updated = obj.toString()
                        if (updated != JSONObject(raw).toString()) updates.add(c.getLong(0) to updated)
                    } }
                    for ((id, payload) in updates) {
                        db.execSQL("UPDATE $table SET payload=? WHERE id=?", arrayOf<Any>(payload, id))
                        count++
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return count
    }

    private fun scanLocalMedia(): Int {
        val root = localMediaDir()
        if (!root.isDirectory) return 0
        var added = 0
        openDb().use { db ->
            val known = HashSet<String>()
            for (table in listOf("local_media", "auto_media")) {
                db.rawQuery("SELECT payload FROM $table", null).use { c -> while(c.moveToNext()) {
                    val obj = JSONObject(c.getString(0))
                    known.add(obj.optString("path"))
                    obj.optJSONArray("gallery")?.let { pages -> for(i in 0 until pages.length()) known.add(pages.getString(i)) }
                } }
            }
            db.beginTransaction()
            try {
                root.walkTopDown().onEnter { it == root || !it.name.startsWith(".") }
                    .filter { it.isFile && !it.name.startsWith(".") && mediaExt(it.name) in MEDIA_EXT && it.absolutePath !in known }
                    .forEach { file ->
                        val path = file.absolutePath
                        var id = stableMediaId(path)
                        // Stable IDs are 32-bit hashes; don't overwrite an unrelated record on collision.
                        while (db.rawQuery("SELECT 1 FROM local_media WHERE id=? UNION ALL SELECT 1 FROM auto_media WHERE id=?", arrayOf(id.toString(), id.toString())).use { it.moveToFirst() }) id--
                        val obj = JSONObject().apply {
                            put("id", id); put("origin", "local"); put("path", path); put("uri", Uri.fromFile(file).toString())
                            put("filename", file.name); put("ext", mediaExt(path)); put("category", mediaKind(mediaExt(path)))
                            put("size", file.length()); put("created_at", file.lastModified()); put("favorite", false)
                            put("gallery", JSONArray())
                        }
                        applyNameMetadata(obj, path)
                        db.execSQL("INSERT INTO local_media(id,path,payload) VALUES(?,?,?)", arrayOf(id,path,obj.toString()))
                        known.add(path); added++
                    }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return added
    }

    private fun scanConfiguredFolders(folders: List<FolderSpec> = readFolders()): Int {
        if (folders.isEmpty()) return 0
        val allRoots = folders.map { it.path.absolutePath }
        val unreadableRoots = HashSet<String>()
        val matcher = GalleryMatcher(groupStore.load())
        val groups = LinkedHashMap<String, MutableList<File>>()
        for (spec in folders) {
            val nested = allRoots.filter { it != spec.path.absolutePath && it.startsWith(spec.path.absolutePath + "/") }
            val files = ArrayList<File>()
            spec.path.walkTopDown()
                .onFail { _, error ->
                    unreadableRoots.add(spec.path.absolutePath)
                    NativeDiag.failure(activity, "catalog.scan.unreadable", error)
                }
                .onEnter { dir ->
                    dir == spec.path || (!dir.name.startsWith(".") && (spec.recursive || dir.parentFile == spec.path))
                }
                .filter { it.isFile && !it.name.startsWith(".") && mediaExt(it.name) in MEDIA_EXT }
                .forEach { file ->
                    if (nested.none { file.absolutePath.startsWith(it + "/") }) files.add(file)
                }
            for (file in files) {
                val key = if (mediaKind(mediaExt(file.name)) == "P") matcher.key(file.absolutePath) else null
                groups.getOrPut(key ?: "file|" + file.absolutePath) { ArrayList() }.add(file)
            }
        }
        android.util.Log.d("xgrab-scan", "folders=" + folders.size + " groups=" + groups.size)
        val db = openDb()
        val now = System.currentTimeMillis()
        try {
            db.beginTransaction()
            val existing = HashMap<String, JSONObject>()
            db.rawQuery("SELECT payload FROM auto_media", null).use { c -> while (c.moveToNext()) {
                val old = runCatching { JSONObject(c.getString(0)) }.getOrNull() ?: continue
                existing[old.optString("path")] = old
                old.optJSONArray("gallery")?.let { pages -> for (i in 0 until pages.length()) existing[pages.optString(i)] = old }
            } }
            val scanned = HashSet<String>()
            for (groupFiles in groups.values) {
                groupFiles.sortWith(compareBy<File> { galleryPageNumber(it.absolutePath) }.thenBy { it.name })
                val first = groupFiles.first()
                val path = first.absolutePath
                val ext = mediaExt(path)
                val id = stableMediaId(path)
                val dirName = first.parentFile?.name ?: ""
                val xMatch = Regex("^(.*?)_@([A-Za-z0-9_]+)_(\\d{15,20})").find(first.name)
                val author = xMatch?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
                val postRule = postStore.resolve(path, dirName, first.name)
                val postId = postRule?.first ?: xMatch?.groupValues?.get(3) ?: ""
                val postUrl = postRule?.second
                val title = if (Regex("^\\d{6,}-").containsMatchIn(dirName)) {
                    dirName.replace(Regex("^\\d{6,}-"), "")
                } else {
                    first.name.substringBeforeLast('.', first.name)
                        .replace(Regex("_p\\d+$", RegexOption.IGNORE_CASE), "")
                }
                val gallery = JSONArray()
                groupFiles.forEach { gallery.put(it.absolutePath) }
                val previousRows = groupFiles.mapNotNull { existing[it.absolutePath] }.distinct()
                val previous = previousRows.firstOrNull()
                val obj = previous?.let { JSONObject(it.toString()) } ?: JSONObject()
                obj.apply {
                    put("id", id)
                    put("origin", "auto_sync")
                    if (postId.isNotBlank()) put("post_id", postId)
                    if (postUrl != null) put("post_url", postUrl)
                    put("media_index", 0)
                    put("path", path)
                    put("uri", Uri.fromFile(first).toString())
                    put("filename", first.name)
                    put("ext", ext)
                    put("category", mediaKind(ext))
                    if (!has("gender")) put("gender", JSONObject.NULL)
                    if (!has("style")) put("style", JSONObject.NULL)
                    for (key in listOf("gender", "style")) {
                        if (isNull(key)) previousRows.firstOrNull { !it.isNull(key) }?.let { put(key, it.get(key)) }
                    }
                    if (previousRows.any { it.optBoolean("favorite", false) }) put("favorite", true)
                    if (isNull("text") || optString("text").isBlank()) put("text", title)
                    if (isNull("author_name") || !has("author_name")) put("author_name", author ?: JSONObject.NULL)
                    put("size", groupFiles.sumOf { it.length() })
                    put("gallery", gallery)
                    put("local", true)
                    if (!has("created_at")) put("created_at", first.lastModified().takeIf { it > 0L } ?: now)
                }
                applyNameMetadata(obj, path)
                val values = android.content.ContentValues().apply {
                    put("id", id)
                    put("path", path)
                    put("payload", obj.toString())
                }
                check(db.insertWithOnConflict("auto_media", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "扫描入库失败" }
                scanned.add(path)
            }
            // Retain stale rows as pending so moved files can recover their
            // metadata by hash. Hidden missing files are not shown in the library.
            db.rawQuery("SELECT id,path FROM auto_media", null).use { c ->
                val stale = ArrayList<Long>()
                while (c.moveToNext()) {
                    val path = c.getString(1)
                    if (allRoots.any { path.startsWith(it + "/") } && unreadableRoots.none { path.startsWith(it + "/") } && path !in scanned) stale.add(c.getLong(0))
                }
                // A missing path may have been moved into .media. Keep its
                // metadata until SHA-256 reconciliation can reconnect it.
                for (id in stale) db.rawQuery("SELECT payload FROM auto_media WHERE id=?", arrayOf(id.toString())).use { c ->
                    if (c.moveToFirst()) {
                        val obj = JSONObject(c.getString(0)).put("metadata_status", "pending")
                        db.execSQL("UPDATE auto_media SET payload=? WHERE id=?", arrayOf<Any>(obj.toString(), id))
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            db.close()
        }
        return groups.size
    }

    fun addDownloadedPost(post: XPost, files: List<File>): Boolean = synchronized(scanLock) {
        require(files.size == post.media.size && files.all { it.isFile && it.length() > 0L }) { "下载文件缺失，无法入库" }
        val images = files.indices.filter { post.media[it].category == "P" }
        var success = true
        if (images.isNotEmpty()) success = storeDownloadedGroup(post.copy(media = images.map { post.media[it] }), images.map { files[it] }) && success
        for (i in files.indices.filter { post.media[it].category != "P" }) {
            success = storeDownloadedGroup(post.copy(media = listOf(post.media[i])), listOf(files[i])) && success
        }
        if(success && prefs.getBoolean("content_dedup", true)) deduplicateMedia()
        success
    }

    fun normalizeContentIfEnabled() {
        if(prefs.getBoolean("content_dedup", true)) deduplicateMedia()
    }

    fun deduplicateMedia(): DedupResult = synchronized(scanLock) {
        // Keep one schema/metadata snapshot before the first destructive merge.
        val backup = File(dbFile().parentFile, dbFile().name + ".before-sha256.bak")
        openDb().use { db ->
            if(!backup.exists()) {
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)",null).use { it.moveToFirst() }
                val temporary = File(backup.parentFile, backup.name + ".part")
                dbFile().copyTo(temporary, overwrite = true)
                check(temporary.renameTo(backup)) { "去重前数据库备份失败" }
            }
            val result = ContentDeduplicator(db).run()
            NativeDiag.log(activity,"content.dedup.done","merged=${result.recordsMerged} files=${result.filesDeleted} bytes=${result.bytesSaved}")
            result
        }
    }

    internal fun adoptDownload(staging: File, preferred: File): File = synchronized(scanLock) {
        val hash = contentSha256(staging)
        val canonical = openDb().use { db ->
            val exists = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='media_content'",null).use { it.moveToFirst() }
            if(exists) db.rawQuery("SELECT path FROM media_content WHERE sha256=?",arrayOf(hash)).use { c -> if(c.moveToFirst()) File(c.getString(0)) else null } else null
        }
        if(canonical != null && canonical.isFile && contentSha256(canonical)==hash) {
            staging.delete()
            return@synchronized canonical
        }
        var target = preferred
        if(target.exists()) {
            if(contentSha256(target)==hash) { staging.delete(); return@synchronized target }
            target = File(preferred.parentFile,preferred.nameWithoutExtension + "_" + hash + "." + preferred.extension)
        }
        if(target.exists()) {
            check(contentSha256(target)==hash) { "目标文件内容冲突" }
            staging.delete()
        } else check(staging.renameTo(target)) { "下载文件保存失败" }
        target
    }

    private fun storeDownloadedGroup(post: XPost, usable: List<File>): Boolean {
        val first = usable.first()
        val ext = mediaExt(first.absolutePath)
        val gallery = JSONArray()
        if (usable.size > 1) usable.forEach { gallery.put(it.absolutePath) }
        val obj = JSONObject().apply {
            put("id", stableMediaId(first.absolutePath))
            put("origin", "auto_sync")
            put("post_id", post.id)
            put("post_url", "https://x.com/i/status/" + post.id)
            put("media_index", 0)
            put("path", first.absolutePath)
            put("uri", Uri.fromFile(first).toString())
            put("filename", first.name)
            put("ext", ext)
            put("category", post.media.firstOrNull()?.category ?: mediaKind(ext))
            put("gender", JSONObject.NULL)
            put("style", JSONObject.NULL)
            put("text", post.text.ifBlank { JSONObject.NULL })
            put("author_name", post.author.ifBlank { JSONObject.NULL })
            put("author_id", post.screen.ifBlank { JSONObject.NULL })
            put("gallery", gallery)
            put("favorite", false)
            put("size", usable.sumOf { it.length() })
            put("created_at", first.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis())
        }
        val db = openDb()
        val mediaId = stableMediaId(first.absolutePath)
        return try {
            db.rawQuery("SELECT payload FROM auto_media WHERE id=?", arrayOf(mediaId.toString())).use { c -> if (c.moveToFirst()) {
                val old = JSONObject(c.getString(0))
                for (key in listOf("favorite", "gender", "style", "created_at", "collection_key", "text", "author_name", "author_id", "post_id", "post_url")) if (!old.isNull(key) && old.optString(key).isNotBlank()) obj.put(key, old.get(key))
            } }
            val values = android.content.ContentValues().apply {
                put("id", mediaId)
                put("path", first.absolutePath)
                put("payload", obj.toString())
            }
            db.insertWithOnConflict("auto_media", null, values, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE) != -1L
        } finally {
            db.close()
        }
    }

    fun updateMeta(id: Long, gender: String?, style: String?, favorite: Boolean?): NativeMedia? = synchronized(scanLock) {
        val item = loadMedia(validate = false).firstOrNull { it.id == id } ?: return@synchronized null
        updateMediaMeta(item, gender, style, favorite)
    }

    // A displayed gallery can combine many database rows. Persist the edit to
    // every member, including overlapping gallery records, so regrouping cannot
    // bring back another page's previous classification after a restart.
    fun updateMediaMeta(item: NativeMedia, gender: String?, style: String?, favorite: Boolean?): NativeMedia = synchronized(scanLock) {
        val paths = (item.gallery + item.path).toSet()
        var changed = 0
        openDb().use { db ->
            db.beginTransaction()
            try {
                for (table in listOf("local_media", "auto_media")) {
                    val updates = ArrayList<Pair<Long, String>>()
                    db.rawQuery("SELECT id,payload FROM $table", null).use { c -> while (c.moveToNext()) {
                        val obj = JSONObject(c.getString(1))
                        val pages = obj.optJSONArray("gallery")
                        val matches = obj.optString("path") in paths ||
                            (pages != null && (0 until pages.length()).any { pages.optString(it) in paths })
                        if (!matches) continue
                        if (gender != null) obj.put("gender", gender)
                        if (style != null) obj.put("style", style)
                        if (favorite != null) obj.put("favorite", favorite)
                        updates.add(c.getLong(0) to obj.toString())
                    } }
                    for ((id, payload) in updates) {
                        changed += db.update(table, android.content.ContentValues().apply { put("payload", payload) }, "id=?", arrayOf(id.toString()))
                    }
                }
                check(changed > 0) { "媒体记录已变化，请刷新后重试" }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        item.copy(gender = gender ?: item.gender, style = style ?: item.style, favorite = favorite ?: item.favorite)
    }

    fun deleteMedia(id: Long): Boolean {
        val db = openDb()
        val paths = HashSet<String>()
        try {
            for (table in listOf("local_media", "auto_media")) {
                db.rawQuery("SELECT payload FROM " + table + " WHERE id=?", arrayOf(id.toString())).use { c ->
                    if (c.moveToFirst()) {
                        val obj = JSONObject(c.getString(0))
                        paths.add(obj.getString("path"))
                        obj.optJSONArray("gallery")?.let { pages -> for(i in 0 until pages.length()) paths.add(pages.getString(i)) }
                    }
                }
                db.delete(table, "id=?", arrayOf(id.toString()))
            }
            db.delete("moves", "id=?", arrayOf(id.toString()))
        } finally { db.close() }
        paths.forEach { runCatching { File(it).delete() } }
        return true
    }

    private fun parseCreatedAt(o: JSONObject, path: String): Long {
        val raw = o.opt("created_at")
        val numeric = when (raw) {
            is Number -> raw.toLong()
            is String -> raw.toLongOrNull()
                ?: runCatching { java.time.Instant.parse(raw).toEpochMilli() }.getOrNull()
                ?: runCatching { java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).parse(raw)?.time }.getOrNull()
            else -> null
        }
        return numeric?.takeIf { it > 0L } ?: File(path).lastModified()
    }

    private fun parse(raw: String): NativeMedia? = runCatching {
        val o = JSONObject(raw)
        val path = o.optString("path").ifBlank { o.optString("uri").removePrefix("file://") }
        if (path.isBlank()) return null
        val g = o.optJSONArray("gallery")
        val gallery = buildList {
            if (g != null) for (i in 0 until g.length()) {
                val p = g.optString(i).removePrefix("file://")
                if (p.isNotBlank()) add(p)
            }
        }
        NativeMedia(
            id = o.optLong("id"),
            path = path,
            filename = o.optString("filename").ifBlank { File(path).name },
            category = o.optString("category", mediaKind(mediaExt(path))),
            gender = o.optText("gender"),
            style = o.optText("style"),
            text = o.optText("text"),
            author = o.optText("author_name"),
            gallery = gallery,
            ext = o.optString("ext").ifBlank { mediaExt(path) },
            favorite = o.optBoolean("favorite", false),
            size = o.optLong("size", 0L),
            duration = o.optDouble("duration", 0.0).takeIf { !it.isNaN() && it > 0.0 },
            postUrl = o.optText("post_url"),
            createdAt = parseCreatedAt(o, path),
            collectionKey = o.optText("collection_key"),
            collectionOrder = if (o.isNull("collection_order")) null else o.optInt("collection_order"),
            metadataPending = o.optString("metadata_status") == "pending",
        )
    }.getOrNull()
}

class CookieStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("xgrab.cookies", Context.MODE_PRIVATE)
    private val alias = "xgrab.cookie.key"
    private val transformation = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    fun hasCookie(): Boolean = prefs.contains("payload")
    fun count(): Int = runCatching {
        read()?.lineSequence()?.count { it.isNotBlank() && !it.startsWith("#") } ?: 0
    }.getOrDefault(0)

    fun importUri(uri: Uri): Int {
        val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: throw IllegalStateException("无法读取 Cookie 文件")
        if (text.isBlank()) throw IllegalStateException("Cookie 文件为空")
        val cipher = Cipher.getInstance(transformation)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(text.toByteArray())
        prefs.edit().putString("payload", Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)).apply()
        return count()
    }

    fun importFile(file: File): Int = importUri(Uri.fromFile(file))

    fun cookieHeader(): String? {
        val raw = read() ?: return null
        val pairs = raw.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size >= 7) parts[5] + "=" + parts[6] else null
            }
            .toList()
        return pairs.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    fun read(): String? = runCatching {
        val raw = prefs.getString("payload", null) ?: return null
        val bytes = Base64.decode(raw, Base64.NO_WRAP)
        val iv = bytes.copyOfRange(0, 12)
        val cipher = Cipher.getInstance(transformation)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)))
    }.getOrNull()

    fun clear() { prefs.edit().remove("payload").apply() }
}
