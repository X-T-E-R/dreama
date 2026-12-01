package com.limelight.local.remote

import com.limelight.local.media.FilterSelection
import com.limelight.local.media.MediaSource

/**
 * Snapshot of the `:9978` smartphone console endpoint for headset QR/PIN discovery cards.
 */
data class RemoteConsoleDiscovery(
    val running: Boolean,
    val port: Int = 9978,
    val lanIp: String? = null,
    val url: String? = null,
    val pin: String? = null,
)

/**
 * Typed cross-seam target dispatched from `:9978` `/api/open` (`PhoneRemoteServer` -> `WallActivity` -> `WallApp`).
 */
sealed interface RemoteOpenTarget {
    data class SourceItemDetail(
        val sourceId: String,
        val itemId: String,
        val title: String? = null,
    ) : RemoteOpenTarget

    data class LibraryTitle(
        val titleKey: String,
    ) : RemoteOpenTarget

    data class SourceBrowse(
        val sourceId: String,
        val categoryId: String = MediaSource.ROOT,
        val title: String? = null,
        val query: String = "",
        val sort: String? = null,
        val filters: Map<String, FilterSelection> = emptyMap(),
    ) : RemoteOpenTarget

    data class GlobalSearch(
        val query: String,
        val targetSourceId: String? = null,
        val sort: String? = null,
        val filters: Map<String, FilterSelection> = emptyMap(),
    ) : RemoteOpenTarget

    data class PlaySourceItem(
        val sourceId: String,
        val itemId: String,
        val title: String? = null,
        val startMs: Long = 0L,
        val parentId: String? = null,
        val siblingQueue: List<Pair<String, String>> = emptyList(),
    ) : RemoteOpenTarget
}
