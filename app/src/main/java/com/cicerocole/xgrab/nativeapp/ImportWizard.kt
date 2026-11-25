package com.cicerocole.xgrab.nativeapp

import android.os.Environment
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private val wizardMuted = Color(0xFF9AA3B2)
private val fieldLabels = mapOf("author_name" to "作者昵称", "author_id" to "作者账号", "post_id" to "帖子ID", "post_url" to "原帖", "text" to "标题/正文", "media_index" to "页码")

@Composable
internal fun ImportWizard(initial: SyncConfig, managedDirectory: File, onDismiss: () -> Unit, onSave: (SyncConfig) -> Unit) {
    var config by remember(initial.id) { mutableStateOf(initial) }
    var step by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf("") }
    var picker by remember { mutableStateOf<String?>(null) }
    var previews by remember { mutableStateOf<List<ImportPreview>>(emptyList()) }
    var selected by remember { mutableStateOf<ImportPreview?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var validated by remember { mutableStateOf<SyncConfig?>(null) }
    fun activate(value: SyncConfig): SyncConfig = value.copy(wizardVersion = 1)
    val templateError = config.mediaTemplates.values.firstOrNull { it.enabled && ImportTemplates.validationError(it.text) != null }?.let { ImportTemplates.validationError(it.text) }
        ?: config.folderTemplate.takeIf { it.isNotBlank() }?.let { ImportTemplates.validationError(it) }
    LaunchedEffect(revision) {
        if (revision > 0) {
            busy = true
            val snapshot = config
            runCatching { withContext(Dispatchers.IO) { ImportAnalysis.preview(snapshot) } }
                .onSuccess { previews = it; selected = it.firstOrNull(); validated = snapshot; notice = "预览 ${it.size} 个媒体（最多60个）：${it.count { p -> p.matched }} 个匹配，${it.count { p -> !p.matched }} 个待确认" }
                .onFailure { notice = it.message ?: "预览失败"; validated = null }
            busy = false
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(), color = Color(0xFF101116)) {
            Column(Modifier.fillMaxSize().imePadding().padding(16.dp)) {
                Text("自动导入配置向导", color = Color.White, fontSize = 21.sp)
                Text("${step + 1}/3 · " + listOf("目录与来源", "样例与解析", "预览与保存")[step], color = wizardMuted, modifier = Modifier.padding(vertical = 8.dp))
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (step) {
                        0 -> {
                            OutlinedTextField(config.name, { config = config.copy(name = it) }, label = { Text("配置名称") }, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(config.path, { config = config.copy(path = it) }, label = { Text("导入目录") }, modifier = Modifier.fillMaxWidth())
                            OutlinedButton(onClick = { picker = "root" }) { Text("选择文件夹") }
                            Text("来源应用", color = Color.White)
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                listOf("x" to "X", "shaft" to "Shaft / Pixiv", "ehviewer" to "EhViewer", "generic" to "通用目录").forEach { (source, label) ->
                                    FilterChip(selected = config.sourceApp == source, onClick = { config = config.copy(sourceApp = source) }, label = { Text(label) }, modifier = Modifier.padding(end = 6.dp))
                                }
                            }
                            if (config.sourceApp == "auto") Text("旧配置继续使用自动识别；也可以选择明确来源。", color = wizardMuted)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("包含子文件夹", color = Color.White, modifier = Modifier.weight(1f))
                                Switch(config.recursive, { config = config.copy(recursive = it) })
                            }
                            Text("外部媒体保持原位置，.media/ 仅用于 GrabX 下载。保存配置不会移动文件。", color = wizardMuted, fontSize = 12.sp)
                        }
                        1 -> {
                            if (config.sourceApp !in listOf("generic", "auto")) {
                                OutlinedTextField(config.sampleLink, { config = config.copy(sampleLink = it) }, label = { Text("样例原帖 / 作品链接") }, modifier = Modifier.fillMaxWidth())
                                OutlinedTextField(config.samplePath, { config = config.copy(samplePath = it) }, label = { Text("对应文件 / 作品文件夹") }, modifier = Modifier.fillMaxWidth())
                                OutlinedButton(onClick = { picker = "sample" }) { Text("选择样例文件或文件夹") }
                                Button(onClick = {
                                    runCatching {
                                        val root = File(config.path).canonicalFile
                                        val sample = File(config.samplePath).canonicalFile
                                        require(sample == root || sample.path.startsWith(root.path + "/")) { "样例必须位于导入目录内" }
                                        ImportTemplates.suggest(config, sample, config.sampleLink)
                                    }.onSuccess { config = it.config; notice = it.notice; revision++ }.onFailure { notice = it.message ?: "分析失败" }
                                }) { Text("从样例分析格式") }
                                Text("分析在本地完成；链接用于核对作品 ID，不自动登录或抓取网页正文。", color = wizardMuted, fontSize = 11.sp)
                            }
                            if (config.wizardVersion == 0) {
                                Text("此配置正在使用旧规则，可直接预览并保留。启用模板后切换为新解析方式。", color = wizardMuted, fontSize = 12.sp)
                                OutlinedButton(onClick = { config = activate(config); notice = "已切换模板模式；请启用所需媒体类型并填写模板" }) { Text("改用字段模板") }
                            }
                            listOf("P" to "图片", "V" to "视频", "A" to "音频").forEach { (kind, label) ->
                                val template = config.mediaTemplates[kind] ?: MediaTemplate()
                                Column(Modifier.fillMaxWidth().background(Color(0xFF191B23)).padding(10.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("$label 文件名模板", color = Color.White, modifier = Modifier.weight(1f))
                                        Switch(template.enabled, { enabled -> config = activate(config.copy(mediaTemplates = config.mediaTemplates + (kind to template.copy(enabled = enabled)))) })
                                    }
                                    if (template.enabled) FieldTemplateEditor(template.text, { value -> config = activate(config.copy(mediaTemplates = config.mediaTemplates + (kind to template.copy(text = value)))) })
                                    else Text("不使用此类型的文件名模板；仍可原地导入。", color = wizardMuted, fontSize = 11.sp)
                                }
                            }
                            Text("目录模板（可选）", color = Color.White)
                            FieldTemplateEditor(config.folderTemplate, { config = activate(config.copy(folderTemplate = it)) })
                            Text("例如 {帖子ID}-{标题}；可选片段使用 [ ]，例如 [_p{页码}]。", color = wizardMuted, fontSize = 11.sp)
                            OutlinedTextField(config.postUrlTemplate, { config = config.copy(postUrlTemplate = it) }, label = { Text("原帖链接格式，例如 https://x.com/i/status/{post_id}") }, modifier = Modifier.fillMaxWidth())
                            Text("作品组织方式", color = Color.White)
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                listOf("file" to "单文件", "suffix" to "多P", "folder" to "文件夹", "rules" to "已有规则").forEach { (mode, label) ->
                                    FilterChip(config.groupMode == mode, { config = config.copy(groupMode = mode) }, label = { Text(label) }, modifier = Modifier.padding(end = 6.dp))
                                }
                            }
                            if (config.groupMode == "suffix") OutlinedTextField(config.suffixPattern, { config = config.copy(suffixPattern = it) }, label = { Text("多P后缀（没有帖子 ID 时使用）") }, modifier = Modifier.fillMaxWidth())
                            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起高级规则" else "高级规则（兼容旧正则）") }
                            if (advanced) {
                                OutlinedTextField(config.rule, { config = config.copy(rule = it) }, label = { Text("旧文件名解析正则") }, modifier = Modifier.fillMaxWidth())
                                Text("旧正则仅在兼容模式下生效。", color = wizardMuted, fontSize = 11.sp)
                            }
                        }
                        2 -> {
                            Text("资源树 · 点击目录配置，点击文件查看信息", color = Color.White)
                            OutlinedButton(enabled = !busy && templateError == null, onClick = { revision++ }) { Text(if (busy) "正在分析…" else "刷新解析预览") }
                            if (validated != config) Text("配置已更改，请刷新预览后保存。", color = Color(0xFFF5C451), fontSize = 12.sp)
                            ResourceTree(config, previews, onFile = { selected = it }, onFolder = { file -> config = config.copy(samplePath = file.path); step = 1; notice = "已选择目录节点，可修改目录模板和作品组织方式" })
                            selected?.let { item ->
                                HorizontalDivider()
                                Text(item.file.name, color = Color.White)
                                Text(item.notice, color = if (item.matched) Color(0xFF8FD8AE) else Color(0xFFF5C451), fontSize = 12.sp)
                                item.fields.forEach { (key, value) -> Text("${fieldLabels[key] ?: key}：$value  [${item.sources[key] ?: "已有资料"}]", color = wizardMuted, fontSize = 12.sp) }
                                TextButton(onClick = { config = config.copy(samplePath = item.file.path); step = 1 }) { Text("配置此文件的解析格式") }
                            }
                            Text("只预览，尚未修改媒体库。保存后按新配置扫描；已有非空资料不会被覆盖。", color = wizardMuted, fontSize = 12.sp)
                        }
                    }
                    if (templateError != null) Text(templateError, color = Color(0xFFFF8B8B))
                    if (notice.isNotBlank()) Text(notice, color = wizardMuted, fontSize = 12.sp)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onDismiss) { Text("取消") }
                    if (step > 0) TextButton(onClick = { step-- }) { Text("上一步") }
                    Spacer(Modifier.weight(1f))
                    if (step < 2) Button(onClick = {
                        val root = File(config.path)
                        val valid = runCatching {
                            require(root.isDirectory) { "请选择存在的目录" }
                            require(root.canonicalFile != managedDirectory.canonicalFile && !root.canonicalPath.startsWith(managedDirectory.canonicalPath + "/")) { ".media 是下载目录，请选择外部目录" }
                        }
                        if (valid.isFailure) notice = valid.exceptionOrNull()?.message.orEmpty()
                        else { step++; notice = ""; if (step == 2) revision++ }
                    }) { Text("下一步") }
                    else Button(enabled = !busy && validated == config && config.name.isNotBlank() && templateError == null, onClick = { onSave(config) }) { Text("保存配置") }
                }
            }
        }
    }
    picker?.let { purpose ->
        LocalImportPicker(File(if (purpose == "root") config.path.ifBlank { Environment.getExternalStorageDirectory().path } else config.samplePath.ifBlank { config.path }), purpose == "sample",
            onDismiss = { picker = null }, onPick = { file ->
                config = if (purpose == "root") config.copy(path = file.path, name = config.name.ifBlank { file.name }) else config.copy(samplePath = file.path)
                picker = null
            })
    }
}

@Composable
private fun FieldTemplateEditor(text: String, onChange: (String) -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(text)) }
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(text) { if (text != value.text) value = TextFieldValue(text, TextRange(text.length)) }
    val visual = remember { VisualTransformation { input ->
        val styled = buildAnnotatedString {
            append(input)
            ImportTemplates.token.findAll(input.text).forEach { match -> addStyle(SpanStyle(color = Color(0xFF9DD5FF), background = Color(0xFF263A51)), match.range.first, match.range.last + 1) }
        }
        TransformedText(styled, OffsetMapping.Identity)
    } }
    OutlinedTextField(value, { next ->
        // Keep field blocks atomic: typing/deleting inside a token removes the whole field.
        var updated = next
        if (next.text != value.text) {
            val old = value.text
            val start = old.zip(next.text).takeWhile { it.first == it.second }.size
            val suffix = old.drop(start).reversed().zip(next.text.drop(start).reversed()).takeWhile { it.first == it.second }.size
            val end = old.length - suffix
            val touched = ImportTemplates.token.findAll(old).firstOrNull { m -> start > m.range.first && start <= m.range.last || end > m.range.first && end <= m.range.last }
            if (touched != null) {
                val newPart = next.text.substring(start.coerceAtMost(next.text.length), (next.text.length - suffix).coerceAtLeast(start).coerceAtMost(next.text.length))
                val from = minOf(start, touched.range.first); val to = maxOf(end, touched.range.last + 1)
                val result = old.substring(0, from) + newPart + old.substring(to)
                updated = TextFieldValue(result, TextRange(from + newPart.length))
            }
        }
        value = updated; onChange(updated.text)
    }, modifier = Modifier.fillMaxWidth(), placeholder = { Text("{作者昵称}_@{作者账号}_{帖子ID}[_p{页码}].{扩展名}", fontSize = 12.sp) }, visualTransformation = visual, textStyle = TextStyle(color = Color.White, fontSize = 14.sp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box {
            TextButton(onClick = { menu = true }) { Text("＋ 插入字段") }
            DropdownMenu(menu, { menu = false }) {
                ImportTemplates.fields.forEach { field -> DropdownMenuItem(text = { Text(field.label) }, onClick = {
                    val token = "{${field.label}}"
                    val selected = value.selection
                    val insertAt = ImportTemplates.token.findAll(value.text).firstOrNull { selected.start > it.range.first && selected.start <= it.range.last }?.range?.last?.plus(1) ?: selected.min
                    val end = if (insertAt != selected.min) insertAt else selected.max
                    val result = value.text.replaceRange(insertAt, end, token)
                    value = TextFieldValue(result, TextRange(insertAt + token.length)); onChange(result); menu = false
                }) }
            }
        }
        TextButton(onClick = {
            val start = value.selection.min; val end = value.selection.max
            val result = value.text.substring(0, start) + "[" + value.text.substring(start, end) + "]" + value.text.substring(end)
            value = TextFieldValue(result, TextRange(start + 1, end + 1)); onChange(result)
        }) { Text("可选片段 [ ]") }
    }
    if (text.isNotBlank()) ImportTemplates.validationError(text)?.let { Text(it, color = Color(0xFFFF8B8B), fontSize = 11.sp) }
}

@Composable
private fun ResourceTree(config: SyncConfig, previews: List<ImportPreview>, onFile: (ImportPreview) -> Unit, onFolder: (File) -> Unit) {
    var collapsed by remember { mutableStateOf(setOf<String>()) }
    val root = File(config.path)
    val all = remember(root.path, previews) { buildMap<String, File> {
        put(root.path, root)
        previews.forEach { preview ->
            put(preview.file.path, preview.file)
            var parent = preview.file.parentFile
            while (parent != null && parent.path.startsWith(root.path + "/")) { put(parent.path, parent); parent = parent.parentFile }
        }
    } }
    fun visible(file: File): Boolean = collapsed.none { file.path.startsWith(it + "/") }
    all.values.sortedBy { it.path }.filter(::visible).forEach { file ->
        val isFile = previews.firstOrNull { it.file.path == file.path }
        val depth = if (file == root) 0 else file.relativeTo(root).path.count { it == '/' } + 1
        Row(Modifier.fillMaxWidth().padding(start = (depth * 12).dp).clickable { if (isFile != null) onFile(isFile) else onFolder(file) }, verticalAlignment = Alignment.CenterVertically) {
            if (isFile == null) TextButton(onClick = { collapsed = if (file.path in collapsed) collapsed - file.path else collapsed + file.path }, contentPadding = PaddingValues(2.dp), modifier = Modifier.width(32.dp)) { Text(if (file.path in collapsed) "▸" else "▾") }
            else Text(if (isFile.matched) "✓ " else "! ", color = if (isFile.matched) Color(0xFF8FD8AE) else Color(0xFFF5C451))
            Text(file.name, color = Color.White, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp).weight(1f))
        }
    }
    if (previews.isEmpty()) Text("目录内暂无可识别媒体", color = wizardMuted)
}

@Composable
private fun LocalImportPicker(start: File, allowFiles: Boolean, onDismiss: () -> Unit, onPick: (File) -> Unit) {
    var directory by remember { mutableStateOf(if (start.isDirectory) start else start.parentFile?.takeIf { it.isDirectory } ?: Environment.getExternalStorageDirectory()) }
    var entries by remember { mutableStateOf<List<File>>(emptyList()) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(directory) {
        runCatching { withContext(Dispatchers.IO) { directory.listFiles()?.filter { !it.name.startsWith(".") || it.isDirectory }?.filter { it.isDirectory || allowFiles && mediaExt(it.name) in importExtensions }?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name }) ?: error("目录不可读取") } }
            .onSuccess { entries = it; error = "" }.onFailure { entries = emptyList(); error = it.message.orEmpty() }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (allowFiles) "选择样例文件 / 文件夹" else "选择导入文件夹") },
        confirmButton = { TextButton(onClick = { onPick(directory) }) { Text("选择此文件夹") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        text = {
            Column {
                Text(directory.path, fontSize = 11.sp)
                TextButton(onClick = { directory.parentFile?.let { directory = it } }) { Text("上一级") }
                if (error.isNotBlank()) Text(error, color = Color(0xFFFF8B8B))
                LazyColumn(Modifier.heightIn(max = 420.dp)) { items(entries, key = { it.path }) { file ->
                    Row(Modifier.fillMaxWidth().clickable { if (file.isDirectory) directory = file else onPick(file) }.padding(vertical = 12.dp)) { Text((if (file.isDirectory) "▸ " else "• ") + file.name, fontSize = 13.sp) }
                } }
            }
        })
}
