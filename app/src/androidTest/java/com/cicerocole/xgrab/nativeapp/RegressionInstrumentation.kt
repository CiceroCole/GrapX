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
            test("Only captured legacy downloads move; unknown and external stay") {
                val box = File(root,"source-policy").apply { mkdirs() }
                val moveCtx = object : ContextWrapper(ctx) {
                    override fun getFilesDir(): File = box
                    override fun getDatabasePath(name: String): File = File(box,name)
                }
                val config=File(box,"folders.json")
                val moveRepo=NativeRepository(moveCtx,rules,posts,config)
                val post="910031516746514491"
                val legacy=File(moveRepo.storageRoot(),".auto_include/X/$post").apply { mkdirs() }
                val old=File(legacy,"Author_@fixture_"+post+"_p0.png").apply { writeText("captured bytes") }
                val unknown=File(moveRepo.localMediaDir(),"Pictures/G/R/unknown.png").apply { parentFile!!.mkdirs();writeText("unknown bytes") }
                val external=File(box,"ShaftImages/Artwork_128709550_p1.png").apply { parentFile!!.mkdirs();writeText("external bytes") }
                config.writeText(JSONArray().put(JSONObject().put("path",legacy.parentFile!!.path).put("enabled",true).put("recursive",true))
                    .put(JSONObject().put("path",external.parentFile!!.path).put("enabled",true).put("recursive",true)).toString())
                moveRepo.scanAutoInclude()
                check(old.isFile && unknown.isFile && external.isFile)
                val captured=moveRepo.loadMedia().single { it.path==old.path }
                moveRepo.updateMediaMeta(captured,"G","R",true)
                val queue=CaptureQueue(moveCtx);queue.add(listOf("https://x.com/i/status/$post"));queue.update(queue.list().single { it.postId==post }.copy(state="done"))
                moveRepo.scanAutoInclude()
                val moved=moveRepo.loadMedia().single { it.filename==old.name }
                check(File(moved.path).parentFile==moveRepo.localMediaDir() && moved.sourceKind=="download" && moved.favorite && moved.gender=="G" && moved.style=="R")
                check(!old.exists() && unknown.isFile && external.isFile)
                check(moveRepo.loadMedia().single { it.path==unknown.path }.sourceKind=="legacy_unknown")
                check(moveRepo.loadMedia().single { it.path==external.path }.sourceKind=="external_import")
                moveRepo.scanAutoInclude();check(moveRepo.loadMedia().single { it.filename==old.name }.path==moved.path)
            }
            test("External config regex, grouping and captured metadata isolation") {
                val obj=JSONObject()
                ExternalImportRules.apply(obj,"/outside/a_12345_p0.png","^(?<author>.+)_(?<post_id>\\d+)_p(?<media_index>\\d+)$","https://example.test/post/{post_id}","custom")
                check(obj.getString("author_name")=="a" && obj.getString("post_url")=="https://example.test/post/12345")
                check(ExternalImportRules.groupKey("/a/a_p0.png","file","_p\\d+$",GalleryMatcher(emptyList()))==null)
                check(ExternalImportRules.groupKey("/a/a_p0.png","suffix","_p\\d+$",GalleryMatcher(emptyList()))==ExternalImportRules.groupKey("/a/a_p1.png","suffix","_p\\d+$",GalleryMatcher(emptyList())))
                val capture=JSONObject().put("post_id","captured").put("post_url","https://original").put("text","Original post")
                ExternalImportRules.apply(capture,"/outside/a_12345_p0.png","^(?<author>.+)_(?<post_id>\\d+)_p(?<media_index>\\d+)$","https://other/{post_id}","custom")
                check(capture.getString("post_id")=="captured" && capture.getString("post_url")=="https://original" && capture.getString("text")=="Original post")
            }
            test("External imports remain read-only and .media ignores import configuration") {
                val box=File(root,"external-only").apply { mkdirs() }
                val extCtx=object: ContextWrapper(ctx) {
                    override fun getFilesDir(): File=box
                    override fun getDatabasePath(name: String): File=File(box,name)
                }
                val config=File(box,"folders.json")
                val extRepo=NativeRepository(extCtx,rules,posts,config)
                val outside=File(box,"outside").apply { mkdirs() }
                File(outside,"Alice_12345_p0.png").writeText("unique ext page 0")
                File(outside,"Alice_12345_p1.png").writeText("unique ext page 1")
                val duplicate=File(outside,"copy.mp4").apply { writeText("unique ext page 0") }
                config.writeText(JSONArray().put(JSONObject().put("path",outside.path).put("enabled",true).put("recursive",true).put("groupMode","suffix").put("suffixPattern","_p\\d+$")
                    .put("rule","^(?<author>.+)_(?<post_id>\\d+)_p(?<media_index>\\d+)$").put("postUrlTemplate","https://example.test/post/{post_id}")).toString())
                ctx.getSharedPreferences("xgrab.storage",0).edit().putBoolean("content_dedup",true).commit()
                extRepo.scanAutoInclude()
                val gallery=extRepo.loadMedia().single { it.gallery.size==2 }
                check(gallery.author=="Alice" && gallery.postUrl=="https://example.test/post/12345")
                check(duplicate.isFile && outside.listFiles()!!.size==3)
                check(extRepo.localMediaDir().listFiles().isNullOrEmpty())
                val download=File(extRepo.localMediaDir(),"download.png").apply { parentFile!!.mkdirs();writeText("captured own bytes") }
                check(extRepo.addDownloadedPost(XPost("99999","Capture author","capture_id","Capture text",listOf(XMedia("https://unused","P","png"))),listOf(download)))
                config.writeText(JSONArray().put(JSONObject().put("path",extRepo.localMediaDir().path).put("enabled",true).put("rule","(?<author>.*)").put("groupMode","folder")).toString())
                extRepo.scanAutoInclude()
                val internal=extRepo.loadMedia().single { it.path==download.path }
                check(internal.sourceKind=="download" && internal.author=="Capture author" && internal.text=="Capture text")
                config.writeText(JSONArray().put(JSONObject().put("path",outside.path).put("enabled",true).put("groupMode","suffix").put("suffixPattern","_p\\d+$")).toString())
                extRepo.deleteMedia(gallery.id)
                check(outside.listFiles()!!.size==3)
                extRepo.scanAutoInclude()
                check(extRepo.loadMedia().none { it.path==gallery.path })
                ctx.getSharedPreferences("xgrab.storage",0).edit().putBoolean("content_dedup",false).commit()
            }
            test("Literal field templates, optional segments and validation") {
                val template="{作者昵称}_@{作者账号}_{帖子ID}[_p{页码}].{扩展名}"
                val result=ImportTemplates.parse(template,"作者_@some_user_123456_p12.mp4")
                check(result.matched && result.values["author_id"]=="some_user" && result.values["media_index"]=="12")
                check(ImportTemplates.parse(template,"作者_@some_user_123456.mp4").matched)
                check(ImportTemplates.parse("literal.+({帖子ID}).{扩展名}","literal.+(123).png").matched)
                check(!ImportTemplates.parse("literal.+({帖子ID}).{扩展名}","literalABC(123).png").matched)
                check(ImportTemplates.validationError("{未知}")!=null)
                check(ImportTemplates.validationError("{作者账号}{帖子ID}")!=null)
                check(ImportTemplates.validationError("[{页码}")!=null)
                check(ImportTemplates.validationError("{帖子ID}_{帖子ID}")!=null)
                check(!ImportTemplates.parse("{帖子ID}.{扩展名}","not-an-id.png").matched)
            }
            test("Sample-driven suggestions reject mismatched links and isolate gallery tokens") {
                val box=File(root,"wizard-samples").apply { mkdirs() }
                val x=File(box,"Sample_@handle_910031516746514499_p0.mp4").apply { writeText("x sample") }
                val base=SyncConfig("wizard","Wizard",box.path,true,true,"","suffix","_p\\d+$","",sourceApp="x",wizardVersion=1)
                val suggestion=ImportTemplates.suggest(base,x,"https://x.com/handle/status/910031516746514499")
                check(suggestion.config.mediaTemplates["V"]?.enabled==true)
                val fields=ImportAnalysis.apply(suggestion.config,x,JSONObject())
                check(fields.fields["post_id"]=="910031516746514499" && fields.fields["author_id"]=="handle")
                check(runCatching { ImportTemplates.suggest(base,x,"https://x.com/handle/status/123456") }.isFailure)
                check(runCatching { ImportTemplates.suggest(base,x,"https://evil.test/status/910031516746514499") }.isFailure)
                val pixiv=File(box,"Artwork_123456789_p2.jpg").apply { writeText("shaft sample") }
                val shaft=ImportTemplates.suggest(base.copy(sourceApp="shaft"),pixiv,"https://www.pixiv.net/artworks/123456789")
                check(ImportAnalysis.apply(shaft.config,pixiv,JSONObject()).fields["post_id"]=="123456789")
                val eh=File(box,"4230104-Gallery title").apply { mkdirs() }
                val page=File(eh,"00000001.webp").apply { writeText("gallery page") }
                File(eh,".ehviewer").writeText("VERSION\n20260101\n4230104\n012345abcd\n")
                val ehConfig=ImportTemplates.suggest(base.copy(sourceApp="ehviewer"),eh,"https://e-hentai.org/g/4230104/012345abcd/").config
                check(!ehConfig.postUrlTemplate.contains("012345abcd"))
                check(ImportAnalysis.apply(ehConfig,page,JSONObject()).fields["post_url"]=="https://e-hentai.org/g/4230104/012345abcd/")
                val other=File(box,"4230105-Other gallery").apply { mkdirs() }
                val otherPage=File(other,"00000001.webp").apply { writeText("other") }
                check(ImportAnalysis.apply(ehConfig,otherPage,JSONObject()).fields["post_url"]==null)
            }
            test("Wizard persistence and preview agree with real scanner; disabled types stay empty") {
                val box=File(root,"wizard-scanner").apply { mkdirs() }
                val wizardCtx=object: ContextWrapper(ctx) {
                    override fun getFilesDir(): File=box
                    override fun getDatabasePath(name: String): File=File(box,name)
                }
                val imports=File(box,"imports").apply { mkdirs() }
                File(imports,"Alice_123456_p0.png").writeText("wizard image 0")
                File(imports,"Alice_123456_p1.png").writeText("wizard image 1")
                val video=File(imports,"Alice_789012.mp4").apply { writeText("wizard video") }
                val config=SyncConfig("new-wizard","New wizard",imports.path,true,true,"","suffix","_p\\d+$","https://example.test/post/{post_id}",
                    sourceApp="generic",wizardVersion=1,mediaTemplates=mapOf("P" to MediaTemplate(true,"{作者昵称}_{帖子ID}[_p{页码}].{扩展名}"),"V" to MediaTemplate(false,"{作者昵称}_{帖子ID}.{扩展名}")))
                val store=SyncConfigStore(File(box,"folders.json"));store.save(listOf(config));check(store.load().single()==config)
                val preview=ImportAnalysis.preview(config)
                check(preview.size==3 && preview.count { it.matched }==2 && preview.single { it.file==video }.fields.isEmpty())
                val repository=NativeRepository(wizardCtx,rules,posts,store.file)
                ctx.getSharedPreferences("xgrab.storage",0).edit().putBoolean("content_dedup",true).commit()
                repository.scanAutoInclude()
                val loaded=repository.loadMedia()
                val gallery=loaded.single { it.category=="P" }
                check(gallery.gallery.size==2 && gallery.author=="Alice" && gallery.postUrl=="https://example.test/post/123456")
                check(loaded.single { it.path==video.path }.author==null && loaded.single { it.path==video.path }.postUrl==null)
                repository.updateMediaMeta(gallery,"G","C",true)
                repository.scanAutoInclude()
                check(repository.loadMedia().single { it.category=="P" }.favorite)
                val existing=JSONObject().put("author_name","Manual author").put("text","Manual text")
                ImportAnalysis.apply(config,File(imports,"Alice_123456_p0.png"),existing)
                check(existing.getString("author_name")=="Manual author" && existing.getString("text")=="Manual text")
                ctx.getSharedPreferences("xgrab.storage",0).edit().putBoolean("content_dedup",false).commit()
            }
            test("Uncategorized session freezes membership until filter changes") {
                val first=repo.loadMedia(validate=false).first().copy(id=990001,category="V",gender=null,style=null,createdAt=2)
                val second=first.copy(id=990002,createdAt=1)
                val session=PlaybackSession()
                val filter=PlayFilter(mode="uncategorized",randomSeed=0)
                val before=session.resolve(listOf(first,second),filter)
                check(before.map { it.id }==listOf(first.id,second.id))
                val complete=first.copy(gender="G",style="R")
                val still=session.resolve(listOf(complete,second),filter)
                check(still.map { it.id }==before.map { it.id } && still.first().style=="R")
                check(session.resolve(listOf(complete.copy(style="C"),second),filter).first().style=="C")
                check(session.resolve(listOf(complete,second),filter.copy(category="V")).map { it.id }==listOf(second.id))
                check(session.resolve(listOf(complete),filter.copy(category="V")).isEmpty())
            }
            test("Whole gallery delete removes every page row and excludes external originals") {
                val box=File(root,"gallery-delete").apply { mkdirs() }
                val deleteCtx=object: ContextWrapper(ctx) {
                    override fun getFilesDir(): File=box
                    override fun getDatabasePath(name: String): File=File(box,name)
                }
                val config=File(box,"folders.json")
                val repository=NativeRepository(deleteCtx,rules,posts,config)
                val outside=File(box,"external").apply { mkdirs() }
                val externalPages=(0..2).map { File(outside,"Artwork_123456789_p$it.png").apply { writeText("external page $it") } }
                config.writeText(JSONArray().put(JSONObject().put("path",outside.path).put("enabled",true).put("groupMode","suffix").put("suffixPattern","_p\\d+$")).toString())
                ctx.getSharedPreferences("xgrab.storage",0).edit().putBoolean("content_dedup",true).commit()
                repository.scanAutoInclude()
                val ext=repository.loadMedia().single()
                check(ext.gallery.size==3)
                repository.deleteMedia(ext)
                check(externalPages.all { it.isFile })
                repository.scanAutoInclude();check(repository.loadMedia().isEmpty())
                val inside=repository.localMediaDir().apply { mkdirs() }
                val pages=(0..2).map { File(inside,"own_p$it.png").apply { writeText("download page $it") } }
                val post=XPost("777777","Gallery","gallery","post",pages.map { XMedia("unused","P","png") })
                repository.addDownloadedPost(post,pages)
                val gallery=repository.loadMedia().single()
                check(gallery.gallery.size==3)
                // Targeted writes must preserve both fields through sequential partial edits.
                repository.updateMediaMeta(gallery,"B",null,null)
                repository.updateMediaMeta(gallery,"G",null,null)
                repository.updateMediaMeta(gallery,null,"R",null)
                repository.updateMediaMeta(gallery,null,"C",true)
                check(repository.loadMedia().single().let { it.gender=="G" && it.style=="C" && it.favorite })
                repository.deleteMedia(gallery)
                check(pages.none { it.exists() })
                repository.scanAutoInclude();check(repository.loadMedia().isEmpty())
                repository.openDb().use { db ->
                    for (table in listOf("local_media","auto_media","media_content")) check(db.rawQuery("SELECT COUNT(*) FROM $table",null).use { it.moveToFirst();it.getInt(0) }==0)
                    check(db.rawQuery("PRAGMA integrity_check",null).use { it.moveToFirst();it.getString(0) }=="ok")
                }
                ctx.getSharedPreferences("xgrab.storage",0).edit().putBoolean("content_dedup",false).commit()
            }
            test("Gallery numeric pages repair legacy lexical ranks and survive rescan") {
                val names=listOf("p1.jpg","p11.jpg","p19.jpg","p2.jpg","p20.jpg","p29.jpg","p3.jpg","p10.jpg")
                check(sortedGallery(names)==listOf("p1.jpg","p2.jpg","p3.jpg","p10.jpg","p11.jpg","p19.jpg","p20.jpg","p29.jpg"))
                check(sortedGallery(listOf("page11.jpg","page2.jpg","page1.jpg"))==listOf("page1.jpg","page2.jpg","page11.jpg"))
                check(sortedGallery(listOf("work_p10 (copy).png","work_p2 (copy).png","work_p1 (copy).png")).map(::galleryPageNumber)==listOf(1,2,10))
                check(sortedGallery(listOf("00011.webp","00002.webp","00001.webp"))==listOf("00001.webp","00002.webp","00011.webp"))
                check(naturalMediaCompare("9999999999999999999999999999_p2","9999999999999999999999999999_p11")<0)
                val box=File(root,"page-sort").apply { mkdirs() }
                val config=File(box,"folders.json")
                val sortCtx=object: ContextWrapper(ctx) {
                    override fun getFilesDir(): File=box
                    override fun getDatabasePath(name: String): File=File(box,name)
                }
                val isolated=NativeRepository(sortCtx,rules,posts,config,File(box,"catalog.db"))
                val pages=names.mapIndexed { i,n -> File(box,n).apply { writeText("sort page $i") } }
                isolated.openDb().use { db -> pages.forEachIndexed { i,f ->
                    val obj=JSONObject().put("id",i+1).put("path",f.path).put("category","P").put("collection_key","page-fixture").put("collection_order",i).put("favorite",true).put("gender","G").put("style","C")
                    db.execSQL("INSERT INTO auto_media VALUES(?,?,?)",arrayOf<Any>(i+1,f.path,obj.toString()))
                } }
                val expected=listOf(1,2,3,10,11,19,20,29)
                check(isolated.loadMedia().single().gallery.map(::galleryPageNumber)==expected)
                config.writeText(JSONArray().put(JSONObject().put("path",box.path).put("enabled",true).put("groupMode","folder")).toString())
                ctx.getSharedPreferences("xgrab.storage",0).edit().putBoolean("content_dedup",true).commit()
                isolated.scanAutoInclude()
                val reloaded=isolated.loadMedia().single()
                check(reloaded.gallery.map(::galleryPageNumber)==expected && reloaded.favorite && reloaded.gender=="G" && reloaded.style=="C")
                isolated.scanAutoInclude();check(isolated.loadMedia().single().gallery.map(::galleryPageNumber)==expected)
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
