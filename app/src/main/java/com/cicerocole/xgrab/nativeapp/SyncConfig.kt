package com.cicerocole.xgrab.nativeapp

import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SyncConfig(
    val id: String,
    val name: String,
    val path: String,
    val enabled: Boolean,
    val recursive: Boolean,
    val rule: String,
    val groupMode: String,
    val suffixPattern: String,
    val postUrlTemplate: String,
    val sourceApp: String = "auto",
)

class SyncConfigStore {
    val file: File = File(Environment.getExternalStorageDirectory(), "Download/xgrab/sync-folders.json")

    fun load(): MutableList<SyncConfig> {
        val out = ArrayList<SyncConfig>()
        if (file.isFile) {
            runCatching {
                val arr = JSONArray(file.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        SyncConfig(
                            id = o.optString("id", "folder-" + i),
                            name = o.optString("name", o.optString("path")),
                            path = o.optString("path"),
                            enabled = o.optBoolean("enabled", true),
                            recursive = o.optBoolean("recursive", true),
                            rule = o.optString("rule"),
                            groupMode = o.optString("groupMode").ifBlank {
                                if (o.optString("path").endsWith(".auto_include")) "suffix" else "file"
                            },
                            suffixPattern = o.optString("suffixPattern").ifBlank { "_p\\d+$" },
                            postUrlTemplate = o.optString("postUrlTemplate"),
                            sourceApp = o.optString("sourceApp", "auto"),
                        )
                    )
                }
            }
        }
        if (!file.isFile) {
            out.add(SyncConfig("auto-include", "自动导入", "/storage/emulated/0/Download/xgrab/.auto_include", true, true, "^(?<title>.+?)(?:_p(?<media_index>\\d+))?$", "suffix", "_p\\d+$", ""))
            out.add(SyncConfig("preset-pixiv", "Pixiv", "/storage/emulated/0/Download/xgrab/.auto_include/pixiv", false, true, "^(?<title>.+?)(?:_p(?<media_index>\\d+))?$", "suffix", "_p\\d+$", "https://www.pixiv.net/artworks/{pid}"))
            out.add(SyncConfig("preset-ehviewer", "EhViewer", "/storage/emulated/0/Download/xgrab/.auto_include/EhViewer", false, true, "^(?<title>.+)$", "folder", "", "https://e-hentai.org/g/{post_id}/"))
            out.add(SyncConfig("preset-shaft", "Shaft", "/storage/emulated/0/Download/xgrab/.auto_include/ShaftImages", false, true, "^(?<title>.+?)(?:_p(?<media_index>\\d+))?$", "suffix", "_p\\d+$", ""))
            save(out)
        }
        return out
    }

    fun save(items: List<SyncConfig>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("name", item.name)
                put("path", item.path)
                put("enabled", item.enabled)
                put("recursive", item.recursive)
                put("rule", item.rule)
                put("groupMode", item.groupMode)
                put("suffixPattern", item.suffixPattern)
                put("postUrlTemplate", item.postUrlTemplate)
                put("sourceApp", item.sourceApp)
                put("createdAt", "2026-01-01T00:00:00.000Z")
            })
        }
        file.parentFile?.mkdirs()
        file.writeText(arr.toString())
    }

    fun addPreset(id: String): MutableList<SyncConfig> {
        val items = load()
        if (items.any { it.id == id }) return items
        val preset = when (id) {
            "preset-pixiv" -> SyncConfig(id, "Pixiv", "/storage/emulated/0/Download/xgrab/.auto_include/pixiv", true, true, "^(?<title>.+?)(?:_p(?<media_index>\\d+))?$", "suffix", "_p\\d+$", "https://www.pixiv.net/artworks/{pid}")
            "preset-ehviewer" -> SyncConfig(id, "EhViewer", "/storage/emulated/0/Download/xgrab/.auto_include/EhViewer", true, true, "^(?<title>.+)$", "folder", "", "https://e-hentai.org/g/{post_id}/")
            "preset-shaft" -> SyncConfig(id, "Shaft", "/storage/emulated/0/Download/xgrab/.auto_include/ShaftImages", true, true, "^(?<title>.+?)(?:_p(?<media_index>\\d+))?$", "suffix", "_p\\d+$", "")
            else -> return items
        }
        File(preset.path).mkdirs()
        items.add(preset)
        save(items)
        return items
    }

    fun remove(id: String): MutableList<SyncConfig> {
        val items = load()
        items.removeAll { it.id == id }
        save(items)
        return items
    }

    fun update(item: SyncConfig): MutableList<SyncConfig> {
        val items = load()
        val index = items.indexOfFirst { it.id == item.id }
        if (index >= 0) items[index] = item else items.add(item)
        save(items)
        return items
    }

    fun toggle(id: String): MutableList<SyncConfig> {
        val items = load()
        val index = items.indexOfFirst { it.id == id }
        if (index >= 0) {
            items[index] = items[index].copy(enabled = !items[index].enabled)
            if (items[index].enabled) File(items[index].path).mkdirs()
        }
        save(items)
        return items
    }
}
