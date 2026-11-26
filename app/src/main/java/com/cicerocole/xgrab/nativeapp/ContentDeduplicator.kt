package com.cicerocole.xgrab.nativeapp

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class DedupResult(val recordsMerged: Int, val filesDeleted: Int, val bytesSaved: Long)

internal fun contentSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { stream ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Called under the repository lock on IO. No duplicate is deleted until commit. */
internal class ContentDeduplicator(private val db: SQLiteDatabase) {
    private data class Row(val table: String, val id: Long, val payload: JSONObject)
    private data class Page(val row: Row, val path: String, val index: Int, val hash: String)

    fun run(): DedupResult {
        db.execSQL("CREATE TABLE IF NOT EXISTS content_hash_cache(path TEXT PRIMARY KEY,size INTEGER,modified INTEGER,sha256 TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS media_content(sha256 TEXT PRIMARY KEY,table_name TEXT NOT NULL,media_id INTEGER NOT NULL,path TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS duplicate_cleanup(path TEXT PRIMARY KEY,sha256 TEXT NOT NULL,keeper TEXT NOT NULL)")
        val rows = ArrayList<Row>()
        for (table in listOf("local_media", "auto_media")) {
            db.rawQuery("SELECT id,payload FROM $table ORDER BY id",null).use { c -> while(c.moveToNext()) {
                rows.add(Row(table,c.getLong(0),JSONObject(c.getString(1))))
            } }
        }
        val oldKeepers = HashMap<String,String>()
        db.rawQuery("SELECT sha256,path FROM media_content",null).use { c -> while(c.moveToNext()) oldKeepers[c.getString(0)] = c.getString(1) }
        val pages = ArrayList<Page>()
        for(row in rows) {
            val paths = paths(row.payload)
            for((index,path) in paths.withIndex()) {
                val file = File(path)
                if (!file.isFile || file.length() == 0L) continue
                val size = file.length(); val modified = file.lastModified()
                val cached = db.rawQuery("SELECT sha256 FROM content_hash_cache WHERE path=? AND size=? AND modified=?",arrayOf(path,size.toString(),modified.toString())).use { c -> if(c.moveToFirst()) c.getString(0) else null }
                val hash = cached ?: contentSha256(file).also {
                    check(file.length()==size && file.lastModified()==modified) { "媒体文件正在变化，请稍后重试" }
                    db.execSQL("INSERT OR REPLACE INTO content_hash_cache VALUES(?,?,?,?)",arrayOf<Any>(path,size,modified,it))
                }
                pages.add(Page(row,path,index,hash))
            }
        }
        val availableHashes = pages.map { it.hash }.toSet()
        for(row in rows) {
            val hash = row.payload.optString("sha256")
            val path = row.payload.getString("path")
            if(!File(path).isFile && hash in availableHashes && hash.isNotBlank()) pages.add(Page(row,path,0,hash))
        }
        val grouped = pages.groupBy { it.hash }
        val usedIds = rows.groupBy { it.table }.mapValues { (_,r) -> r.map { it.id }.toMutableSet() }
        val output = ArrayList<Pair<Row,JSONObject>>()
        val owned = HashSet<Pair<String,Long>>()
        var merged = 0
        for ((hash,members) in grouped) {
            val sorted = members.sortedWith(compareByDescending<Page> { File(it.path).isFile }.thenByDescending { it.path==oldKeepers[hash] }
                .thenByDescending { it.row.payload.optBoolean("favorite") }.thenBy { it.path }.thenBy { it.row.table }.thenBy { it.row.id })
            val fileKeep = sorted.first()
            // A moved file is discovered as a new row. Its historical hash
            // record owns the metadata, ID and gallery membership.
            val historical = sorted.firstOrNull { it.row.payload.optString("sha256") == hash && it.path == oldKeepers[hash] }
                ?: sorted.firstOrNull { it.row.payload.optString("sha256") == hash }
            val keep = if (historical != null) fileKeep.copy(row = historical.row) else fileKeep
            // Cache accelerates ordinary scans. Destructive dedup always reads
            // full bytes again, including the keeper, even when timestamps match.
            if(members.map { it.path }.distinct().size > 1) {
                for(page in members.distinctBy { it.path }.filter { File(it.path).isFile }) check(contentSha256(File(page.path))==hash) { "媒体哈希已变化，请重新扫描" }
            }
            val obj = JSONObject(keep.row.payload.toString())
            for(page in listOfNotNull(historical) + sorted) {
                val other = page.row.payload
                for(key in listOf("post_id","post_url","author_name","author_id","text","gender","style","duration","created_at","downloaded_at","collection_key","collection_order")) {
                    if(obj.isNull(key) || obj.optString(key).isBlank()) if(!other.isNull(key) && other.optString(key).isNotBlank()) obj.put(key,other.get(key))
                }
            }
            obj.put("favorite",members.any { it.row.payload.optBoolean("favorite") })
            obj.put("source_kind", fileKeep.row.payload.optString("source_kind", "legacy_unknown"))
            if (members.any { it.row.payload.optString("metadata_origin") == "capture" }) obj.put("metadata_origin", "capture")
            val file = File(keep.path)
            var id = keep.row.id
            val key = keep.row.table to id
            if(!owned.add(key)) {
                id = stableMediaId(keep.path)
                val used = usedIds.getOrPutMutable(keep.row.table)
                while(id in used || (keep.row.table to id) in owned) id--
                used.add(id); owned.add(keep.row.table to id)
            }
            val parentPaths = paths(keep.row.payload)
            if(parentPaths.size > 1) obj.put("collection_key",keep.row.payload.optString("collection_key").ifBlank { keep.row.table+"|"+keep.row.id })
            if(parentPaths.size > 1) obj.put("collection_order", if (keep.row.payload.optInt("import_wizard_version") > 0) keep.index else galleryPageNumber(keep.path))
            if(parentPaths.size > 1 && keep.row.payload.optInt("import_wizard_version") > 0 && !keep.row.payload.isNull("field_sources") &&
                keep.row.payload.optJSONObject("field_sources")?.has("media_index") == true) obj.put("collection_order_source", "template")
            obj.put("id",id).put("path",keep.path).put("uri",Uri.fromFile(file).toString())
                .put("filename",file.name).put("ext",mediaExt(keep.path)).put("category",mediaKind(mediaExt(keep.path)))
                .put("sha256",hash).put("gallery",JSONArray()).put("size",file.length())
            if(obj.isNull("downloaded_at")) obj.put("downloaded_at",obj.opt("created_at") ?: file.lastModified())
            val incomplete = listOf("post_url","author_name","author_id").any { obj.isNull(it) || obj.optString(it).isBlank() || obj.optString(it) in listOf("unknown","未知作者") }
            obj.put("metadata_status",if(incomplete) "pending" else "complete")
            output.add(Row(keep.row.table,id,obj) to obj)
            merged += members.size-1
        }
        val represented = pages.map { it.row.table to it.row.id }.toSet()
        // Missing-file records remain pending instead of losing their metadata.
        for(row in rows) if((row.table to row.id) !in represented) {
            row.payload.put("metadata_status","pending")
            output.add(row to row.payload)
        }
        // A partly missing legacy gallery may still carry metadata for a
        // missing page. Preserve that page as pending until it can be found.
        for(row in rows) if((row.table to row.id) in represented) {
            for(path in paths(row.payload).filter { !File(it).isFile && pages.none { page -> page.path==it } }) {
                val obj = JSONObject(row.payload.toString())
                var id=stableMediaId(path)
                val used=usedIds.getOrPutMutable(row.table)
                while(id in used || output.any { it.first.table==row.table && it.first.id==id }) id--
                used.add(id)
                obj.put("id",id).put("path",path).put("uri",Uri.fromFile(File(path)).toString())
                    .put("filename",File(path).name).put("gallery",JSONArray()).put("metadata_status","pending")
                obj.remove("sha256")
                output.add(Row(row.table,id,obj) to obj)
            }
        }
        val keepers = output.filter { (it.first.table to it.first.id) in owned }.associate { it.second.getString("sha256") to it.second.getString("path") }
        db.beginTransaction()
        try {
            for(table in listOf("local_media","auto_media")) db.execSQL("DELETE FROM $table")
            db.execSQL("DELETE FROM media_content")
            for((row,obj) in output) {
                db.execSQL("INSERT INTO ${row.table}(id,path,payload) VALUES(?,?,?)",arrayOf<Any>(row.id,obj.getString("path"),obj.toString()))
                if(!obj.isNull("sha256") && (row.table to row.id) in owned) db.execSQL("INSERT INTO media_content VALUES(?,?,?,?)",arrayOf<Any>(obj.getString("sha256"),row.table,row.id,obj.getString("path")))
            }
            for((hash,members) in grouped) {
                val keeper = keepers.getValue(hash)
                for(path in members.filter { it.row.payload.optString("source_kind") != "external_import" }.map { it.path }.distinct().filter { it!=keeper }) {
                    db.execSQL("INSERT OR REPLACE INTO duplicate_cleanup VALUES(?,?,?)",arrayOf(path,hash,keeper))
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        var deleted = 0; var saved = 0L
        val pending = ArrayList<Triple<String,String,String>>()
        db.rawQuery("SELECT path,sha256,keeper FROM duplicate_cleanup",null).use { c -> while(c.moveToNext()) pending.add(Triple(c.getString(0),c.getString(1),c.getString(2))) }
        val referenced = output.flatMap { paths(it.second) }.toSet()
        for((path,hash,keeper) in pending) {
            if (rows.any { row -> row.payload.optString("source_kind") == "external_import" && path in paths(row.payload) }) {
                db.delete("duplicate_cleanup", "path=?", arrayOf(path))
                continue
            }
            val duplicate = File(path); val canonical = File(keeper)
            if(path in referenced) continue
            if(!duplicate.exists()) { db.delete("duplicate_cleanup","path=?",arrayOf(path)); continue }
            if(!canonical.isFile || contentSha256(canonical)!=hash || contentSha256(duplicate)!=hash) continue
            val bytes = duplicate.length()
            if(duplicate.delete()) {
                deleted++; saved+=bytes
                db.delete("duplicate_cleanup","path=?",arrayOf(path))
                db.delete("content_hash_cache","path=?",arrayOf(path))
            }
        }
        return DedupResult(merged,deleted,saved)
    }

    private fun paths(obj: JSONObject): List<String> {
        val arr = obj.optJSONArray("gallery")
        return buildList { add(obj.getString("path")); if(arr!=null) for(i in 0 until arr.length()) add(arr.getString(i)) }.distinct()
    }
    private fun Map<String,MutableSet<Long>>.getOrPutMutable(key: String): MutableSet<Long> = get(key) ?: mutableSetOf()
}
