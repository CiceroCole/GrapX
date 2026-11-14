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
    "mp4", "mov", "webm", "mkv", "m4v",
    "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus",
)

fun mediaKind(ext: String): String = when (ext.lowercase()) {
    "mp4", "mov", "webm", "mkv", "m4v" -> "V"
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

class NativeRepository(private val activity: Activity) {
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

    fun dbFile(): File = if (storageMode() == "shared") sharedDbFile() else privateDbFile()

    fun storageRoot(): File {
        return if (storageMode() == "shared") {
            File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        } else {
            File(activity.filesDir, "xgrab")
        }
    }

    fun migrateAutoInclude(): Int {
        android.util.Log.d("xgrab-migrate", "auto start mode=" + storageMode())
        val target = storageRoot()
        val source = if (storageMode() == "shared") File(activity.filesDir, "xgrab") else File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        val from = File(source, ".auto_include")
        val to = File(target, ".auto_include")
        if (!from.isDirectory) { android.util.Log.d("xgrab-migrate", "no source " + from.absolutePath); return 0 }
        var moved = 0
        var sourceCount = 0
        from.walkTopDown().filter { it.isFile }.forEach { file ->
            sourceCount++
            val rel = file.relativeTo(from)
            val dest = File(to, rel.path)
            dest.parentFile?.mkdirs()
            if (!dest.exists()) {
                runCatching { file.copyTo(dest, overwrite = false) }
                    .onSuccess { moved++ }
                    .onFailure { android.util.Log.e("xgrab-migrate", "copy failed " + file + " -> " + dest + ": " + it) }
            }
        }
        android.util.Log.d("xgrab-migrate", "source files=" + sourceCount)
        val db = openDb()
        try {
            val rows = db.rawQuery("SELECT id,payload FROM auto_media", null)
            val updates = ArrayList<Pair<Long, JSONObject>>()
            rows.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val obj = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
                    val path = obj.optString("path")
                    if (path.startsWith(source.absolutePath + "/")) {
                        val newPath = target.absolutePath + path.removePrefix(source.absolutePath)
                        obj.put("path", newPath)
                        obj.put("uri", Uri.fromFile(File(newPath)).toString())
                        updates.add(id to obj)
                    }
                }
            }
            for ((id, obj) in updates) {
                db.update("auto_media", android.content.ContentValues().apply { put("payload", obj.toString()) }, "id=?", arrayOf(id.toString()))
            }
        } finally { db.close() }
        android.util.Log.d("xgrab-migrate", "auto done moved=" + moved + " target=" + to.absolutePath)
        return moved
    }

    fun autoFileCount(): Int {
        val root = File(storageRoot(), ".auto_include")
        if (!root.isDirectory) return 0
        return root.walkTopDown().count { it.isFile }
    }

    fun localFileCount(): Int = localMediaDir().listFiles()?.count { it.isFile } ?: 0

    fun localMediaDir(): File {
        val root = if (storageMode() == "shared") {
            File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        } else {
            File(activity.filesDir, "xgrab")
        }
        return File(root, ".media")
    }

    fun migrateLocalMedia(): Int {
        val dir = localMediaDir()
        dir.mkdirs()
        val db = openDb()
        var moved = 0
        try {
            val rows = db.rawQuery("SELECT id,payload FROM local_media", null)
            val updates = ArrayList<Pair<Long, JSONObject>>()
            rows.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val obj = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
                    val path = obj.optString("path")
                    if (path.isBlank() || path.startsWith(dir.absolutePath + "/")) continue
                    val source = File(path)
                    if (!source.isFile) continue
                    val dest = File(dir, source.name)
                    if (!dest.exists()) {
                        runCatching { source.copyTo(dest, overwrite = false) }.getOrElse { continue }
                    }
                    obj.put("path", dest.absolutePath)
                    obj.put("uri", Uri.fromFile(dest).toString())
                    updates.add(id to obj)
                }
            }
            for ((id, obj) in updates) {
                val values = android.content.ContentValues().apply { put("payload", obj.toString()) }
                db.update("local_media", values, "id=?", arrayOf(id.toString()))
                moved++
            }
        } finally { db.close() }
        return moved
    }

    fun setStorageMode(mode: String): File {
        val current = dbFile()
        val target = if (mode == "shared") sharedDbFile() else privateDbFile()
        if (target != current) {
            target.parentFile?.mkdirs()
            if (current.isFile) current.copyTo(target, overwrite = true)
        }
        prefs.edit().putString("mode", mode).apply()
        return target
    }

    fun openDb(): SQLiteDatabase {
        dbFile().parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile(), null)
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
        val store = GroupRuleStore()
        val rules = store.load().filter { it.enabled }
        fun pageInfo(item: NativeMedia): Pair<String, Int>? {
            if (item.category != "P") return null
            val path = item.path
            val folder = path.substringBeforeLast('/', "")
            val file = path.substringAfterLast('/')
            val stem = file.substringBeforeLast('.', file)
            val rule = rules.filter { store.matches(it, path, folder.substringAfterLast('/')) }.maxByOrNull { it.scope.length }
            val ruleKey = rule?.let { store.key(it, path, folder, stem) }?.let { "rule|" + rule.id + "|" + it }
            val suffixKey = runCatching {
                val m = Regex("""^(.*)_p(\d+)(?:_[^/]*)?$""", RegexOption.IGNORE_CASE).matchEntire(stem)
                if (m != null) folder + "|" + m.groupValues[1].lowercase() to (m.groupValues[2].toIntOrNull() ?: 0) else null
            }.getOrNull()
            if (ruleKey != null) {
                val idx = Regex("""_p(\d+)(?:_[^/]*)?$""", RegexOption.IGNORE_CASE).find(stem)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                return ruleKey to idx
            }
            return suffixKey
        }
        val pages = HashMap<String, MutableList<Pair<Int, NativeMedia>>>()
        for (item in input) {
            val info = pageInfo(item) ?: continue
            pages.getOrPut(info.first) { ArrayList() }.add(info.second to item)
        }
        val result = ArrayList<NativeMedia>(input.size)
        val seen = HashSet<String>()
        for (item in input) {
            val info = pageInfo(item)
            if (info == null) { result.add(item); continue }
            if (!seen.add(info.first)) continue
            val group = pages[info.first]?.sortedBy { it.first } ?: listOf(info.second to item)
            if (group.size <= 1) result.add(item)
            else result.add(item.copy(path = group.first().second.path, id = group.first().second.id, gallery = group.map { it.second.path }))
        }
        return result
    }

    private fun readFolders(): List<FolderSpec> {
        val config = File(Environment.getExternalStorageDirectory(), "Download/xgrab/sync-folders.json")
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
        if (out.isEmpty()) {
            val root = File(Environment.getExternalStorageDirectory(), "Download/xgrab/.auto_include")
            if (root.isDirectory) out.add(FolderSpec(root, true, "suffix", "_p\\d+$"))
        }
        return out
    }

    fun scanAutoInclude(): Int {
        val folders = readFolders()
        if (folders.isEmpty()) return 0
        val allRoots = folders.map { it.path.absolutePath }
        val groupStore = GroupRuleStore()
        val groupRules = groupStore.load().filter { it.enabled }
        val postStore = PostRuleStore()
        val groups = LinkedHashMap<String, MutableList<File>>()
        for (spec in folders) {
            val nested = allRoots.filter { it != spec.path.absolutePath && it.startsWith(spec.path.absolutePath + "/") }
            val files = ArrayList<File>()
            spec.path.walkTopDown()
                .onEnter { dir ->
                    dir == spec.path || (!dir.name.startsWith(".") && (spec.recursive || dir.parentFile == spec.path))
                }
                .filter { it.isFile && mediaExt(it.name) in MEDIA_EXT }
                .forEach { file ->
                    if (nested.none { file.absolutePath.startsWith(it + "/") }) files.add(file)
                }
            for (file in files) {
                val dir = file.parentFile ?: continue
                val stem = file.name.substringBeforeLast('.', file.name)
                val eh = Regex("^(\\d{6,}-|\\d{15,20}$)").containsMatchIn(dir.name)
                val rule = groupRules.filter { groupStore.matches(it, file.absolutePath, dir.name) }.maxByOrNull { it.scope.length }
                val ruleKey = rule?.let { r -> groupStore.key(r, file.absolutePath, dir.absolutePath, stem)?.let { "rule|" + r.id + "|" + it } }
                val key = ruleKey ?: when (spec.groupMode) {
                    "folder" -> spec.path.absolutePath + "|" + dir.absolutePath
                    "suffix" -> if (eh) {
                        spec.path.absolutePath + "|" + dir.absolutePath
                    } else {
                        spec.path.absolutePath + "|" + dir.absolutePath + "/" +
                            stem.replace(Regex(spec.suffix, RegexOption.IGNORE_CASE), "")
                    }
                    else -> spec.path.absolutePath + "|" + file.absolutePath
                }
                groups.getOrPut(key) { ArrayList() }.add(file)
            }
        }
        android.util.Log.d("xgrab-scan", "folders=" + folders.size + " groups=" + groups.size)
        val db = openDb()
        val now = System.currentTimeMillis()
        try {
            db.beginTransaction()
            db.delete("auto_media", null, null)
            for (groupFiles in groups.values) {
                groupFiles.sortBy { it.name }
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
                val obj = JSONObject().apply {
                    put("id", id)
                    put("origin", "auto_sync")
                    put("post_id", postId)
                    put("post_url", postUrl ?: JSONObject.NULL)
                    put("media_index", 0)
                    put("path", path)
                    put("uri", Uri.fromFile(first).toString())
                    put("filename", first.name)
                    put("ext", ext)
                    put("category", mediaKind(ext))
                    put("gender", JSONObject.NULL)
                    put("style", JSONObject.NULL)
                    put("text", title)
                    put("author_name", author ?: JSONObject.NULL)
                    put("gallery", gallery)
                    put("local", true)
                    put("created_at", first.lastModified().takeIf { it > 0L } ?: now)
                }
                val values = android.content.ContentValues().apply {
                    put("id", id)
                    put("path", path)
                    put("payload", obj.toString())
                }
                db.insertWithOnConflict("auto_media", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            db.close()
        }
        return groups.size
    }

    fun addDownloadedPost(post: XPost, files: List<File>): Boolean {
        val usable = files.filter { it.isFile && it.length() > 0L }
        if (usable.isEmpty()) return false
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
            put("gallery", gallery)
            put("favorite", false)
            put("size", first.length())
            put("created_at", first.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis())
        }
        val db = openDb()
        val mediaId = stableMediaId(first.absolutePath)
        return try {
            db.delete("auto_media", "id=?", arrayOf(mediaId.toString()))
            val values = android.content.ContentValues().apply {
                put("id", mediaId)
                put("path", first.absolutePath)
                put("payload", obj.toString())
            }
            db.insertWithOnConflict("auto_media", null, values, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE) >= 0
        } finally {
            db.close()
        }
    }

    fun updateMeta(id: Long, gender: String?, style: String?, favorite: Boolean?): NativeMedia? {
        val db = openDb()
        try {
            for (table in listOf("local_media", "auto_media")) {
                db.rawQuery("SELECT payload FROM " + table + " WHERE id=?", arrayOf(id.toString())).use { c ->
                    if (c.moveToFirst()) {
                        val o = JSONObject(c.getString(0))
                        if (gender != null) o.put("gender", gender)
                        if (style != null) o.put("style", style)
                        if (favorite != null) o.put("favorite", favorite)
                        val values = android.content.ContentValues().apply { put("payload", o.toString()) }
                        db.update(table, values, "id=?", arrayOf(id.toString()))
                        return parse(o.toString())
                    }
                }
            }
        } finally { db.close() }
        return null
    }

    fun deleteMedia(id: Long): Boolean {
        val db = openDb()
        var path: String? = null
        try {
            for (table in listOf("local_media", "auto_media")) {
                db.rawQuery("SELECT path FROM " + table + " WHERE id=?", arrayOf(id.toString())).use { c ->
                    if (c.moveToFirst()) path = c.getString(0)
                }
                db.delete(table, "id=?", arrayOf(id.toString()))
            }
            db.delete("moves", "id=?", arrayOf(id.toString()))
        } finally { db.close() }
        path?.let { runCatching { File(it).delete() } }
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
