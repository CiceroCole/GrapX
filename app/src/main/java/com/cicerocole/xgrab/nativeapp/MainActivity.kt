package com.cicerocole.xgrab.nativeapp

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.compose.BackHandler
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class NativeMedia(
    val id: Long,
    val path: String,
    val filename: String,
    val category: String,
    val gender: String?,
    val style: String?,
    val text: String?,
    val author: String?,
    val gallery: List<String>,
    val ext: String,
    val favorite: Boolean = false,
    val size: Long = 0L,
    val duration: Double? = null,
    val postUrl: String? = null,
    val createdAt: Long = 0L,
    val collectionKey: String? = null,
    val collectionOrder: Int? = null,
    val metadataPending: Boolean = false,
) {
    val isVideo get() = ext in setOf("mp4", "mov", "webm", "mkv", "m4v", "ts")
    val isAudio get() = ext in setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus")
    val displayTitle get() = text?.takeIf { it.isNotBlank() } ?: filename
}

private val thumbCache = object : android.util.LruCache<String, Bitmap>(64 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
}
private val thumbFailed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

private fun decodeThumb(path: String, video: Boolean): Bitmap? {
    thumbCache.get(path)?.let { return it }
    if (path in thumbFailed) return null
    val bitmap = runCatching {
        if (video) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(path)
                if (Build.VERSION.SDK_INT >= 27) {
                    retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 600, 600)
                } else retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { frame ->
                    val scale = minOf(1f, 600f / maxOf(frame.width, frame.height))
                    Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1), (frame.height * scale).toInt().coerceAtLeast(1), true)
                        .also { if (it !== frame) frame.recycle() }
                }
            } finally { retriever.release() }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 600 || bounds.outHeight / sample > 600) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }.getOrNull()
    if (bitmap != null) thumbCache.put(path, bitmap) else thumbFailed.add(path)
    return bitmap
}

@Composable
fun Thumb(path: String, video: Boolean, modifier: Modifier) {
    val bitmap by produceState<Bitmap?>(initialValue = thumbCache.get(path), path) {
        value = withContext(Dispatchers.IO) { decodeThumb(path, video) }
    }
    Box(modifier.background(Color(0xFF17171D)), contentAlignment = Alignment.Center) {
        bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Text(if (video) "▶" else "…", color = Color(0xFF4DA3FF), fontSize = 28.sp)
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeDiag.install(applicationContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + packageName)))
            }
        }
        val shared = intent?.getStringExtra(Intent.EXTRA_TEXT) ?: ""
        setContent { XgrabTheme { XgrabApp(this, shared) } }
    }
}

@Composable
fun XgrabTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(background = Color(0xFF08080A), surface = Color(0xFF121216), primary = Color(0xFF2D6CDF)), content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun XgrabApp(activity: Activity, initialCapture: String = "") {
    var tab by remember { mutableIntStateOf(0) }
    var items by remember { mutableStateOf<List<NativeMedia>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var playTarget by remember { mutableStateOf<Long?>(null) }
    DisposableEffect(tab, activity) {
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (tab == 2) {
            WindowCompat.setDecorFitsSystemWindows(activity.window, false)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            WindowCompat.setDecorFitsSystemWindows(activity.window, true)
        }
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
            WindowCompat.setDecorFitsSystemWindows(activity.window, true)
        }
    }
    BackHandler(enabled = tab == 2) { tab = 1 }
    val repo = remember { NativeRepository(activity.applicationContext) }
    val cookies = remember { CookieStore(activity.applicationContext) }
    var reloadKey by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        val queue = CaptureQueue(activity)
        if (queue.list().any { it.state == "queued" || it.state == "running" }) {
            CaptureProcessor.start(activity, cookies, repo)
        }
    }
    var importRevision by remember { mutableIntStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, repo) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            // Initial catalog display remains fast; imports run on IO while in foreground.
            kotlinx.coroutines.delay(1500)
            while (true) {
                try {
                    val changed = withContext(Dispatchers.IO) { repo.syncImportsIfChanged() }
                    if (changed) importRevision++
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Exception) { NativeDiag.failure(activity, "catalog.sync.failed", e) }
                kotlinx.coroutines.delay(60_000)
            }
        }
    }
    val captureRevision by CaptureProcessor.revision.collectAsState()
    LaunchedEffect(reloadKey, captureRevision, importRevision) {
        NativeDiag.log(activity, "catalog.load.start")
        loading = true
        runCatching {
            withContext(Dispatchers.IO) {
                val cookieFile = File(Environment.getExternalStorageDirectory(), "Download/xgrab/cookies.txt")
                if (!cookies.hasCookie() && cookieFile.isFile) runCatching { cookies.importFile(cookieFile) }
                var loaded = repo.loadMedia(validate = false)
                if (loaded.isEmpty()) {
                    repo.scanAutoInclude()
                    loaded = repo.loadMedia(validate = false)
                }
                loaded
            }
        }.onSuccess { fast ->
            items = fast
            loading = false
            error = null
            NativeDiag.log(activity, "catalog.fast.done", fast.size.toString())
            launch(Dispatchers.IO) {
                val valid = fast.filter { File(it.path).isFile }
                withContext(Dispatchers.Main) {
                    if (valid.size != fast.size) {
                        items = valid
                        NativeDiag.log(activity, "catalog.validate.done", valid.size.toString())
                    }
                }
            }
        }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; error = it.message; loading = false; NativeDiag.log(activity, "catalog.load.failed", it.message ?: "") }
    }
    val sharedPrefs = remember { PlaybackPrefs(activity) }
    var sharedFilter by remember { mutableStateOf(sharedPrefs.load()) }
    fun setSharedFilter(next: PlayFilter) {
        val value = if (next.mode == "random" && sharedFilter.mode != "random") next.copy(randomSeed = System.nanoTime()) else next
        sharedFilter = value
        sharedPrefs.save(value)
    }
    Scaffold(
        containerColor = Color(0xFF08080A),
        contentWindowInsets = if (tab == 2) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
        bottomBar = {
            // The same compact Douyin-style navigation is used on every page.
            Row(Modifier.fillMaxWidth().background(Color(0xFF0D0D10)).navigationBarsPadding().height(52.dp),
                verticalAlignment = Alignment.CenterVertically) {
                listOf("采集", "媒体", "播放", "设置").forEachIndexed { index, label ->
                    Column(Modifier.weight(1f).fillMaxHeight().clickable { tab = index },
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Text(label, color = if(index == tab) Color.White else Color(0xFFAAAAAF),
                            fontSize = 15.sp, fontWeight = if(index == tab) FontWeight.Bold else FontWeight.Normal)
                        if(index == tab) Box(Modifier.padding(top = 4.dp).width(18.dp).height(2.dp).background(Color.White))
                    }
                }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad)) {
            when (tab) {
                0 -> CaptureScreen(repo, cookies, initialCapture) { reloadKey++ }
                1 -> MediaGrid(items, loading, error, repo, sharedFilter, { setSharedFilter(it) }, { reloadKey++ }) { item -> setSharedFilter(PlayFilter(order = sharedFilter.order)); playTarget = item.id; tab = 2 }
                2 -> PlaybackTab(items, repo, sharedFilter, { setSharedFilter(it) }, initialId = playTarget, onTargetConsumed = { playTarget = null }, onExit = { tab = 1 },
                    onMediaUpdated = { updated -> items = items.map { if (it.id == updated.id) updated else it } }) { reloadKey++ }
                else -> SettingsScreen(repo, cookies, items.size) { reloadKey++ }
            }
        }
    }
}

@Composable
fun CaptureScreen(repo: NativeRepository, cookies: CookieStore, initialText: String = "", onChanged: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val queue = remember { CaptureQueue(context) }
    var input by remember { mutableStateOf(initialText) }
    var status by remember { mutableStateOf<String?>(null) }
    var jobs by remember { mutableStateOf(queue.list()) }
    var pending by remember { mutableStateOf<List<String>>(emptyList()) }
    var detailJob by remember { mutableStateOf<CaptureJob?>(null) }
    var preview by remember { mutableStateOf<String?>(null) }
    DisposableEffect(queue) {
        val prefs = context.applicationContext.getSharedPreferences("xgrab.capture.queue", android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "jobs") jobs = queue.list()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun parseIds(text: String) = capturePostIds(text)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("采集", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = input,
            onValueChange = { input = it },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
            maxLines = 6,
            placeholder = { Text("粘贴 X 链接，可多条") },
            label = { Text("推文链接") },
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                val targets = parseIds(input)
                if (targets.isEmpty()) { status = "没有识别到推文 ID"; return@OutlinedButton }
                pending = (pending + targets.map { "https://x.com/i/status/" + it }).distinct()
                input = ""
                status = "待提交 " + pending.size + " 条"
            }, modifier = Modifier.weight(1f)) { Text("添加链接") }
            Button(onClick = {
                val targets = parseIds(if (pending.isNotEmpty()) pending.joinToString("\n") else input)
                if (targets.isEmpty()) { status = "没有识别到推文 ID"; return@Button }
                if (!cookies.hasCookie()) { status = "请先在设置中导入 X Cookie"; return@Button }
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { queue.add(targets.map { "https://x.com/i/status/" + it }) } }
                        .onSuccess {
                            jobs = it
                            status = "已加入 " + targets.size + " 条任务"
                            pending = emptyList(); input = ""
                            CaptureProcessor.start(context, cookies, repo)
                        }.onFailure { status = "提交失败：" + it.message; NativeDiag.failure(context, "capture.submit.failed", it) }
                }
            }, modifier = Modifier.weight(1f)) { Text("提交下载") }
        }
        if (pending.isNotEmpty()) {
            pending.take(6).forEach { url ->
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(parseIds(url).firstOrNull() ?: url, color = Color(0xFFB9C1CD), fontSize = 10.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { pending = pending - url }) { Text("删除", fontSize = 10.sp) }
                }
            }
        }
        status?.let { Text(it, color = Color(0xFF9AA3B2), fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)) }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("任务", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            if (jobs.any { it.state == "failed" }) {
                TextButton(onClick = {
                    queue.retryFailed()
                    jobs = queue.list()
                    CaptureProcessor.start(context, cookies, repo)
                }) { Text("全部重试", fontSize = 11.sp) }
                TextButton(onClick = { queue.clearFailed(); jobs = queue.list() }) { Text("清空失败", fontSize = 11.sp) }
            }
        }
        jobs.asReversed().forEach { job ->
            Row(Modifier.fillMaxWidth().padding(vertical = 5.dp).clickable { detailJob = job }, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(job.postId, color = Color(0xFFB9C1CD), fontSize = 11.sp)
                    job.error?.let { Text(it, color = Color(0xFFFF7B7B), fontSize = 10.sp, maxLines = 1) }
                }
                Text(when (job.state) {
                    "done" -> "已入库"
                    "failed" -> "失败"
                    "running" -> "下载中"
                    else -> "排队"
                }, color = when (job.state) {
                    "done" -> Color(0xFF3DDC84)
                    "failed" -> Color(0xFFFF7B7B)
                    "running" -> Color(0xFF4DA3FF)
                    else -> Color(0xFFC9A227)
                }, fontSize = 11.sp)
                if (job.state == "failed") {
                    TextButton(onClick = {
                        queue.update(job.copy(state = "queued", error = null))
                        jobs = queue.list()
                        CaptureProcessor.start(context, cookies, repo)
                    }) { Text("重试", fontSize = 11.sp) }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("下载目录：Download/xgrab/.media/", color = Color(0xFF6E7684), fontSize = 11.sp)
    }
    detailJob?.let { job ->
        AlertDialog(
            onDismissRequest = { detailJob = null },
            title = { Text("任务详情") },
            text = {
                Column {
                    Text("推文 ID：" + job.postId, color = Color(0xFFB9C1CD), fontSize = 12.sp)
                    Text("状态：" + job.state, color = Color(0xFFB9C1CD), fontSize = 12.sp)
                    if (job.error != null) Text("错误：" + job.error, color = Color(0xFFFF7B7B), fontSize = 11.sp)
                    Text(job.url, color = Color(0xFF6E7684), fontSize = 10.sp)
                    preview?.let { Text(it, color = Color(0xFFB9C1CD), fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp)) }
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        scope.launch {
                            preview = "正在获取…"
                            preview = runCatching {
                                withContext(Dispatchers.IO) {
                                    val post = XClient(context, cookies).resolve(job.postId)
                                    "作者：" + post.author + " · 媒体 " + post.media.size + " 个"
                                }
                            }.getOrElse { "预览失败：" + it.message }
                        }
                    }) { Text("在线预览") }
                    TextButton(onClick = {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(job.url)))
                        detailJob = null
                    }) { Text("浏览器打开") }
                }
            },
            dismissButton = { TextButton(onClick = { detailJob = null }) { Text("关闭") } },
        )
    }
}

@Composable
private fun CompactFilterDropdown(
    label: String,
    value: String,
    options: List<Pair<String, String>>,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Column(
            Modifier.fillMaxWidth().clickable { open = true }.padding(horizontal = 4.dp, vertical = 4.dp),
        ) {
            Text(label, color = Color(0xFF6E7684), fontSize = 9.sp, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(value, color = Color(0xFFB9C1CD), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Text(" ▾", color = Color(0xFF4DA3FF), fontSize = 9.sp)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (key, text) ->
                DropdownMenuItem(
                    text = { Text(text, color = if (key == options.firstOrNull { it.second == value }?.first) Color(0xFF4DA3FF) else Color(0xFFB9C1CD), fontSize = 12.sp) },
                    onClick = { open = false; onSelect(key) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaGrid(
    items: List<NativeMedia>,
    loading: Boolean,
    error: String?,
    repo: NativeRepository,
    filter: PlayFilter,
    onFilterChange: (PlayFilter) -> Unit,
    onChanged: () -> Unit,
    onOpen: (NativeMedia) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var listMode by remember { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var showClassify by remember { mutableStateOf(false) }
    var showDelete by remember { mutableStateOf(false) }
    var classifyGender by remember { mutableStateOf("B") }
    var classifyStyle by remember { mutableStateOf("R") }
    var message by remember { mutableStateOf<String?>(null) }
    var filtersExpanded by remember { mutableStateOf(false) }
    val selectedItems = items.filter { it.id in selected }

    val shown = remember(items, filter) { filteredForPlayback(items, filter) }

    fun toggle(item: NativeMedia) {
        selected = if (item.id in selected) selected - item.id else selected + item.id
        if (selected.isEmpty()) selecting = false
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF08080A))) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selecting) {
                Text("已选 " + selected.size + " 项", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { selected = shown.map { it.id }.toSet(); selecting = selected.isNotEmpty() }) {
                    Text("全选", fontSize = 12.sp)
                }
                TextButton(onClick = { selecting = false; selected = emptySet() }) { Text("取消", fontSize = 12.sp) }
            } else {
                Text("媒体库", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { listMode = false }) { Text("网格", color = if (!listMode) Color(0xFF4DA3FF) else Color(0xFF9AA3B2), fontSize = 11.sp) }
                TextButton(onClick = { listMode = true }) { Text("列表", color = if (listMode) Color(0xFF4DA3FF) else Color(0xFF9AA3B2), fontSize = 11.sp) }
                Text(items.size.toString() + " 项", color = Color(0xFF9AA3B2), fontSize = 12.sp)
            }
        }
        if (!selecting) {
            if (filtersExpanded) {
            Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("ALL" to "全部", "P" to "图片", "V" to "视频", "A" to "音频", "FAV" to "收藏").forEach { (key, label) ->
                    TextButton(onClick = { onFilterChange(filter.copy(category = key)) }) {
                        Text(if (filter.category == key) "● " + label else label, color = if (filter.category == key) Color(0xFF4DA3FF) else Color(0xFF9AA3B2), fontSize = 12.sp)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("性别", color = Color(0xFF7F8794), fontSize = 11.sp, modifier = Modifier.padding(end = 2.dp))
                listOf("ALL" to "全部", "B" to "B", "G" to "G").forEach { (key, label) ->
                    TextButton(onClick = { onFilterChange(filter.copy(gender = key)) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text(if (filter.gender == key) "● " + label else label, color = if (filter.gender == key) Color(0xFF4DA3FF) else Color(0xFF9AA3B2), fontSize = 11.sp) }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("风格", color = Color(0xFF7F8794), fontSize = 11.sp, modifier = Modifier.padding(end = 2.dp))
                listOf("ALL" to "全部", "R" to "R", "C" to "C").forEach { (key, label) ->
                    TextButton(onClick = { onFilterChange(filter.copy(style = key)) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text(if (filter.style == key) "● " + label else label, color = if (filter.style == key) Color(0xFF4DA3FF) else Color(0xFF9AA3B2), fontSize = 11.sp) }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("排序", color = Color(0xFF7F8794), fontSize = 11.sp, modifier = Modifier.padding(end = 2.dp))
                listOf("time" to "时间", "size" to "大小", "duration" to "时长").forEach { (key, label) ->
                    TextButton(onClick = { onFilterChange(toggleOrder(filter, key)) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text(if (filter.order == key) "● " + orderLabel(filter, key, label) else label, color = if (filter.order == key) Color(0xFF4DA3FF) else Color(0xFF9AA3B2), fontSize = 11.sp) }
                }
            }
            Row(Modifier.padding(horizontal = 12.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("模式", color = Color(0xFF7F8794), fontSize = 11.sp, modifier = Modifier.padding(top = 12.dp, end = 4.dp))
                listOf("default" to "默认", "favorites" to "收藏", "uncategorized" to "未分类", "random" to "随机").forEach { (key, label) ->
                    TextButton(onClick = { onFilterChange(filter.copy(mode = key)) }) { Text(if (filter.mode == key) "● " + label else label, color = if (filter.mode == key) Color(0xFF4DA3FF) else Color(0xFF9AA3B2), fontSize = 11.sp) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { filtersExpanded = false }) { Text("收起筛选 ▴", fontSize = 11.sp) }
            }
            } else {
                val categoryOptions = listOf("ALL" to "全部", "P" to "图片", "V" to "视频", "A" to "音频", "FAV" to "收藏")
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    CompactFilterDropdown("类型", categoryOptions.firstOrNull { it.first == filter.category }?.second ?: "全部", categoryOptions, Modifier.weight(1f)) {
                        onFilterChange(filter.copy(category = it))
                    }
                    CompactFilterDropdown("性别", if (filter.gender == "ALL") "全部" else filter.gender, listOf("ALL" to "全部", "B" to "B", "G" to "G"), Modifier.weight(0.8f)) {
                        onFilterChange(filter.copy(gender = it))
                    }
                    CompactFilterDropdown("风格", if (filter.style == "ALL") "全部" else filter.style, listOf("ALL" to "全部", "R" to "R", "C" to "C"), Modifier.weight(0.8f)) {
                        onFilterChange(filter.copy(style = it))
                    }
                    CompactFilterDropdown("排序", orderLabel(filter, filter.order, when (filter.order) { "size" -> "大小"; "duration" -> "时长"; else -> "时间" }), listOf("time" to orderLabel(filter, "time", "时间"), "size" to orderLabel(filter, "size", "大小"), "duration" to orderLabel(filter, "duration", "时长")), Modifier.weight(1f)) {
                        onFilterChange(toggleOrder(filter, it))
                    }
                    CompactFilterDropdown("模式", when (filter.mode) { "favorites" -> "收藏"; "uncategorized" -> "未分类"; "random" -> "随机"; else -> "默认" }, listOf("default" to "默认", "favorites" to "收藏", "uncategorized" to "未分类", "random" to "随机"), Modifier.weight(1f)) {
                        onFilterChange(filter.copy(mode = it))
                    }
                    TextButton(onClick = { filtersExpanded = true }, modifier = Modifier.width(46.dp), contentPadding = PaddingValues(0.dp)) {
                        Text("展开", fontSize = 10.sp, color = Color(0xFF4DA3FF))
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("长按继续选择，点击切换", color = Color(0xFF8C94A3), fontSize = 11.sp)
            }
        }

        Box(Modifier.weight(1f)) {
            if (loading) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else if (error != null) Text("读取失败：" + error, color = Color(0xFFFF6B6B), modifier = Modifier.padding(16.dp))
            else if (listMode) LazyColumn(contentPadding = PaddingValues(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(shown) { item ->
                    val isSelected = item.id in selected
                    Row(
                        Modifier.fillMaxWidth()
                            .combinedClickable(
                                onClick = { if (selecting) toggle(item) else onOpen(item) },
                                onLongClick = { selecting = true; selected = selected + item.id },
                            )
                            .background(if (isSelected) Color(0xFF1B2A44) else Color(0xFF121216))
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box {
                            Thumb(item.path, item.isVideo, Modifier.size(74.dp).clip(RoundedCornerShape(8.dp)))
                            if (isSelected) Text("✓", color = Color.White, fontSize = 18.sp, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp))
                        }
                        Column(Modifier.padding(start = 10.dp).weight(1f)) {
                            Text(item.displayTitle, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(item.category + (item.gender?.let { " · " + it } ?: "") + (item.style?.let { " · " + it } ?: ""), color = Color(0xFF9AA3B2), fontSize = 10.sp, modifier = Modifier.padding(top = 4.dp))
                        }
                        if (!selecting) Text("›", color = Color(0xFF9AA3B2), fontSize = 22.sp)
                    }
                }
            } else LazyVerticalGrid(columns = GridCells.Fixed(3), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                itemsIndexed(shown) { _, item ->
                    val isSelected = item.id in selected
                    Column(
                        Modifier.combinedClickable(
                            onClick = { if (selecting) toggle(item) else onOpen(item) },
                            onLongClick = { selecting = true; selected = selected + item.id },
                        ),
                    ) {
                        Box {
                            Thumb(item.path, item.isVideo, Modifier.fillMaxWidth().aspectRatio(0.76f).clip(RoundedCornerShape(8.dp)))
                            if (isSelected) {
                                Box(Modifier.matchParentSize().background(Color(0x663A7BFF)).clip(RoundedCornerShape(8.dp)))
                                Text("✓", color = Color.White, fontSize = 20.sp, modifier = Modifier.align(Alignment.TopEnd).padding(6.dp))
                            }
                        }
                        Text(item.displayTitle, color = Color.White, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
                    }
                }
            }
        }

        if (selecting) {
            Row(
                Modifier.fillMaxWidth().background(Color(0xFF15151C)).padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SelectionAction("分类", Modifier.weight(1f)) { showClassify = true }
                SelectionAction("删除", Modifier.weight(1f)) { showDelete = true }
                SelectionAction("分享", Modifier.weight(1f)) {
                    if (selectedItems.isNotEmpty()) shareFiles(context, selectedItems.map { File(it.path) })
                }
                SelectionAction("导出", Modifier.weight(1f)) {
                    if (selectedItems.isNotEmpty()) {
                        scope.launch {
                            message = "正在打包…"
                            runCatching { withContext(Dispatchers.IO) { SelectionZip.export(context, selectedItems) } }
                                .onSuccess { file ->
                                    message = "已导出：" + file.name + "（" + (file.length() / 1024 / 1024) + " MB）"
                                    shareFiles(context, listOf(file))
                                }
                                .onFailure { message = "导出失败：" + it.message }
                        }
                    }
                }
            }
        }
        message?.let { Text(it, color = Color(0xFFB9C1CD), fontSize = 11.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
    }

    if (showClassify) {
        AlertDialog(
            onDismissRequest = { showClassify = false },
            title = { Text("批量分类 · " + selected.size + " 项") },
            text = {
                Column {
                    Text("性别", color = Color(0xFF9AA3B2), fontSize = 11.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("B", "G").forEach { v -> FilterChip(selected = classifyGender == v, onClick = { classifyGender = v }, label = { Text(v) }) }
                    }
                    Text("风格", color = Color(0xFF9AA3B2), fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("R", "C").forEach { v -> FilterChip(selected = classifyStyle == v, onClick = { classifyStyle = v }, label = { Text(v) }) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val ids = selectedItems
                    showClassify = false
                    scope.launch {
                        withContext(Dispatchers.IO) { ids.forEach { repo.updateMeta(it.id, classifyGender, classifyStyle, null) } }
                        selecting = false; selected = emptySet(); onChanged()
                    }
                }) { Text("应用") }
            },
            dismissButton = { TextButton(onClick = { showClassify = false }) { Text("取消") } },
        )
    }
    if (showDelete) {
        AlertDialog(
            onDismissRequest = { showDelete = false },
            title = { Text("删除 " + selected.size + " 项？") },
            text = { Text("会同时删除数据库记录和本地文件，无法撤销。", color = Color(0xFFB9C1CD), fontSize = 12.sp) },
            confirmButton = {
                TextButton(onClick = {
                    val ids = selectedItems.map { it.id }
                    showDelete = false
                    scope.launch {
                        withContext(Dispatchers.IO) { ids.forEach { repo.deleteMedia(it) } }
                        selecting = false; selected = emptySet(); onChanged()
                    }
                }) { Text("删除", color = Color(0xFFFF6B6B)) }
            },
            dismissButton = { TextButton(onClick = { showDelete = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun SelectionAction(label: String, modifier: Modifier, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = modifier.height(48.dp), contentPadding = PaddingValues(horizontal = 2.dp)) {
        Text(label, fontSize = 12.sp)
    }
}

@Composable
fun PlayHint(onOpen: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Button(onClick = onOpen) { Text("打开播放") }
    }
}

data class PlayFilter(
    val category: String = "ALL",
    val gender: String = "ALL",
    val style: String = "ALL",
    val mode: String = "default",
    val author: String? = null,
    val order: String = "time",
    val descending: Boolean = true,
    val randomSeed: Long = System.nanoTime(),
)

private fun orderLabel(filter: PlayFilter, key: String, base: String): String {
    if (filter.order != key) return base
    return base + if (filter.descending) " ↑" else " ↓"
}

private fun toggleOrder(filter: PlayFilter, key: String): PlayFilter {
    return if (filter.order == key) filter.copy(descending = !filter.descending)
    else filter.copy(order = key, descending = true)
}

fun filteredForPlayback(items: List<NativeMedia>, filter: PlayFilter): List<NativeMedia> {
    val list = items.filter { item ->
        (filter.category == "ALL" || (filter.category == "FAV" && item.favorite) || item.category == filter.category) &&
            (filter.gender == "ALL" || item.gender == filter.gender) &&
            (filter.style == "ALL" || item.style == filter.style) &&
            (filter.author == null || item.author == filter.author) &&
            (filter.mode != "favorites" || item.favorite) &&
            (filter.mode != "uncategorized" || item.gender == null || (item.category != "A" && item.style == null))
    }
    if (filter.mode == "random") return list.sortedBy { it.id }.shuffled(kotlin.random.Random(filter.randomSeed))
    val sorted = when (filter.order) {
        "size" -> if (filter.descending) list.sortedByDescending { it.size }.toList() else list.sortedBy { it.size }.toList()
        "duration" -> if (filter.descending) list.sortedByDescending { it.duration ?: 0.0 }.toList() else list.sortedBy { it.duration ?: 0.0 }.toList()
        else -> if (filter.descending) list.sortedByDescending { it.createdAt }.toList() else list.sortedBy { it.createdAt }.toList()
    }
    return sorted
}

@Composable
private fun FilterSection(label: String, options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(label, color = Color(0xFF9AA3B2), fontSize = 11.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { (value, text) ->
                FilterChip(
                    selected = selected == value,
                    onClick = { onSelect(value) },
                    modifier = Modifier.weight(1f),
                    label = { Text(text, maxLines = 1, fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center) },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaybackTab(
    items: List<NativeMedia>,
    repo: NativeRepository,
    filter: PlayFilter,
    onFilterChange: (PlayFilter) -> Unit,
    initialId: Long? = null,
    onTargetConsumed: () -> Unit = {},
    onExit: () -> Unit = {},
    onMediaUpdated: (NativeMedia) -> Unit = {},
    onChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    val prefs = remember { PlaybackPrefs(context) }
    var showFilter by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<NativeMedia?>(null) }
    var authorPage by remember { mutableStateOf<String?>(null) }
    var startId by remember(filter) { mutableStateOf<Long?>(null) }
    var targetId by remember(filter) { mutableStateOf<Long?>(initialId) }
    LaunchedEffect(initialId) {
        if (initialId != null) {
            targetId = initialId
            onTargetConsumed()
        }
    }
    val filtered = remember(items, filter) { filteredForPlayback(items, filter) }
    val initial = filtered.indexOfFirst { it.id == (startId ?: targetId) }.coerceAtLeast(0)
    if (authorPage != null) {
        AuthorPage(authorPage!!, items, onBack = { authorPage = null }) { item ->
            onFilterChange(filter.copy(author = item.author))
            startId = item.id
            authorPage = null
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        if (filtered.isEmpty()) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text("没有符合条件的媒体", color = Color(0xFF9AA3B2))
                Spacer(Modifier.height(12.dp))
                Button(onClick = { onFilterChange(PlayFilter()) }) { Text("重置筛选") }
            }
        } else {
            Box(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp).then(Modifier.zIndex(1f)), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onExit) { Text("‹ 返回", color = Color.White) }
                    if (filter.mode == "uncategorized") Text("未分类", color = Color(0xFFF5C451), fontSize = 11.sp, modifier = Modifier.padding(start = 10.dp))
                    Spacer(Modifier.width(12.dp))
                    TextButton(onClick = { showFilter = true }) { Text("☰ 筛选", color = Color.White, fontSize = 12.sp) }
                    if (filter.author != null) {
                        TextButton(onClick = { onFilterChange(filter.copy(author = null)) }) { Text("退出作者", color = Color(0xFFF5C451), fontSize = 11.sp) }
                    }
                    Spacer(Modifier.weight(1f))
                }
                Box(Modifier.fillMaxSize()) {
                    key(filter) {
                        PlayerScreen(
                            filtered,
                            initial,
                            repo,
                            embedded = true,
                            showHeader = false,
                            onAuthor = { author -> authorPage = author; onFilterChange(filter.copy(author = author)) },
                            onDetail = { detail = it },
                            onPageChange = { prefs.saveLastId(it) },
                            onMediaUpdated = onMediaUpdated,
                            playbackEnabled = detail == null && !showFilter,
                        ) { }
                    }
                }
            }
        }
        if (showFilter) {
            ModalBottomSheet(
                onDismissRequest = { showFilter = false },
                containerColor = Color(0xFF15151C),
                dragHandle = { BottomSheetDefaults.DragHandle(color = Color(0xFF3A3A44)) },
            ) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
                    Text("播放筛选", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text("筛选只影响播放列表，不会删除媒体", color = Color(0xFF8C94A3), fontSize = 11.sp)
                    Spacer(Modifier.height(16.dp))
                    FilterSection("媒体类型", listOf("ALL" to "全部", "P" to "图片", "V" to "视频", "A" to "音频"), filter.category) {
                        onFilterChange(filter.copy(category = it))
                    }
                    FilterSection("性别", listOf("ALL" to "全部", "B" to "B", "G" to "G"), filter.gender) {
                        onFilterChange(filter.copy(gender = it))
                    }
                    FilterSection("风格", listOf("ALL" to "全部", "R" to "R", "C" to "C"), filter.style) {
                        onFilterChange(filter.copy(style = it))
                    }
                    FilterSection("排序", listOf("time" to orderLabel(filter, "time", "时间"), "size" to orderLabel(filter, "size", "大小"), "duration" to orderLabel(filter, "duration", "时长")), filter.order) {
                        onFilterChange(toggleOrder(filter, it))
                    }
                    FilterSection("播放模式", listOf("default" to "默认", "favorites" to "收藏", "uncategorized" to "未分类", "random" to "随机"), filter.mode) {
                        onFilterChange(filter.copy(mode = it))
                    }
                    if (filter.author != null) {
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("作者：" + filter.author, color = Color(0xFFB9C1CD), fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { onFilterChange(filter.copy(author = null)) }) { Text("清除作者", fontSize = 11.sp) }
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = { onFilterChange(PlayFilter()) },
                            modifier = Modifier.weight(1f).height(48.dp),
                        ) { Text("重置全部", fontSize = 13.sp) }
                        Button(
                            onClick = { showFilter = false },
                            modifier = Modifier.weight(1f).height(48.dp),
                        ) { Text("完成", fontSize = 13.sp) }
                    }
                }
            }
        }
            detail?.let { item ->
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text("媒体详情") },
            text = {
                Column {
                    Text(item.displayTitle, color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("作者：" + (item.author ?: "未知"), color = Color(0xFF9AA3B2), fontSize = 12.sp)
                    Text("分类：" + item.category + " / " + (item.gender ?: "-") + " / " + (item.style ?: "-"), color = Color(0xFF9AA3B2), fontSize = 12.sp)
                    Text(item.path, color = Color(0xFF6E7684), fontSize = 10.sp, maxLines = 4)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("B" to "B", "G" to "G").forEach { (v, l) ->
                            FilterChip(selected = item.gender == v, onClick = {
                                runCatching { repo.updateMeta(item.id, v, item.style, null) }
                                detail = item.copy(gender = v)
                                onChanged()
                            }, label = { Text(l) })
                        }
                        if (item.category != "A") listOf("R" to "R", "C" to "C").forEach { (v, l) ->
                            FilterChip(selected = item.style == v, onClick = {
                                runCatching { repo.updateMeta(item.id, item.gender, v, null) }
                                detail = item.copy(style = v)
                                onChanged()
                            }, label = { Text(l) })
                        }
                    }
                    Row {
                        TextButton(onClick = { if (item.postUrl != null) context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.postUrl))) }) { Text("打开原帖") }
                        TextButton(onClick = { shareMedia(context, item) }) { Text("分享") }
                        TextButton(onClick = {
                            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("path", item.path))
                        }) { Text("复制路径") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { detail = null }) { Text("关闭") } },
            dismissButton = {
                TextButton(onClick = {
                    if (runCatching { repo.deleteMedia(item.id) }.getOrDefault(false)) {
                        detail = null
                        onChanged()
                    }
                }) { Text("删除", color = Color(0xFFFF6B6B)) }
            },
        )
    }

    }
}

@Composable
fun AuthorPage(author: String, items: List<NativeMedia>, onBack: () -> Unit, onPick: (NativeMedia) -> Unit) {
    val list = remember(author, items) { items.filter { it.author == author } }
    Column(Modifier.fillMaxSize().background(Color(0xFF08080A))) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ 返回", color = Color.White) }
            Text("作者：" + author, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Text(list.size.toString() + " 项", color = Color(0xFF9AA3B2), fontSize = 12.sp)
        }
        LazyVerticalGrid(columns = GridCells.Fixed(3), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(list) { _, item ->
                Column(Modifier.clickable { onPick(item) }) {
                    Thumb(item.path, item.isVideo, Modifier.fillMaxWidth().aspectRatio(0.76f).clip(RoundedCornerShape(8.dp)))
                    Text(item.displayTitle, color = Color.White, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PlayerScreen(
    items: List<NativeMedia>,
    initial: Int,
    repo: NativeRepository,
    embedded: Boolean = false,
    onFilter: (() -> Unit)? = null,
    onAuthor: ((String) -> Unit)? = null,
    onDetail: ((NativeMedia) -> Unit)? = null,
    onPageChange: (Long) -> Unit = {},
    showHeader: Boolean = true,
    playbackEnabled: Boolean = true,
    onMediaUpdated: (NativeMedia) -> Unit = {},
    onClose: () -> Unit,
) {
    if (items.isEmpty()) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("没有媒体") }; return }
    val pager = rememberPagerState(initialPage = initial.coerceIn(0, items.lastIndex)) { items.size }
    LaunchedEffect(pager.currentPage) { items.getOrNull(pager.currentPage)?.let { onPageChange(it.id) } }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var overrides by remember { mutableStateOf<Map<Long, NativeMedia>>(emptyMap()) }
    var localAuthor by remember { mutableStateOf<String?>(null) }
    var localDetail by remember { mutableStateOf<NativeMedia?>(null) }
    if (localAuthor != null) {
        AuthorPage(localAuthor!!, items, onBack = { localAuthor = null }) { item ->
            val target = items.indexOfFirst { it.id == item.id }
            localAuthor = null
            if (target >= 0) scope.launch { pager.animateScrollToPage(target) }
        }
        return
    }
    fun swipeAuthor(direction: Int) {
        val current = items.getOrNull(pager.currentPage) ?: return
        if (current.category != "V" && current.category != "A") return
        if (current.author == null) return
        val group = items.indices.filter {
            val m = items[it]
            m.author == current.author && m.category == current.category
        }
        val at = group.indexOf(pager.currentPage)
        val target = if (at >= 0) at + direction else -1
        if (target in group.indices) scope.launch { pager.animateScrollToPage(group[target]) }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        VerticalPager(state = pager, beyondViewportPageCount = 1, key = { items[it].id }, modifier = Modifier.fillMaxSize()) { page ->
            val original = items.getOrNull(page) ?: return@VerticalPager
            val item = overrides[original.id] ?: original
            fun save(gender: String?, style: String?, favorite: Boolean?) {
                scope.launch {
                    try {
                        val updated = withContext(Dispatchers.IO) { repo.updateMediaMeta(item, gender, style, favorite) }
                        overrides = overrides + (item.id to updated)
                        onMediaUpdated(updated)
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e
                    } catch (e: Exception) {
                        NativeDiag.failure(context, "media.classify.failed", e)
                        android.widget.Toast.makeText(context, "分类保存失败：" + e.message, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            MediaPage(
                item = item,
                active = playbackEnabled && pager.settledPage == page && localDetail == null,
                onFavorite = { save(null, null, !item.favorite) },
                onGender = { save(if (item.gender == "B") "G" else "B", null, null) },
                onStyle = { save(null, if (item.style == "R") "C" else "R", null) },
                onAuthor = { item.author?.let { author -> onAuthor?.invoke(author) ?: run { localAuthor = author } } },
                onShare = { shareMedia(context, item) },
                onDetail = { onDetail?.invoke(item) ?: run { localDetail = item } },
                onHorizontalSwipe = { direction -> swipeAuthor(direction) },
            )
        }
        if (showHeader) Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (embedded) {
                Text("播放", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            } else {
                TextButton(onClick = onClose) { Text("‹ 返回", color = Color.White) }
            }
            if (onFilter != null) TextButton(onClick = onFilter) { Text("筛选", color = Color.White, fontSize = 12.sp) }
            Spacer(Modifier.weight(1f))
            Text((pager.currentPage + 1).toString() + " / " + items.size, color = Color.White)
        }
    }
    localDetail?.let { item ->
        AlertDialog(
            onDismissRequest = { localDetail = null },
            title = { Text("媒体详情") },
            text = {
                Column {
                    Text(item.displayTitle, color = Color.White)
                    Text("作者：" + (item.author ?: "未知"), color = Color(0xFF9AA3B2), fontSize = 12.sp)
                    Text(item.path, color = Color(0xFF6E7684), fontSize = 10.sp, maxLines = 4)
                    Row {
                        TextButton(onClick = {
                            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("path", item.path))
                        }) { Text("复制路径") }
                        TextButton(onClick = { shareMedia(context, item) }) { Text("分享") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { localDetail = null }) { Text("关闭") } },
        )
    }

}

@Composable
fun MediaPage(item: NativeMedia, active: Boolean = true, onFavorite: () -> Unit = {}, onGender: () -> Unit = {}, onStyle: () -> Unit = {}, onAuthor: () -> Unit = {}, onShare: () -> Unit = {}, onDetail: () -> Unit = {}, onHorizontalSwipe: (Int) -> Unit = {}) {
    var galleryIndex by remember(item.id, item.path) { mutableIntStateOf(0) }
    val currentPath = item.gallery.getOrNull(galleryIndex) ?: item.path
    val currentLabel = if (item.gallery.size > 1) File(currentPath).name else item.displayTitle
    val swipe = if ((item.category == "V" || item.category == "A") && item.gallery.size <= 1) {
        Modifier.pointerInput(item.path) {
            var total = 0f
            detectHorizontalDragGestures(
                onHorizontalDrag = { change, amount ->
                    total += amount
                    change.consume()
                },
                onDragEnd = {
                    if (total < -70f) onHorizontalSwipe(1)
                    if (total > 70f) onHorizontalSwipe(-1)
                    total = 0f
                },
                onDragCancel = { total = 0f },
            )
        }
    } else Modifier
    Box(Modifier.fillMaxSize().then(swipe), contentAlignment = Alignment.Center) {
        when {
            item.isVideo -> VideoView(item, active = active, onDoubleTap = onFavorite)
            item.isAudio -> if (active) AudioPlayer(item) else Text("♪", color = Color.White, fontSize = 72.sp)
            item.gallery.size > 1 -> GalleryImage(item.gallery) { galleryIndex = it }
            else -> LocalImage(item.path, Modifier.fillMaxSize(), ContentScale.Crop)
        }
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(210.dp)
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x88000000)))))
        Column(Modifier.align(Alignment.BottomEnd).padding(end = 10.dp, bottom = 110.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            TextButton(onClick = onAuthor, modifier = Modifier.height(44.dp), contentPadding = PaddingValues(0.dp)) {
                Text(item.author?.take(1) ?: "?", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
            TextButton(onClick = onFavorite, modifier = Modifier.height(44.dp), contentPadding = PaddingValues(0.dp)) { Text(if (item.favorite) "♥" else "♡", color = if (item.favorite) Color(0xFFFF496C) else Color.White, fontSize = 28.sp) }
            TextButton(onClick = onGender, modifier = Modifier.height(44.dp), contentPadding = PaddingValues(0.dp)) { Text(item.gender ?: "B/G", color = Color.White, fontSize = 21.sp) }
            TextButton(onClick = onStyle, modifier = Modifier.height(44.dp), contentPadding = PaddingValues(0.dp)) { Text(item.style ?: "R/C", color = Color.White, fontSize = 21.sp) }
            TextButton(onClick = onShare, modifier = Modifier.height(44.dp), contentPadding = PaddingValues(0.dp)) { Text("↗", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold) }
        }
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 16.dp, end = 82.dp, bottom = 32.dp).clickable(onClick = onDetail)) {
            Text(item.author ?: "未知作者", color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.clickable(onClick = onAuthor))
            if(item.metadataPending) Text("资料待补全", color = Color(0xFFF5C451), fontSize = 10.sp)
            Text(currentLabel, color = Color.White, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (item.gallery.size > 1) {
                Text((galleryIndex + 1).toString() + " / " + item.gallery.size, color = Color(0xFF7F8794), fontSize = 10.sp)
            }
            if (item.gender == null || (item.category != "A" && item.style == null)) {
                Text("缺：" + listOfNotNull(if (item.gender == null) "性别" else null, if (item.category != "A" && item.style == null) "风格" else null).joinToString(" / "), color = Color(0xFFF5C451), fontSize = 10.sp)
            }
        }
    }
}

fun shareMedia(context: android.content.Context, item: NativeMedia) {
    runCatching {
        val file = File(item.path)
        val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val mime = when {
            item.isVideo -> "video/*"
            item.isAudio -> "audio/*"
            else -> "image/*"
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享媒体"))
    }.onFailure {
        android.widget.Toast.makeText(context, "分享失败：" + it.message, android.widget.Toast.LENGTH_SHORT).show()
    }
}

fun shareFiles(context: android.content.Context, files: List<File>) {
    if (files.isEmpty()) return
    runCatching {
        val uris = ArrayList<Uri>()
        for (f in files) {
            uris.add(androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", f))
        }
        val intent = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享媒体"))
    }.onFailure {
        android.widget.Toast.makeText(context, "分享失败：" + it.message, android.widget.Toast.LENGTH_SHORT).show()
    }
}

// All calls run on the UI thread. Neighbor preparation never grants playback.
private object PlaybackFocus {
    private var current: ExoPlayer? = null
    fun activate(player: ExoPlayer) {
        if(current !== player) current?.pause()
        current = player
        player.play()
    }
    fun pause(player: ExoPlayer) {
        player.pause()
        if(current === player) current = null
    }
}

@Composable
private fun PlaybackLifecycle(player: ExoPlayer) {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(player, owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) PlaybackFocus.pause(player)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); PlaybackFocus.pause(player); player.release() }
    }
}

@Composable
fun AudioPlayer(item: NativeMedia, active: Boolean = true) {
    val context = LocalContext.current
    val player = remember(item.path) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(File(item.path))))
            prepare()
            playWhenReady = false
        }
    }
    var playing by remember { mutableStateOf(false) }
    PlaybackLifecycle(player)
    LaunchedEffect(active, player) {
        if (active) { PlaybackFocus.activate(player); playing = true } else { PlaybackFocus.pause(player); playing = false }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("♪", color = Color(0xFF4DA3FF), fontSize = 72.sp)
        Text(item.displayTitle, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
        TextButton(onClick = {
            if (player.isPlaying) { PlaybackFocus.pause(player); playing = false } else { PlaybackFocus.activate(player); playing = true }
        }) { Text(if (playing) "暂停" else "播放", color = Color(0xFF4DA3FF)) }
    }
}

@Composable
fun LocalImage(path: String, modifier: Modifier, scale: ContentScale = ContentScale.Fit) {
    val bitmap by produceState<Bitmap?>(null, path) {
        value = withContext(Dispatchers.IO) { runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 2560 || bounds.outHeight / sample > 2560) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull() }
    }
    bitmap?.let { Image(it.asImageBitmap(), null, modifier, contentScale = scale) }
        ?: Box(modifier, contentAlignment = Alignment.Center) { Text("无法读取图片", color = Color(0xFFFF6B6B)) }
}

@Composable
fun GalleryImage(gallery: List<String>, onPageChange: (Int) -> Unit = {}) {
    var page by remember(gallery) { mutableIntStateOf(0) }
    LaunchedEffect(page, gallery) { onPageChange(page) }
    var drag by remember { mutableFloatStateOf(0f) }
    Box(
        Modifier.fillMaxSize().pointerInput(gallery) {
            detectHorizontalDragGestures(
                onHorizontalDrag = { change, amount ->
                    drag += amount
                    change.consume()
                },
                onDragEnd = {
                    if (drag < -70f && page < gallery.lastIndex) page++
                    if (drag > 70f && page > 0) page--
                    drag = 0f
                },
                onDragCancel = { drag = 0f },
            )
        },
    ) {
        LocalImage(gallery[page.coerceIn(0, gallery.lastIndex)], Modifier.fillMaxSize(), ContentScale.Crop)
        Text(
            (page + 1).toString() + " / " + gallery.size,
            color = Color.White,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 110.dp),
        )
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun VideoView(item: NativeMedia, active: Boolean = true, onDoubleTap: () -> Unit = {}) {
    val context = LocalContext.current
    val player = remember(item.path) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(File(item.path))))
            repeatMode = ExoPlayer.REPEAT_MODE_ONE
            prepare()
            playWhenReady = false
        }
    }
    PlaybackLifecycle(player)
    LaunchedEffect(active, player) {
        if(active) PlaybackFocus.activate(player) else PlaybackFocus.pause(player)
    }
    var firstFrame by remember(player) { mutableStateOf(false) }
    DisposableEffect(player) {
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onRenderedFirstFrame() { firstFrame = true }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    var playing by remember(player) { mutableStateOf(false) }
    var position by remember(player) { mutableLongStateOf(0L) }
    var duration by remember(player) { mutableLongStateOf(0L) }
    var seeking by remember(player) { mutableStateOf(false) }
    var seekPosition by remember(player) { mutableFloatStateOf(0f) }
    val doubleTap by rememberUpdatedState(onDoubleTap)
    LaunchedEffect(player) {
        while (true) {
            playing = player.isPlaying
            position = player.currentPosition.coerceAtLeast(0L)
            duration = player.duration.coerceAtLeast(0L)
            kotlinx.coroutines.delay(200)
        }
    }
    var revealVideo by remember(player) { mutableStateOf(false) }
    LaunchedEffect(active, firstFrame, playing) {
        if(!active) revealVideo = false
        else if(firstFrame && playing && !revealVideo) {
            // Media3 can report first frame before TextureView has composited
            // it. Keep the poster through that handoff, including preloaded pages.
            withFrameNanos { }
            withFrameNanos { }
            kotlinx.coroutines.delay(100)
            revealVideo = true
        }
    }
    Box(Modifier.fillMaxSize()) {
        AndroidView(
            factory = { ctx -> (android.view.LayoutInflater.from(ctx)
                .inflate(R.layout.playback_video_view, null, false) as PlayerView).apply {
                this.player = player
            } },
            update = { view -> view.player = player; view.useController = false },
            modifier = Modifier.fillMaxSize(),
        )
        // Cover the new texture until its first decoded frame is available.
        // The same thumbnail is used while dragging, so there is no black gap.
        if(!revealVideo) Thumb(item.path, true, Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().pointerInput(player, active) {
            detectTapGestures(
                onTap = { if(active) { if(player.playWhenReady) PlaybackFocus.pause(player) else PlaybackFocus.activate(player) } },
                onDoubleTap = { doubleTap() },
            )
        })
        if(active && revealVideo && !playing) Text("▶", color = Color.White.copy(alpha = 0.7f), fontSize = 54.sp,
            modifier = Modifier.align(Alignment.Center))
        if(active) Slider(
            value = if(seeking) seekPosition else if(duration > 0) position.toFloat() / duration else 0f,
            onValueChange = { seeking = true; seekPosition = it },
            onValueChangeFinished = { player.seekTo((duration * seekPosition).toLong()); seeking = false },
            enabled = duration > 0L,
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.25f)),
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(24.dp).padding(horizontal = 8.dp),
        )
    }
}

@Composable
private fun SettingsCard(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF121216)),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            subtitle?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, color = Color(0xFF8C94A3), fontSize = 11.sp, lineHeight = 16.sp)
            }
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = Color(0xFF24242C))
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun ModeButton(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    if (selected) {
        Button(onClick = onClick, modifier = modifier.height(44.dp), contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text(label, fontSize = 12.sp, maxLines = 1)
        }
    } else {
        OutlinedButton(onClick = onClick, modifier = modifier.height(44.dp), contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text(label, fontSize = 12.sp, maxLines = 1)
        }
    }
}

@Composable
fun SettingsScreen(repo: NativeRepository, cookies: CookieStore, count: Int, onChanged: () -> Unit) {
    val activity = LocalContext.current as Activity
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var cookieCount by remember { mutableIntStateOf(cookies.count()) }
    val syncStore = remember { SyncConfigStore() }
    var syncFolders by remember { mutableStateOf(syncStore.load()) }
    var editingFolder by remember { mutableStateOf<SyncConfig?>(null) }
    val groupStore = remember { GroupRuleStore() }
    var groupRules by remember { mutableStateOf(groupStore.load()) }
    var editingGroupRule by remember { mutableStateOf<GroupRule?>(null) }
    val postStore = remember { PostRuleStore() }
    var postRules by remember { mutableStateOf(postStore.load()) }
    var editingPostRule by remember { mutableStateOf<PostRule?>(null) }
    var queueLimit by remember { mutableStateOf(CaptureQueue(activity).limit().toString()) }
    var storageStats by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var statsVersion by remember { mutableIntStateOf(0) }
    LaunchedEffect(statsVersion) {
        try {
            storageStats = withContext(Dispatchers.IO) { repo.autoFileCount() to repo.localFileCount() }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) {
            NativeDiag.failure(activity, "storage.stats.failed", e)
            message = "文件统计失败：" + e.message
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { cookies.importUri(uri) } }
                    .onSuccess { cookieCount = it; message = "Cookie 已导入" }
                    .onFailure { message = "导入失败：" + it.message }
            }
        }
    }
    val dbPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { DatabaseBackup.import(activity, uri) } }
                    .onSuccess { message = "数据库已合并"; onChanged() }
                    .onFailure { message = "数据库导入失败：" + it.message }
            }
        }
    }
    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                message = "正在导入备份…"
                runCatching { withContext(Dispatchers.IO) { BackupZip.import(activity, repo, uri) } }
                    .onSuccess { message = "已恢复 " + it + " 个媒体"; onChanged() }
                    .onFailure { message = "备份导入失败：" + it.message }
            }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 18.dp),
    ) {
        Text("设置", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))

        SettingsCard("存储位置", "媒体统一存放在 .media/；B/G、R/C 和 V/P/A 由数据库管理。") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ModeButton("App 私有", repo.storageMode() != "shared", modifier = Modifier.weight(1f)) {
                    runCatching { repo.setStorageMode("private") }
                        .onSuccess { message = "数据库已切到 App 私有"; onChanged() }
                        .onFailure { message = "切换失败：" + it.message }
                }
                ModeButton("共享 Download", repo.storageMode() == "shared", modifier = Modifier.weight(1f)) {
                    runCatching { repo.setStorageMode("shared") }
                        .onSuccess { message = "数据库已切到 Download/xgrab"; onChanged() }
                        .onFailure { message = "切换失败：" + it.message }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                if (repo.storageMode() == "shared") "当前：Download/xgrab" else "当前：App 私有目录",
                color = Color(0xFF9AA3B2), fontSize = 11.sp,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                storageStats?.let { "自动导入 " + it.first + " 文件 · 本地媒体 " + it.second + " 文件" } ?: "正在统计文件数量…",
                color = Color(0xFF6E7684), fontSize = 10.sp,
            )
            Spacer(Modifier.height(10.dp))
            Text("整合将移动旧 .auto_include/X 和 .media 子目录中的媒体，保留收藏、分类与图集；其他导入目录保持原位。", color = Color(0xFF9AA3B2), fontSize = 11.sp)
            OutlinedButton(
                onClick = {
                    scope.launch {
                        message = "正在整合媒体，请等待完成…"
                        runCatching { withContext(Dispatchers.IO) { repo.consolidateManagedMedia() } }
                            .onSuccess { message = "已整合 " + it + " 个文件到 .media/"; statsVersion++; onChanged() }
                            .onFailure { message = "整合未完成：" + it.message + "；重新点击可继续" }
                    }
                },
                modifier = Modifier.fillMaxWidth().height(44.dp),
            ) { Text("整合媒体到 .media") }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            message = "正在迁移本地媒体…"
                            runCatching { withContext(Dispatchers.IO) { repo.migrateLocalMedia() } }
                                .onSuccess { message = "已迁移 " + it + " 个本地媒体"; statsVersion++; onChanged() }
                                .onFailure { message = "媒体迁移失败：" + it.message }
                        }
                    },
                    modifier = Modifier.weight(1f).height(44.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp),
                ) { Text("迁移本地媒体", fontSize = 11.sp, maxLines = 1) }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            message = "正在迁移自动导入…"
                            runCatching { withContext(Dispatchers.IO) { repo.migrateAutoInclude() } }
                                .onSuccess { message = "已迁移 " + it + " 个自动导入文件"; statsVersion++; onChanged() }
                                .onFailure { message = "自动导入迁移失败：" + it.message }
                        }
                    },
                    modifier = Modifier.weight(1f).height(44.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp),
                ) { Text("迁移自动导入", fontSize = 11.sp, maxLines = 1) }
            }
        }

        Spacer(Modifier.height(12.dp))
        SettingsCard("本地数据库", "SQLite 媒体目录与扫描、导入导出。") {
            Text(
                repo.dbFile().absolutePath,
                color = Color(0xFF8C94A3), fontSize = 10.sp, lineHeight = 14.sp, maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Text("媒体 " + count + " 项", color = Color.White, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = {
                    scope.launch {
                        message = "正在扫描…"
                        runCatching { withContext(Dispatchers.IO) { repo.scanAutoInclude(); repo.loadMedia().size } }
                            .onSuccess { message = "扫描完成：" + it + " 项"; onChanged() }
                            .onFailure { message = "扫描失败：" + it.message }
                    }
                },
                modifier = Modifier.fillMaxWidth().height(44.dp),
            ) { Text("扫描自动导入") }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { DatabaseBackup.export(activity) } }
                                .onSuccess { message = "已导出：" + it.name }
                                .onFailure { message = "导出失败：" + it.message }
                        }
                    },
                    modifier = Modifier.weight(1f).height(42.dp),
                ) { Text("导出数据库", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { dbPicker.launch(arrayOf("*/*")) },
                    modifier = Modifier.weight(1f).height(42.dp),
                ) { Text("导入合并", fontSize = 11.sp) }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = queueLimit,
                    onValueChange = { queueLimit = it.filter(Char::isDigit).take(5) },
                    label = { Text("队列上限") },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                )
                Button(
                    onClick = {
                        CaptureQueue(activity).setLimit(queueLimit.toIntOrNull() ?: 0)
                        message = "队列上限已保存"
                    },
                    modifier = Modifier.height(52.dp),
                ) { Text("保存") }
            }
        }

        Spacer(Modifier.height(12.dp))
        SettingsCard("自动导入配置", "按目录扫描 Pixiv、EhViewer、Shaft 等媒体。") {
            if (syncFolders.isEmpty()) Text("未配置目录", color = Color(0xFF8C94A3), fontSize = 12.sp)
            syncFolders.forEach { folder ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(folder.name, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(folder.path, color = Color(0xFF7F8794), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { editingFolder = folder }) { Text("编辑", fontSize = 11.sp) }
                    TextButton(onClick = { syncFolders = syncStore.toggle(folder.id) }) {
                        Text(if (folder.enabled) "停用" else "启用", fontSize = 11.sp)
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { syncFolders = syncStore.addPreset("preset-pixiv") },
                    modifier = Modifier.weight(1f).height(40.dp), contentPadding = PaddingValues(horizontal = 2.dp),
                ) { Text("+ Pixiv", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { syncFolders = syncStore.addPreset("preset-ehviewer") },
                    modifier = Modifier.weight(1f).height(40.dp), contentPadding = PaddingValues(horizontal = 2.dp),
                ) { Text("+ EhViewer", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { syncFolders = syncStore.addPreset("preset-shaft") },
                    modifier = Modifier.weight(1f).height(40.dp), contentPadding = PaddingValues(horizontal = 2.dp),
                ) { Text("+ Shaft", fontSize = 11.sp) }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = {
                    editingFolder = SyncConfig(
                        id = "custom-" + System.currentTimeMillis(),
                        name = "",
                        path = "",
                        enabled = true,
                        recursive = true,
                        rule = "",
                        groupMode = "file",
                        suffixPattern = """_p\d+$""",
                        postUrlTemplate = "",
                    )
                },
                modifier = Modifier.fillMaxWidth().height(40.dp),
            ) { Text("+ 自定义导入目录", fontSize = 11.sp) }
        }

        Spacer(Modifier.height(12.dp))
        SettingsCard("媒体分析", "作品集分组与原帖解析规则；自动导入只负责目录。") {
            Text("作品集分组规则", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            groupRules.forEach { rule ->
                Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(rule.name, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            (if (rule.scope.isBlank()) "全部路径" else rule.scope) + " · " + when (rule.mode) {
                                "folder" -> "文件夹"
                                "regex" -> "正则"
                                else -> "后缀"
                            } + if (rule.pattern.isBlank()) "" else " · " + rule.pattern,
                            color = Color(0xFF7F8794), fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = { editingGroupRule = rule }) { Text("编辑", fontSize = 11.sp) }
                    TextButton(onClick = { groupRules = groupStore.toggle(rule.id) }) { Text(if (rule.enabled) "停用" else "启用", fontSize = 11.sp) }
                    TextButton(onClick = { groupRules = groupStore.remove(rule.id) }) { Text("删", fontSize = 11.sp, color = Color(0xFFFF7B7B)) }
                }
            }
            OutlinedButton(
                onClick = { editingGroupRule = GroupRule("custom-group-" + System.currentTimeMillis(), "", "", true, "suffix", """_p\d+$""") },
                modifier = Modifier.fillMaxWidth().height(40.dp),
            ) { Text("+ 添加分组规则", fontSize = 11.sp) }
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = Color(0xFF24242C))
            Spacer(Modifier.height(10.dp))
            Text("原帖解析规则", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            postRules.forEach { rule ->
                Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(rule.name, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            (if (rule.scope.isBlank()) "全部路径" else rule.scope) + " · " + rule.pattern + " → " + rule.template,
                            color = Color(0xFF7F8794), fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = { editingPostRule = rule }) { Text("编辑", fontSize = 11.sp) }
                    TextButton(onClick = { postRules = postStore.toggle(rule.id) }) { Text(if (rule.enabled) "停用" else "启用", fontSize = 11.sp) }
                    TextButton(onClick = { postRules = postStore.remove(rule.id) }) { Text("删", fontSize = 11.sp, color = Color(0xFFFF7B7B)) }
                }
            }
            OutlinedButton(
                onClick = { editingPostRule = PostRule("custom-post-" + System.currentTimeMillis(), "", "", true, "", "") },
                modifier = Modifier.fillMaxWidth().height(40.dp),
            ) { Text("+ 添加原帖规则", fontSize = 11.sp) }
        }

        Spacer(Modifier.height(12.dp))
        SettingsCard("媒体备份 ZIP", "包含数据库、manifest 与媒体文件；导入时只增不覆盖。") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            message = "正在导出 ZIP…"
                            runCatching { withContext(Dispatchers.IO) { BackupZip.export(activity, repo) } }
                                .onSuccess { message = "已导出：" + it.name + "（" + (it.length() / 1024 / 1024) + " MB）" }
                                .onFailure {
                                    android.util.Log.e("xgrab-backup", "export failed", it)
                                    message = "导出失败：" + it.message
                                }
                        }
                    },
                    modifier = Modifier.weight(1f).height(42.dp), contentPadding = PaddingValues(horizontal = 2.dp),
                ) { Text("导出 ZIP", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { zipPicker.launch(arrayOf("application/zip", "*/*")) },
                    modifier = Modifier.weight(1f).height(42.dp), contentPadding = PaddingValues(horizontal = 2.dp),
                ) { Text("导入 ZIP", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = {
                        val latest = BackupZip.latest()
                        if (latest == null) {
                            message = "没有找到 xgrab-backup-*.zip"
                        } else {
                            scope.launch {
                                message = "正在导入最近备份…"
                                runCatching { withContext(Dispatchers.IO) { BackupZip.import(activity, repo, Uri.fromFile(latest)) } }
                                    .onSuccess {
                                        message = "已从 " + latest.name + " 恢复 " + it + " 个媒体"
                                        android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show()
                                        onChanged()
                                    }
                                    .onFailure { message = "备份导入失败：" + it.message }
                            }
                        }
                    },
                    modifier = Modifier.weight(1f).height(42.dp), contentPadding = PaddingValues(horizontal = 2.dp),
                ) { Text("最近 ZIP", fontSize = 11.sp) }
            }
        }

        Spacer(Modifier.height(12.dp))
        SettingsCard("X 登录 Cookie", "用于解析推文与下载媒体。") {
            Text(
                if (cookieCount > 0) "已导入 " + cookieCount + " 条" else "未导入",
                color = if (cookieCount > 0) Color(0xFF9AA3B2) else Color(0xFFF5C451),
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { picker.launch(arrayOf("text/plain", "text/*", "*/*")) },
                    modifier = Modifier.weight(1f).height(44.dp),
                ) { Text("导入 cookies.txt", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { cookies.clear(); cookieCount = 0; message = "已清除 Cookie" },
                    modifier = Modifier.weight(0.65f).height(44.dp),
                ) { Text("清除", fontSize = 12.sp) }
            }
        }

        message?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = Color(0xFFB9C1CD), fontSize = 12.sp, lineHeight = 17.sp)
        }
        Spacer(Modifier.height(16.dp))
        HorizontalDivider(color = Color(0xFF24242C))
        TextButton(onClick = {
            runCatching {
                val exported = NativeDiag.export(activity)
                NativeDiag.share(activity, exported)
            }.onFailure { message = "诊断日志导出失败：" + it.message }
        }) { Text("导出诊断日志", fontSize = 12.sp) }
        Text("原生重构版 · 媒体库 / 播放", color = Color(0xFF5F6672), fontSize = 11.sp)
        Spacer(Modifier.height(8.dp))
    }

    editingFolder?.let { folder ->
        var name by remember(folder.id) { mutableStateOf(folder.name) }
        var path by remember(folder.id) { mutableStateOf(folder.path) }
        var rule by remember(folder.id) { mutableStateOf(folder.rule) }
        var groupMode by remember(folder.id) { mutableStateOf(folder.groupMode) }
        var suffix by remember(folder.id) { mutableStateOf(folder.suffixPattern) }
        var postUrl by remember(folder.id) { mutableStateOf(folder.postUrlTemplate) }
        AlertDialog(
            onDismissRequest = { editingFolder = null },
            confirmButton = {
                TextButton(enabled = name.isNotBlank() && path.isNotBlank(), onClick = {
                    val target = File(path.trim())
                    if (!target.isDirectory) target.mkdirs()
                    syncFolders = syncStore.update(folder.copy(name = name.trim(), path = path.trim(), rule = rule, groupMode = groupMode, suffixPattern = suffix, postUrlTemplate = postUrl))
                    editingFolder = null
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editingFolder = null }) { Text("取消") } },
            title = { Text(if (folder.id.startsWith("custom-")) "新建自定义导入" else "编辑自动导入") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = path, onValueChange = { path = it }, label = { Text("目录绝对路径") }, singleLine = true, modifier = Modifier.fillMaxWidth(), placeholder = { Text("/storage/emulated/0/Download/...") })
                    Text("作品集分组请在下方“作品集分组规则”中配置。", color = Color(0xFF7F8794), fontSize = 10.sp)
                }
            },
        )
    }

    editingGroupRule?.let { rule ->
        var ruleName by remember(rule.id) { mutableStateOf(rule.name) }
        var scope by remember(rule.id) { mutableStateOf(rule.scope) }
        var mode by remember(rule.id) { mutableStateOf(rule.mode) }
        var pattern by remember(rule.id) { mutableStateOf(rule.pattern) }
        var enabled by remember(rule.id) { mutableStateOf(rule.enabled) }
        AlertDialog(
            onDismissRequest = { editingGroupRule = null },
            title = { Text(if (rule.id.startsWith("custom-group-")) "新建分组规则" else "编辑分组规则") },
            confirmButton = {
                TextButton(enabled = ruleName.isNotBlank(), onClick = {
                    groupRules = groupStore.update(rule.copy(name = ruleName.trim(), scope = scope.trim(), mode = mode, pattern = pattern, enabled = enabled))
                    editingGroupRule = null
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editingGroupRule = null }) { Text("取消") } },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = ruleName, onValueChange = { ruleName = it }, label = { Text("规则名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = scope, onValueChange = { scope = it }, label = { Text("路径范围（包含，空=全部）") }, singleLine = true, modifier = Modifier.fillMaxWidth(), placeholder = { Text(".auto_include/X") })
                    Text("分组方式", color = Color(0xFF9AA3B2), fontSize = 11.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("suffix" to "多页后缀", "folder" to "文件夹", "regex" to "正则捕获").forEach { (v, l) ->
                            FilterChip(selected = mode == v, onClick = { mode = v }, label = { Text(l, fontSize = 11.sp) })
                        }
                    }
                    OutlinedTextField(value = pattern, onValueChange = { pattern = it }, label = { Text("匹配正则") }, maxLines = 3, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("启用", color = Color(0xFFB9C1CD), fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                    }
                    Text("后缀模式：移除匹配后缀作为作品键；文件夹模式：文件夹名为作品键；正则模式：捕获组 work 或第一组作为作品键。", color = Color(0xFF7F8794), fontSize = 10.sp, lineHeight = 14.sp)
                }
            },
        )
    }

    editingPostRule?.let { rule ->
        var ruleName by remember(rule.id) { mutableStateOf(rule.name) }
        var scope by remember(rule.id) { mutableStateOf(rule.scope) }
        var pattern by remember(rule.id) { mutableStateOf(rule.pattern) }
        var template by remember(rule.id) { mutableStateOf(rule.template) }
        var enabled by remember(rule.id) { mutableStateOf(rule.enabled) }
        AlertDialog(
            onDismissRequest = { editingPostRule = null },
            title = { Text(if (rule.id.startsWith("custom-post-")) "新建原帖解析规则" else "编辑原帖解析规则") },
            confirmButton = {
                TextButton(enabled = ruleName.isNotBlank() && template.isNotBlank(), onClick = {
                    postRules = postStore.update(rule.copy(name = ruleName.trim(), scope = scope.trim(), pattern = pattern, template = template.trim(), enabled = enabled))
                    editingPostRule = null
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editingPostRule = null }) { Text("取消") } },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = ruleName, onValueChange = { ruleName = it }, label = { Text("规则名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = scope, onValueChange = { scope = it }, label = { Text("路径范围（包含，空=全部）") }, singleLine = true, modifier = Modifier.fillMaxWidth(), placeholder = { Text(".auto_include/X") })
                    OutlinedTextField(value = pattern, onValueChange = { pattern = it }, label = { Text("匹配正则（捕获 post_id）") }, maxLines = 3, modifier = Modifier.fillMaxWidth(), placeholder = { Text("""^(\\d{6,})""") })
                    OutlinedTextField(value = template, onValueChange = { template = it }, label = { Text("原帖 URL 模板") }, singleLine = true, modifier = Modifier.fillMaxWidth(), placeholder = { Text("https://x.com/i/status/{post_id}") })
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("启用", color = Color(0xFFB9C1CD), fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                    }
                    Text("正则会先匹配文件夹名，再匹配文件名；捕获组 post_id 或第一组会替换模板中的 {post_id}。", color = Color(0xFF7F8794), fontSize = 10.sp, lineHeight = 14.sp)
                }
            },
        )
    }
}
