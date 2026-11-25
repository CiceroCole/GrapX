package com.cicerocole.xgrab.nativeapp

import android.app.Instrumentation
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/** Uses isolated private files/preferences; never changes the user's catalog. */
class RegressionInstrumentation : Instrumentation() {
    private var audit = false
    override fun onCreate(arguments: Bundle?) { audit = arguments?.getString("phoneAudit") == "true"; super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        val passed = ArrayList<String>()
        val root = File(targetContext.cacheDir, "regression-${System.nanoTime()}").apply { mkdirs() }
        val ctx = object : ContextWrapper(targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("regression.$name", mode)
        }
        fun test(name: String, block: () -> Unit) { block(); passed.add(name) }
        if (audit) {
            val host = startActivitySync(android.content.Intent().setClassName(targetContext.packageName, "com.cicerocole.xgrab.nativeapp.AuditActivity").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            try { auditPhone(ctx, root) } finally { runOnMainSync { host.finish() } }
            return
        }
        try {
            ctx.getSharedPreferences("xgrab.capture.queue", 0).edit().clear().commit()
            ctx.getSharedPreferences("xgrab.storage", 0).edit().clear().putString("mode", "private").putBoolean("content_dedup",false).commit()
            test("URL suffix and encoded separators") {
                check(capturePostIds("https://x.com/a/status/910031516746514432/video/1?a=b") == listOf("910031516746514432"))
                check(capturePostIds("https://twitter.com%2Fa%2Fstatus%2F910031516746514432") == listOf("910031516746514432"))
                check(capturePostIds("unrelated 910031516746514432 text").isEmpty())
            }
            test("Concurrent queue writes and re-download") {
                val threads = (0 until 30).map { n -> Thread { CaptureQueue(ctx).add(listOf("https://x.com/a/status/${910031516746514432L+n}")) }.apply { start() } }
                threads.forEach { it.join() }
                val queue = CaptureQueue(ctx)
                check(queue.list().size == 30)
                val job = queue.list().first()
                queue.update(job.copy(state = "done")); queue.add(listOf(job.url))
                check(queue.list().last().state == "queued")
                queue.setLimit(1); queue.add(listOf("https://x.com/a/status/910031516746514499"))
                check(queue.list().size == 31)
                queue.update(job.copy(state = "failed")); queue.retryFailed()
                check(queue.list().none { it.state == "failed" })
            }
            test("Incomplete download retains original; retry replaces it") {
                val file = File(root, "download.mp4").apply { writeText("original") }
                check(runCatching { saveMediaDownload("short".byteInputStream(), file, 30) }.isFailure)
                check(file.readText() == "original")
                val broken = object : InputStream() { var n = 0; override fun read(): Int { if(n++ > 4) error("interrupted"); return 1 } }
                check(runCatching { saveMediaDownload(broken, file, -1) }.isFailure)
                check(file.readText() == "original" && !File(root, ".download.mp4.part").exists())
                saveMediaDownload("new data".byteInputStream(), file, 8); check(file.readText() == "new data")
            }
            val rules = GroupRuleStore(File(root, "groups.json"))
            val posts = PostRuleStore(File(root, "posts.json"))
            val repo = NativeRepository(ctx, rules, posts, File(root, "sync.json"))
            val mediaRoot = File(repo.storageRoot(), ".auto_include").apply { mkdirs() }
            test("Gallery fallback matching and numeric order") {
                val matcher = GalleryMatcher(listOf(GroupRule("specific", "", ".media", true, "suffix", "_never$"), GroupRule("fallback", "", "", true, "suffix", "_p\\d+(?:_[^/]*)?$")))
                check(matcher.key("/x/.media/116499156_p0_master1200.jpg") == matcher.key("/x/.media/116499156_p2_master1200.jpg"))
                check(matcher.key("/x/0328_128709550_p22.png") != null)
                check(sortedGallery(listOf("x_p10.png", "x_p2.png", "x_p0.png")) == listOf("x_p0.png", "x_p2.png", "x_p10.png"))
                rules.save(emptyList()); check(rules.load().isEmpty()); rules.save(rules.defaults())
            }
            test("Rescan retains labels/favorites and keeps videos separate") {
                for(n in listOf(0,2,10)) File(mediaRoot, "0328_128709550_p$n.png").writeText("image$n")
                val videos = File(mediaRoot, "X/910031516746514432").apply { mkdirs() }
                File(videos, "one.mp4").writeText("video1"); File(videos, "two.mp4").writeText("video2")
                File(root, "sync.json").writeText(JSONArray().put(JSONObject().put("path", mediaRoot.absolutePath).put("enabled",true).put("recursive",true)).toString())
                check(repo.scanAutoInclude() == 3)
                val gallery = repo.loadMedia().single { it.category == "P" }
                check(gallery.gallery.size == 3 && gallery.gallery[1].endsWith("_p2.png"))
                repo.updateMeta(gallery.id,"G","R",true); repo.scanAutoInclude()
                val again = repo.loadMedia().single { it.category == "P" }
                check(again.favorite && again.gender == "G" && again.style == "R")
                check(repo.loadMedia().count { it.category == "V" } == 2)
            }
            test("Favorite filter, stable random, acquisition-time sorting") {
                val media = repo.loadMedia()
                check(filteredForPlayback(media,PlayFilter(category="FAV")).size == 1)
                val filter = PlayFilter(mode="random",randomSeed=42)
                check(filteredForPlayback(media,filter) == filteredForPlayback(media.reversed(),filter))
                check(filteredForPlayback(media.mapIndexed { i,m -> m.copy(createdAt=i.toLong()) },PlayFilter()).map { it.createdAt } == listOf(2L,1L,0L))
            }
            test("Gallery ZIP completeness and additive restore") {
                val selection = SelectionZip.export(ctx,listOf(repo.loadMedia().single { it.category == "P" }))
                try { ZipFile(selection).use { check(it.size()==3) } } finally { selection.delete() }
                val backup = BackupZip.export(ctx,repo)
                try {
                    ZipFile(backup).use { zip -> check(zip.entries().asSequence().count { it.name.startsWith("media/") } == 5) }
                    check(BackupZip.import(ctx,repo,Uri.fromFile(backup)) == 0)
                    repo.openDb().use { it.execSQL("DELETE FROM auto_media") }
                    check(BackupZip.import(ctx,repo,Uri.fromFile(backup)) == 3)
                    val gallery = repo.loadMedia().single { it.category == "P" }
                    check(gallery.favorite && gallery.gender=="G" && gallery.gallery.size==3 && gallery.gallery.all { File(it).isFile })
                    check(BackupZip.import(ctx,repo,Uri.fromFile(backup)) == 0)
                } finally { backup.delete() }
            }
            test("Gallery migration updates every page and indexed path") {
                val original = repo.loadMedia().single { it.category == "P" }
                val sources = original.gallery.mapIndexed { i, path ->
                    File(root, "external/fixture_p$i.png").apply { parentFile?.mkdirs(); File(path).copyTo(this) }.absolutePath
                }
                repo.openDb().use { db ->
                    db.rawQuery("SELECT payload FROM auto_media WHERE id=?", arrayOf(original.id.toString())).use { c ->
                        check(c.moveToFirst())
                        val payload = JSONObject(c.getString(0)).put("path", sources.first()).put("gallery", JSONArray(sources))
                        db.execSQL("UPDATE auto_media SET path=?,payload=? WHERE id=?", arrayOf(sources.first(),payload.toString(),original.id))
                    }
                }
                val before = repo.loadMedia().single { it.category == "P" }
                check(repo.migrateLocalMedia() == 1)
                val after = repo.loadMedia().single { it.category == "P" }
                check(after.gallery.size == 3 && after.gallery.all { File(it).isFile && it.startsWith(repo.localMediaDir().absolutePath) })
                check(before.gallery.all { File(it).isFile })
                repo.openDb().use { db -> db.rawQuery("SELECT path,payload FROM auto_media", null).use { c -> while(c.moveToNext()) {
                    check(c.getString(0) == JSONObject(c.getString(1)).getString("path"))
                } } }
            }
            test("Database merge keeps existing metadata") {
                val source = File(root,"merge.db")
                repo.openDb(source).use { db ->
                    val payload = JSONObject().put("id",777777).put("path",File(root,"merge.png").absolutePath).toString()
                    db.execSQL("INSERT INTO local_media(id,path,payload) VALUES(?,?,?)",arrayOf(777777,"merge",payload))
                }
                check(DatabaseBackup.import(ctx,Uri.fromFile(source)) == 1)
                check(DatabaseBackup.import(ctx,Uri.fromFile(source)) == 0)
                repo.openDb().use { it.execSQL("DELETE FROM local_media WHERE id=777777") }
            }
            test("ZIP traversal is rejected and temp cleaned") {
                val bad = File(root,"bad.zip")
                java.util.zip.ZipOutputStream(bad.outputStream()).use { zip ->
                    zip.putNextEntry(java.util.zip.ZipEntry("../escaped")); zip.write(1); zip.closeEntry()
                }
                check(runCatching { BackupZip.import(ctx,repo,Uri.fromFile(bad)) }.isFailure)
                check(!File(ctx.cacheDir,"escaped").exists())
                check(ctx.cacheDir.listFiles()?.none { it.name.startsWith("xgrab-restore-") } == true)
            }
            test("16k isolated catalog") {
                rules.save(emptyList())
                repo.openDb().use { db -> db.beginTransaction(); try {
                    for(i in 1..16000) {
                        val path = File(root,"fixture-$i.png").absolutePath
                        val payload = JSONObject().put("id",i).put("path",path).put("category","P").put("created_at",i).toString()
                        db.execSQL("INSERT INTO local_media(id,path,payload) VALUES(?,?,?)",arrayOf(i,path,payload))
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() } }
                val start = System.nanoTime()
                val media = repo.loadMedia(validate=false)
                check(media.size==16003 && filteredForPlayback(media,PlayFilter()).size==16003)
                result.putLong("catalogLoadAndFilterMs",(System.nanoTime()-start)/1_000_000)
            }
            test("Real filename shapes and metadata boundaries") {
                val a = analyzeMediaName("/x/.media/0328_128709550_p22.png")
                check(a.postId == "128709550" && a.author == null)
                val b = analyzeMediaName("/x/.media/116499156_p0_master1200.jpg")
                check(b.postId == "116499156" && b.author == null)
                val shaft = analyzeMediaName("/x/.auto_include/ShaftImages/Artwork_147530162_p10.jpg")
                check(shaft.postUrl == "https://www.pixiv.net/artworks/147530162")
                val x = analyzeMediaName("/x/.media/Author_@handle_name_910031516746514432_legacy_p1.mp4")
                check(x.author == "Author" && x.authorId == "handle_name" && x.postId == "910031516746514432")
                check(analyzeMediaName("/x/.media/Video_1756359067563.mp4").postId == null)
                check(analyzeMediaName("/x/.media/1756359067563.jpg").postId == null)
                check(posts.resolve("/x/.media/0328_128709550_p22.png", ".media", "0328_128709550_p22.png")?.first == "128709550")
                check(posts.resolve("/x/.media/1756359067563.jpg", ".media", "1756359067563.jpg") == null)
                val eh = File(root,"EhViewer/4230104-Example [Artist]").apply { mkdirs() }
                val path = File(eh,"00000001.webp").path
                check(analyzeMediaName(path).postUrl == null)
                File(eh,".ehviewer").writeText("VERSION\n20260101\n4230104\n012345abcd\n")
                check(analyzeMediaName(path).postUrl == "https://e-hentai.org/g/4230104/012345abcd/")
                check(mediaKind("ts") == "V")
            }
            test("Existing catalog discovers local additions without duplicate import") {
                val file = File(repo.localMediaDir(),"Author_@example_910031516746514400.mp4").apply { parentFile?.mkdirs(); writeText("fixture") }
                check(repo.syncImportsIfChanged())
                check(!repo.syncImportsIfChanged())
                val imported = repo.loadMedia().single { it.path == file.path }
                check(imported.author == "Author" && imported.postUrl == "https://x.com/i/status/910031516746514400")
                repo.updateMeta(imported.id,"G","R",true)
                File(repo.localMediaDir(),"Extra_@example_910031516746514401.mp4").writeText("fixture2")
                check(repo.syncImportsIfChanged())
                val again = repo.loadMedia().single { it.path == file.path }
                check(again.favorite && again.gender == "G" && again.style == "R")
            }
            test("Gallery classification survives regrouping, rescan and repository restart") {
                val dir = File(repo.localMediaDir(), "classification").apply { mkdirs() }
                rules.save(rules.defaults())
                val paths = listOf("Artwork_128709550_p0.png", "Artwork_128709550_p1.png").map { File(dir,it).apply { writeText("fixture") }.path }
                repo.openDb().use { db ->
                    for((i,path) in paths.withIndex()) {
                        val obj = JSONObject().put("id", -9000-i).put("path",path).put("category","P")
                            .put("gender",if(i==0) "B" else "G").put("style", "C").put("favorite",i==1)
                        db.execSQL("INSERT INTO local_media(id,path,payload) VALUES(?,?,?)",arrayOf<Any>(-9000-i,path,obj.toString()))
                    }
                }
                val gallery = repo.loadMedia().single { it.path in paths }
                repo.updateMediaMeta(gallery,"G","R",false)
                repo.scanAutoInclude()
                val restarted = NativeRepository(ctx,rules,posts,File(root,"sync.json"))
                val loaded = restarted.loadMedia().single { it.path in paths }
                check(loaded.gender=="G" && loaded.style=="R" && !loaded.favorite && loaded.gallery.size==2)
                restarted.openDb().use { db -> db.rawQuery("SELECT payload FROM local_media WHERE id IN (-9000,-9001)",null).use { c -> while(c.moveToNext()) {
                    val obj = JSONObject(c.getString(0)); check(obj.getString("gender")=="G" && obj.getString("style")=="R" && !obj.getBoolean("favorite"))
                } } }
                check(downloadDirectory(ctx).path == repo.localMediaDir().path)
            }
            test("SHA256 merges bytes and records, preserves labels, survives repeated scans") {
                val isolation = File(root,"dedup").apply { mkdirs() }
                val dbFile = File(isolation,"dedup.db")
                val dedupRepo = NativeRepository(ctx,rules,posts,File(isolation,"folders.json"),dbFile)
                val files = listOf("one.mp4","two.mp4","three.mp4").map { File(isolation,it) }
                files[0].writeText("same content"); files[1].writeText("same content"); files[2].writeText("different content")
                fun put(id: Int,file: File,favorite: Boolean,gender: String?,table: String) {
                    val obj=JSONObject().put("id",id).put("path",file.path).put("category","V").put("favorite",favorite)
                        .put("gender",gender).put("style","R").put("author_name","Fixture author")
                    dedupRepo.openDb().use { db -> db.execSQL("INSERT INTO $table(id,path,payload) VALUES(?,?,?)",arrayOf<Any>(id,file.path,obj.toString())) }
                }
                put(1,files[0],false,null,"local_media"); put(2,files[1],true,"G","auto_media");put(3,files[2],false,"B","local_media")
                check(contentSha256(files[0])==contentSha256(files[1]))
                val merged=dedupRepo.deduplicateMedia()
                check(merged.filesDeleted==1 && merged.bytesSaved==12L)
                check(files.take(2).count { it.exists() }==1 && files[2].isFile)
                val loaded=dedupRepo.loadMedia()
                check(loaded.size==2 && loaded.count { it.favorite && it.gender=="G" && it.metadataPending }==1)
                check(dedupRepo.deduplicateMedia().filesDeleted==0)
                dedupRepo.openDb().use { db ->
                    check(db.rawQuery("SELECT COUNT(*) FROM media_content",null).use { it.moveToFirst();it.getInt(0) }==2)
                    check(db.rawQuery("PRAGMA integrity_check",null).use { it.moveToFirst();it.getString(0) }=="ok")
                }
                check(File(dbFile.parentFile,dbFile.name+".before-sha256.bak").isFile)
                // Same size/timestamp cache is never enough to delete data.
                val canonical=loaded.first { it.favorite }
                val renamed=File(isolation,"renamed.mp4");File(canonical.path).renameTo(renamed)
                put(4,renamed,false,null,"local_media")
                dedupRepo.deduplicateMedia()
                check(dedupRepo.loadMedia().any { it.path==renamed.path && it.favorite && it.gender=="G" })
                // Repeat download reuses the keeper; equal filenames with
                // different bytes never overwrite existing media.
                val staging=File(isolation,".staging.mp4").apply { writeText("same content") }
                val reused=dedupRepo.adoptDownload(staging,File(isolation,"preferred.mp4"))
                check(reused.path==renamed.path && !staging.exists())
                val conflicting=File(isolation,".different.mp4").apply { writeText("changed bytes") }
                val separate=dedupRepo.adoptDownload(conflicting,renamed)
                check(separate.path!=renamed.path && renamed.readText()=="same content" && separate.readText()=="changed bytes")
                // Duplicate page inside a gallery must not remove unique pages.
                val pageA=File(isolation,"gallery_p0.png").apply { writeText("page A") }
                val pageB=File(isolation,"gallery_p1.png").apply { writeText("page B") }
                val copyA=File(isolation,"copy.png").apply { writeText("page A") }
                val galleryObj=JSONObject().put("id",20).put("path",pageA.path).put("category","P").put("gallery",JSONArray(listOf(pageA.path,pageB.path))).put("favorite",true)
                dedupRepo.openDb().use { db -> db.execSQL("INSERT INTO auto_media VALUES(?,?,?)",arrayOf<Any>(20,pageA.path,galleryObj.toString())) }
                put(21,copyA,false,null,"local_media")
                dedupRepo.deduplicateMedia()
                check(pageB.isFile && listOf(pageA,copyA).count { it.exists() }==1)
                dedupRepo.openDb().use { db -> check(db.rawQuery("SELECT COUNT(*) FROM media_content",null).use { it.moveToFirst();it.getInt(0) }==4) }
                // Reuse a hash-cache fingerprint but alter the bytes: full
                // verification must abort before rewriting rows or deleting.
                val staleA=File(isolation,"stale-a.mp4").apply { writeText("first bytes") }
                val staleB=File(isolation,"stale-b.mp4").apply { writeText("other bytes") }
                put(30,staleA,false,null,"local_media");put(31,staleB,false,null,"local_media")
                dedupRepo.deduplicateMedia()
                val before=dedupRepo.loadMedia().size
                dedupRepo.openDb().use { db -> db.execSQL("UPDATE content_hash_cache SET sha256=? WHERE path=?",arrayOf(contentSha256(staleA),staleB.path)) }
                check(runCatching { dedupRepo.deduplicateMedia() }.isFailure)
                check(staleA.isFile && staleB.isFile && dedupRepo.loadMedia().size==before)
                dedupRepo.openDb().use { db -> db.execSQL("DELETE FROM content_hash_cache") }
                val missing=File(isolation,"missing-gallery.png")
                val partial=JSONObject().put("id",40).put("path",pageB.path).put("gallery",JSONArray(listOf(pageB.path,missing.path))).put("category","P").put("favorite",true)
                dedupRepo.openDb().use { db -> db.execSQL("INSERT INTO auto_media VALUES(?,?,?)",arrayOf<Any>(40,pageB.path,partial.toString())) }
                dedupRepo.deduplicateMedia()
                dedupRepo.openDb().use { db -> db.rawQuery("SELECT payload FROM auto_media WHERE path=?",arrayOf(missing.path)).use { c ->
                    check(c.moveToFirst() && JSONObject(c.getString(0)).getBoolean("favorite"))
                } }



            }
            test("Manual move through scanner preserves hash-owned metadata and gallery") {
                val box = File(root,"manual-move").apply { mkdirs() }
                val moveCtx = object : ContextWrapper(ctx) {
                    override fun getFilesDir(): File = box
                    override fun getDatabasePath(name: String): File = File(box,name)
                }
                val config = File(box,"folders.json")
                val moveRepo = NativeRepository(moveCtx,rules,posts,config)
                val old = File(moveRepo.storageRoot(),".auto_include/X/910031516746514490").apply { mkdirs() }
                val pages = listOf("a.png","b.png").mapIndexed { i,n -> File(old,n).apply { writeText("manual-page-$i") } }
                config.writeText(JSONArray().put(JSONObject().put("path",old.path).put("enabled",true).put("recursive",true)).toString())
                ctx.getSharedPreferences("xgrab.storage",0).edit().putBoolean("content_dedup",true).commit()
                moveRepo.scanAutoInclude()
                val original = moveRepo.loadMedia().single()
                moveRepo.updateMediaMeta(original,"G","R",true)
                moveRepo.openDb().use { db -> db.rawQuery("SELECT id,payload FROM auto_media",null).use { c -> while(c.moveToNext()) {
                    val obj=JSONObject(c.getString(1)).put("text","Full original post").put("author_name","Original author").put("author_id","original").put("downloaded_at",123456789L)
                    db.execSQL("UPDATE auto_media SET payload=? WHERE id=?",arrayOf(obj.toString(),c.getLong(0)))
                } } }
                val target = moveRepo.localMediaDir().apply { mkdirs() }
                pages.forEach { check(it.renameTo(File(target,it.name))) }
                moveRepo.scanAutoInclude()
                val after = moveRepo.loadMedia().single()
                check(after.id==original.id && after.gallery.size==2 && after.favorite && after.gender=="G" && after.style=="R" && after.text=="Full original post")
                moveRepo.openDb().use { db -> db.rawQuery("SELECT payload FROM auto_media",null).use { c -> while(c.moveToNext()) {
                    val obj=JSONObject(c.getString(0));check(obj.getString("author_id")=="original" && obj.getLong("downloaded_at")==123456789L)
                } } }
                moveRepo.scanAutoInclude();check(moveRepo.loadMedia().single().gallery.size==2)
            }
            test("Flatten managed media, collision, external folder and interrupted journal") {
                val box = File(root,"flatten").apply { mkdirs() }
                val moveCtx = object : ContextWrapper(ctx) {
                    override fun getFilesDir(): File = box
                    override fun getDatabasePath(name: String): File = File(box,name)
                }
                val config = File(box,"folders.json")
                val moveRepo = NativeRepository(moveCtx,rules,posts,config)
                val legacy = File(moveRepo.storageRoot(),".auto_include/X/910031516746514491").apply { mkdirs() }
                val legacy2 = File(moveRepo.storageRoot(),".auto_include/X/910031516746514492").apply { mkdirs() }
                val nested = File(moveRepo.localMediaDir(),"V/G/R").apply { mkdirs() }
                val external = File(box,"external/EhViewer").apply { mkdirs() }
                File(legacy,"1.png").writeText("first image")
                File(legacy,"2.png").writeText("second image")
                File(legacy2,"1.png").writeText("other gallery")
                val video=File(nested,"same.mp4").apply { writeText("nested video") }
                val existing=File(moveRepo.localMediaDir(),"same.mp4").apply { writeText("root video") }
                val ext=File(external,"external.mp4").apply { writeText("external video") }
                config.writeText(JSONArray().put(JSONObject().put("path",File(legacy.parentFile!!.parentFile!!.parentFile,".auto_include").path).put("enabled",true).put("recursive",true))
                    .put(JSONObject().put("path",external.path).put("enabled",true).put("recursive",true)).toString())
                moveRepo.scanAutoInclude()
                val gallery=moveRepo.loadMedia().single { it.gallery.size==2 }
                moveRepo.updateMediaMeta(gallery,"G","C",true)
                val hashes=moveRepo.openDb().use { db -> buildSet { db.rawQuery("SELECT sha256 FROM media_content",null).use { c -> while(c.moveToNext()) add(c.getString(0)) } } }
                check(moveRepo.consolidateManagedMedia()==4)
                check(!video.exists() && existing.readText()=="root video" && ext.isFile)
                val after=moveRepo.loadMedia()
                val flattened=after.single { it.gallery.size==2 }
                check(flattened.favorite && flattened.gender=="G" && flattened.style=="C" && flattened.gallery.map { File(it).readText() }==listOf("first image","second image"))
                check(after.flatMap { it.gallery.ifEmpty { listOf(it.path) } }.filter { it!=ext.path }.all { File(it).parentFile==moveRepo.localMediaDir() })
                moveRepo.scanAutoInclude()
                check(moveRepo.consolidateManagedMedia()==0)
                moveRepo.openDb().use { db ->
                    val current=buildSet { db.rawQuery("SELECT sha256 FROM media_content",null).use { c -> while(c.moveToNext()) add(c.getString(0)) } }
                    check(current==hashes)
                    check(db.rawQuery("SELECT COUNT(*) FROM media_relocation",null).use { it.moveToFirst();it.getInt(0) }==0)
                    check(db.rawQuery("PRAGMA integrity_check",null).use { it.moveToFirst();it.getString(0) }=="ok")
                }
                check(box.listFiles()!!.any { it.name.contains("before-flatten") })
                // Simulate a process exit after rename, before the DB transaction.
                val interrupted=File(moveRepo.localMediaDir(),"old/interrupted.mp4").apply { parentFile!!.mkdirs();writeText("resume fixture") }
                moveRepo.scanAutoInclude()
                val entry=moveRepo.loadMedia().single { it.path==interrupted.path }
                moveRepo.updateMediaMeta(entry,"B","R",true)
                val hash=contentSha256(interrupted)
                val dest=File(moveRepo.localMediaDir(),interrupted.name)
                moveRepo.openDb().use { it.execSQL("INSERT INTO media_relocation VALUES(?,?,?)",arrayOf(interrupted.path,dest.path,hash)) }
                check(interrupted.renameTo(dest))
                moveRepo.scanAutoInclude()
                val resumed=moveRepo.loadMedia().single { it.path==dest.path }
                check(resumed.id==entry.id && resumed.favorite && resumed.gender=="B" && resumed.style=="R")
                // If the target is corrupt, recovery stops without deleting the source.
                val source=File(nested,"blocked.mp4").apply { writeText("safe source") }
                val badTarget=File(moveRepo.localMediaDir(),"blocked.mp4").apply { writeText("wrong bytes") }
                moveRepo.openDb().use { it.execSQL("INSERT INTO media_relocation VALUES(?,?,?)",arrayOf(source.path,badTarget.path,contentSha256(source))) }
                check(runCatching { moveRepo.scanAutoInclude() }.isFailure && source.readText()=="safe source")
                moveRepo.openDb().use { it.delete("media_relocation","source=?",arrayOf(source.path)) }
                ctx.getSharedPreferences("xgrab.storage",0).edit().putBoolean("content_dedup",false).commit()
            }
            test("Diagnostic JSON escaping") {
                NativeDiag.log(ctx,"test","line1\n\"line2\"")
                File(root,"xgrab-diag.jsonl").readLines().forEach { JSONObject(it) }
            }
            result.putString("passed",passed.joinToString("\n")); result.putString("status","PASS ${passed.size} scenarios")
            finish(Activity.RESULT_OK,result)
        } catch(e: Throwable) {
            result.putString("passed",passed.joinToString("\n")); result.putString("failure",android.util.Log.getStackTraceString(e))
            finish(Activity.RESULT_CANCELED,result)
        } finally { root.deleteRecursively() }
    }
    private fun auditPhone(ctx: Context, root: File) {
        val result = Bundle()
        try {
            val shared = File(android.os.Environment.getExternalStorageDirectory(), "Download/xgrab")
            val copy = File(root,"phone-copy.db")
            File(shared,"xgrab-local.db").copyTo(copy)
            val groups = File(root,"phone-groups.json").also { File(shared,"group-rules.json").copyTo(it) }
            val posts = File(root,"phone-posts.json").also { File(shared,"post-rules.json").copyTo(it) }
            ctx.getSharedPreferences("xgrab.storage",0).edit().clear().putString("mode","shared").commit()
            val repo = NativeRepository(ctx,GroupRuleStore(groups),PostRuleStore(posts),File(shared,"sync-folders.json"),copy)
            fun rows(): Map<String,JSONObject> = repo.openDb().use { db -> buildMap {
                for(t in listOf("local_media","auto_media")) db.rawQuery("SELECT id,payload FROM $t",null).use { c -> while(c.moveToNext()) put("$t|"+c.getLong(0),JSONObject(c.getString(1))) }
            } }
            val before = rows()
            val start = System.nanoTime()
            repo.scanAutoInclude()
            val after = rows()
            var preserved = 0
            for((id,old) in before) {
                val next = after[id] ?: continue
                for(k in listOf("favorite","gender","style","created_at","text")) {
                    if(!old.isNull(k) && old.optString(k).isNotBlank()) check(old.get(k)==next.get(k)) { "existing metadata changed: $k" }
                }
                preserved++
            }
            result.putInt("beforeRows",before.size); result.putInt("afterRows",after.size)
            result.putInt("preservedRows",preserved)
            result.putLong("scanMs",(System.nanoTime()-start)/1_000_000)
            val auto = after.filterKeys { it.startsWith("auto_media|") }.values
            for(source in listOf("ShaftImages","X","EhViewer")) {
                val selected = auto.filter { it.getString("path").contains("/.auto_include/$source/") }
                result.putString(source,"rows="+selected.size+" postId="+selected.count { it.optString("post_id").isNotBlank() }+" url="+selected.count { !it.isNull("post_url") && it.optString("post_url").isNotBlank() })
            }
            result.putInt("visible",repo.loadMedia().size)
            repo.scanAutoInclude()
            check(rows().size == after.size) { "second scan created duplicates" }
            result.putString("status","PASS full phone catalog copy; metadata retained; second scan idempotent")
            finish(Activity.RESULT_OK,result)
        } catch(e: Throwable) { result.putString("failure",android.util.Log.getStackTraceString(e)); finish(Activity.RESULT_CANCELED,result)
        } finally { root.deleteRecursively() }
    }

}
