package com.cicerocole.xgrab.nativeapp

/** Membership/order freeze for uncategorized mode; objects remain live as labels change. */
internal class PlaybackSession {
    private var filter: PlayFilter? = null
    private var ids: List<Long> = emptyList()
    fun resolve(items: List<NativeMedia>, next: PlayFilter): List<NativeMedia> {
        if (next != filter || next.mode != "uncategorized" || ids.isEmpty()) {
            ids = filteredForPlayback(items, next).map { it.id }
            filter = next
        }
        val byId = items.associateBy { it.id }
        return ids.mapNotNull { byId[it] }
    }
}
