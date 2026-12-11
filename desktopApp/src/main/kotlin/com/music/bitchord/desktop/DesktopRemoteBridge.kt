package com.music.bitchord.desktop

import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/**
 * The web remote's hands on the desktop player.
 *
 * The wire contract is the phone fork's, unchanged, so the same web
 * player page and the same Notch companion work against either host:
 * state, commands, search, browse and lyrics in the shapes documented
 * in REMOTE_CONTROL.md. Transport goes through
 * [DesktopPlaybackService] — the same door the media keys and MPRIS
 * use — and queue edits through its remote methods, so a tap in a
 * browser is indistinguishable from a tap in the app.
 */

/**
 * The attribution walk, pure: given the queue's videoIds in order and
 * the (videoId, name) entries recorded for web-queued songs, returns
 * the label for each queue position (null where a song carries none)
 * and the entries the walk consumed. Matching consumes entries in
 * order, so duplicate songs keep the order their owners added them;
 * entries the walk does not consume belong to songs no longer queued
 * and are dropped by the caller.
 */
internal fun attributeRemoteIds(
    queueIds: List<String>,
    entries: List<Pair<String, String>>,
): Pair<List<String?>, List<Pair<String, String>>> {
    val pending = entries.toMutableList()
    val kept = mutableListOf<Pair<String, String>>()
    val labels = queueIds.map { id ->
        val idx = pending.indexOfFirst { it.first == id }
        if (idx < 0) {
            null
        } else {
            val entry = pending.removeAt(idx)
            kept.add(entry)
            entry.second
        }
    }
    return labels to kept
}

/**
 * Which kind of page a browse card opens, pure: an explicit kind from
 * the search results wins; otherwise the browseId prefixes the app
 * itself classifies by decide. Order matters — `VLOLAK` (an album in
 * a playlist-shaped wrapper) must be tested before the plain `VL`
 * playlist prefix.
 */
internal fun resolveRemoteBrowseKind(browseId: String, kind: String): String = when {
    kind == "artist" || browseId.startsWith("UC") -> "artist"
    kind == "album" || browseId.startsWith("MPREb") ||
        browseId.startsWith("VLOLAK") || browseId.startsWith("OLAK") -> "album"
    else -> "playlist"
}

internal class DesktopRemoteBridge(private val service: DesktopPlaybackService) {

    // ── queued-by attribution ─────────────────────────────────────
    // Who queued each song from the web remote, as (videoId, username)
    // pairs in the order the songs were added. The queue has no
    // per-item owner field, so the bridge keeps this side list and
    // labels a snapshot by walking the live queue and consuming
    // matches in order. Entries the walk does not consume drop out,
    // so the list can never mislabel a later re-add.

    private val queuedByLock = Any()
    private val queuedBy = mutableListOf<Pair<String, String>>()

    private fun noteQueued(song: Song, user: String?) {
        val name = user?.takeIf { it.isNotBlank() } ?: return
        synchronized(queuedByLock) { queuedBy.add(song.videoId to name) }
    }

    private fun clearQueuedBy() {
        synchronized(queuedByLock) { queuedBy.clear() }
    }

    private fun attributeQueueIds(ids: List<String>): List<String?> {
        synchronized(queuedByLock) {
            val (labels, kept) = attributeRemoteIds(ids, queuedBy.toList())
            queuedBy.clear()
            queuedBy.addAll(kept)
            return labels
        }
    }

    /** The label at [index] without consuming anything (a copy is walked). */
    private fun peekLabel(ids: List<String>, index: Int): String? {
        val copy = synchronized(queuedByLock) { queuedBy.toList() }
        return attributeRemoteIds(ids, copy).first.getOrNull(index)
    }

    /**
     * The most recent removal made through the web remote, kept for
     * the page's Undo: the bridge — not the page — remembers the label
     * the song carried, so a re-insert restores the original
     * attribution from server-side truth.
     */
    private data class RemovedSong(val song: Song, val label: String?)
    @Volatile private var lastRemoved: RemovedSong? = null

    /** Labels and the undo record live exactly as long as the server does. */
    fun reset() {
        clearQueuedBy()
        lastRemoved = null
    }

    // ── state ───────────────────────────────────────────────────────

    /** Full player snapshot for the web page. */
    fun snapshot(requester: String? = null): JsonObject {
        val playback = service.engine.state.value
        val queue = service.liveQueue.value
        // Attribution walks the whole queue so a label past the display
        // cap is not pruned while its song is still queued; only the
        // JSON is capped, and labels stay indexed by queue position.
        val labels = attributeQueueIds(queue.songs.map { it.videoId })
        val shown = buildJsonArray {
            queue.songs.take(MAX_QUEUE_ITEMS).forEachIndexed { i, song ->
                add(songJson(song, labels.getOrNull(i)))
            }
        }
        val users = synchronized(queuedByLock) { queuedBy.map { it.second }.distinct() }
        val current = queue.current ?: playback.song
        return buildJsonObject {
            put("connected", true)
            put("playing", playback.isPlaying)
            put("loading", playback.isLoading)
            put("positionMs", playback.positionMs.coerceAtLeast(0L))
            put(
                "durationMs",
                playback.durationMs.takeIf { it > 0L }
                    ?: current?.durationText.durationMillis(),
            )
            put("index", if (queue.songs.isEmpty()) 0 else queue.index)
            put("queueSize", queue.songs.size)
            put("shuffle", service.shuffleState.value)
            put(
                "repeat",
                when (service.repeatState.value) {
                    "ALL" -> 1
                    "ONE" -> 2
                    else -> 0
                },
            )
            put("hasNext", queue.hasNext)
            put("hasPrevious", queue.hasPrevious)
            // The page reads volume as a ratio; the desktop level is 0..1.
            put("volume", (playback.volume.coerceIn(0f, 1f) * 100).roundToInt())
            put("volumeMax", 100)
            if (current != null) {
                put("current", songJson(current, labels.getOrNull(queue.index)))
            } else {
                put("current", JsonNull)
            }
            put("queue", shown)
            put("users", buildJsonArray { users.forEach { add(JsonPrimitive(it)) } })
            if (requester != null) put("you", requester)
        }
    }

    // ── commands ─────────────────────────────────────────────────────

    /** Returns false when the command was unknown or refused. */
    fun command(body: JsonObject, user: String? = null): Boolean {
        fun str(key: String): String = body[key]?.jsonPrimitive?.contentOrNull.orEmpty()
        fun int(key: String, fallback: Int): Int =
            body[key]?.jsonPrimitive?.intOrNull ?: fallback
        return when (str("action")) {
            "play" -> { service.play(); true }
            "pause" -> { service.pause(); true }
            "toggle" -> { service.togglePlayPause(); true }
            "next" -> { service.next(); true }
            "prev" -> { service.previous(); true }
            "seek" -> {
                service.seek(body["ms"]?.jsonPrimitive?.longOrNull?.coerceAtLeast(0L) ?: 0L)
                true
            }
            "playIndex" -> service.remotePlayIndex(int("index", -1))
            "playSong" -> {
                val song = songFromJson(body["song"] as? JsonObject) ?: return false
                if (!service.remotePlaySong(song)) return false
                clearQueuedBy()
                noteQueued(song, user)
                true
            }
            "addSong" -> {
                val song = songFromJson(body["song"] as? JsonObject) ?: return false
                if (!service.remoteEnqueue(song, playNext = false)) return false
                noteQueued(song, user)
                true
            }
            "addSongNext" -> {
                val song = songFromJson(body["song"] as? JsonObject) ?: return false
                if (!service.remoteEnqueue(song, playNext = true)) return false
                noteQueued(song, user)
                true
            }
            "addSongAt" -> {
                // The queue editor's undo: put a just-removed song back
                // where it was, with the label it carried — from the
                // bridge's own removal record, never the request body.
                val song = songFromJson(body["song"] as? JsonObject) ?: return false
                val stash = lastRemoved?.takeIf { it.song.videoId == song.videoId }
                if (stash != null) lastRemoved = null
                val at = int("index", service.liveQueue.value.songs.size)
                if (!service.remoteInsertAt(at, song, str("beforeVideoId"))) return false
                noteQueued(song, stash?.label ?: user)
                true
            }
            "move" -> service.remoteMove(int("from", -1), int("to", -1), str("fromId"))
            "remove" -> {
                val index = int("index", -1)
                val queue = service.liveQueue.value
                val song = queue.songs.getOrNull(index)
                if (song != null && index != queue.index) {
                    lastRemoved = RemovedSong(
                        song,
                        peekLabel(queue.songs.map { it.videoId }, index),
                    )
                }
                service.remoteRemove(index, str("videoId"))
            }
            "volume" -> {
                val level = body["level"]?.jsonPrimitive?.doubleOrNull ?: return false
                if (level < 0.0) return false
                service.volume(level.coerceIn(0.0, 1.0))
                true
            }
            "shuffle" -> { service.shuffle(!service.shuffleState.value); true }
            "repeat" -> {
                service.loopStatus(
                    when (service.repeatState.value) {
                        "OFF" -> "Playlist"
                        "ALL" -> "Track"
                        else -> "None"
                    },
                )
                true
            }
            else -> false
        }
    }

    // ── search & browse ──────────────────────────────────────────────

    /**
     * Search across everything: songs, artists, albums and playlists —
     * one filtered repository search per kind, run together, the same
     * searches the app's own search screen makes.
     */
    suspend fun searchAll(query: String): JsonObject {
        if (query.isBlank()) {
            return buildJsonObject {
                put("songs", JsonArray(emptyList()))
                put("artists", JsonArray(emptyList()))
                put("albums", JsonArray(emptyList()))
                put("playlists", JsonArray(emptyList()))
            }
        }
        val pages = coroutineScope {
            listOf(
                async { searchRows(query, SearchFilter.SONGS) },
                async { searchRows(query, SearchFilter.ARTISTS) },
                async { searchRows(query, SearchFilter.ALBUMS) },
                async { searchRows(query, SearchFilter.PLAYLISTS) },
            ).map { it.await() }
        }
        return buildJsonObject {
            put(
                "songs",
                buildJsonArray {
                    pages[0].forEach { row ->
                        when (row) {
                            is SearchResult.Track -> add(songJson(row.song))
                            is SearchResult.TopTrack -> add(songJson(row.song))
                            else -> Unit
                        }
                    }
                },
            )
            put("artists", browseJsonArray(pages[1], "artist"))
            put("albums", browseJsonArray(pages[2], "album"))
            put("playlists", browseJsonArray(pages[3], "playlist"))
        }
    }

    private suspend fun searchRows(query: String, filter: SearchFilter): List<SearchResult> =
        DesktopSearchClient.search(query, filter).getOrNull().orEmpty()
            .take(MAX_SEARCH_RESULTS)

    private fun browseJsonArray(rows: List<SearchResult>, kind: String): JsonArray =
        buildJsonArray {
            rows.filterIsInstance<SearchResult.Browse>()
                .take(MAX_BROWSE_RESULTS)
                .forEach { add(browseJson(it.item, kind)) }
        }

    private fun browseJson(item: BrowseItem, kind: String): JsonObject = buildJsonObject {
        put("kind", kind)
        put("browseId", item.browseId)
        put("title", item.title)
        put("subtitle", item.subtitle)
        put("thumbnailUrl", item.thumbnailUrl?.let(::JsonPrimitive) ?: JsonNull)
    }

    /**
     * The page behind an artist, album or playlist card — the same
     * page tapping the card opens in the app.
     */
    suspend fun browse(browseId: String, kind: String): JsonObject {
        val resolved = resolveRemoteBrowseKind(browseId, kind)
        var title: String? = null
        var subtitle: String? = null
        var sections = JsonArray(emptyList())
        val songs: List<Song> = if (resolved == "artist") {
            DesktopSearchClient.artistPage(browseId).fold(
                onSuccess = { page ->
                    title = page.name
                    sections = buildJsonArray {
                        page.sections.forEach { shelf ->
                            val items = buildJsonArray {
                                shelf.items.forEach { item ->
                                    val id = item.browseId ?: return@forEach
                                    add(
                                        buildJsonObject {
                                            put("browseId", id)
                                            put("title", item.title)
                                            put("subtitle", item.subtitle)
                                            put(
                                                "thumbnailUrl",
                                                item.thumbnailUrl?.let(::JsonPrimitive)
                                                    ?: JsonNull,
                                            )
                                        },
                                    )
                                }
                            }
                            if (items.isNotEmpty()) {
                                add(
                                    buildJsonObject {
                                        put("title", shelf.title)
                                        put("items", items)
                                    },
                                )
                            }
                        }
                    }
                    page.songs
                },
                onFailure = { emptyList() },
            )
        } else {
            DesktopSearchClient.browse(browseId).fold(
                onSuccess = { page ->
                    title = page.title
                    subtitle = page.subtitle
                    page.songs
                },
                onFailure = { emptyList() },
            )
        }
        return buildJsonObject {
            put("kind", resolved)
            put("browseId", browseId)
            if (title != null) put("title", title)
            if (subtitle != null) put("subtitle", subtitle)
            put(
                "songs",
                buildJsonArray {
                    songs.take(MAX_BROWSE_SONGS).forEach { add(songJson(it)) }
                },
            )
            put("sections", sections)
        }
    }

    // ── lyrics ───────────────────────────────────────────────────────

    /**
     * Lyrics for the track playing right now, from the same client
     * and settings the app's own lyrics view uses. While the track's
     * duration is still unknown the answer is `pending` rather than
     * "none" — providers match on duration, and it lands a beat after
     * the track does.
     */
    suspend fun lyrics(): JsonObject {
        val playback = service.engine.state.value
        val song = service.liveQueue.value.current ?: playback.song
            ?: return buildJsonObject { put("found", false) }
        val durationMs = playback.durationMs.takeIf { it > 0L }
            ?: song.durationText.durationMillis()
        if (durationMs <= 0L) {
            return buildJsonObject {
                put("found", false)
                put("pending", true)
                put("videoId", song.videoId)
            }
        }
        val found = DesktopLyricsClient.lookup(song, durationMs).getOrNull()
        return buildJsonObject {
            put("videoId", song.videoId)
            if (found == null) {
                put("found", false)
            } else {
                put("found", true)
                put("synced", found.lines.any { it.timeMs > 0 })
                put("source", found.source)
                put(
                    "lines",
                    buildJsonArray {
                        found.lines.forEach { line ->
                            add(
                                buildJsonObject {
                                    put("at", line.timeMs)
                                    put("text", line.text)
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    // ── helpers ──────────────────────────────────────────────────────

    private fun songJson(song: Song, queuedBy: String? = null): JsonObject =
        buildJsonObject {
            put("videoId", song.videoId)
            put("title", song.title)
            put("artist", song.artist)
            put("thumbnailUrl", song.thumbnailUrl?.let(::JsonPrimitive) ?: JsonNull)
            put("durationText", song.durationText?.let(::JsonPrimitive) ?: JsonNull)
            if (queuedBy != null) put("queuedBy", queuedBy)
        }

    private fun songFromJson(o: JsonObject?): Song? {
        if (o == null) return null
        fun str(key: String): String? =
            o[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val videoId = str("videoId") ?: return null
        return Song(
            videoId = videoId,
            title = str("title") ?: "Unknown title",
            artist = str("artist").orEmpty(),
            thumbnailUrl = str("thumbnailUrl"),
            durationText = str("durationText"),
        )
    }

    private companion object {
        const val MAX_QUEUE_ITEMS = 200
        const val MAX_SEARCH_RESULTS = 30
        const val MAX_BROWSE_RESULTS = 15
        const val MAX_BROWSE_SONGS = 200
    }
}
