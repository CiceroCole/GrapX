package com.cicerocole.xgrab.nativeapp

import android.content.Context
import org.json.JSONObject

class PlaybackPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("xgrab.playback", Context.MODE_PRIVATE)

    fun load(): PlayFilter = runCatching {
        val o = JSONObject(prefs.getString("filter", "{}") ?: "{}")
        PlayFilter(
            category = o.optString("category", "ALL"),
            gender = o.optString("gender", "ALL"),
            style = o.optString("style", "ALL"),
            mode = o.optString("mode", "default"),
            author = o.optString("author").takeIf { it.isNotBlank() },
            order = o.optString("order", "time"),
            descending = o.optBoolean("descending", true),
            randomSeed = o.optLong("random_seed", 0L),
        )
    }.getOrDefault(PlayFilter())

    fun lastId(): Long = prefs.getLong("last_id", 0L)

    fun saveLastId(id: Long) { prefs.edit().putLong("last_id", id).apply() }

    fun save(filter: PlayFilter) {
        prefs.edit().putString("filter", JSONObject().apply {
            put("category", filter.category)
            put("gender", filter.gender)
            put("style", filter.style)
            put("mode", filter.mode)
            put("author", filter.author ?: "")
            put("order", filter.order)
            put("descending", filter.descending)
            put("random_seed", filter.randomSeed)
        }.toString()).apply()
    }
}
