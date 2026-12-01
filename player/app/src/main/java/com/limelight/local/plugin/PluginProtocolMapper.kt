package com.limelight.local.plugin

import android.content.Context
import com.limelight.local.media.ActionChip
import com.limelight.local.media.Artwork
import com.limelight.local.media.AudioTrackOption
import com.limelight.local.media.Category
import com.limelight.local.media.DashStream
import com.limelight.local.media.ExtraField
import com.limelight.local.media.FilterGroupKind
import com.limelight.local.media.FilterSection
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.MediaTrack
import com.limelight.local.media.Page
import com.limelight.local.media.PairedToggle
import com.limelight.local.media.PersonCredit
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.QualityOption
import com.limelight.local.media.ScopedActionKind
import com.limelight.local.media.ScopedBrowseOrSearchAction
import com.limelight.local.media.Shelf
import com.limelight.local.media.ShelfStyle
import com.limelight.local.media.SourceKind
import com.limelight.local.media.StereoHint
import com.limelight.local.media.SubtitleFormat
import com.limelight.local.media.SubtitleTrack
import com.limelight.local.media.YearRange
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale

typealias FilterOption = com.limelight.local.media.FilterOption
typealias FilterGroup = com.limelight.local.media.FilterGroup
typealias FiltersSpec = com.limelight.local.media.FiltersSpec

enum class DanmakuMode(val wireName: String) {
    SCROLL("scroll"),
    TOP("top"),
    BOTTOM("bottom");

    companion object {
        fun fromWire(raw: String?): DanmakuMode =
            entries.firstOrNull { it.wireName == raw } ?: SCROLL
    }
}

data class DanmakuItem(
    val timeMs: Long,
    val text: String,
    val color: String? = null,
    val mode: DanmakuMode = DanmakuMode.SCROLL,
)

enum class PlaybackChapterKind(val wireName: String) {
    INTRO("intro"),
    OUTRO("outro"),
    SPONSOR("sponsor"),
    CHAPTER("chapter"),
    HIGHLIGHT("highlight");

    companion object {
        fun fromWire(raw: String?): PlaybackChapterKind {
            val norm = raw?.trim()?.lowercase(Locale.ROOT) ?: return CHAPTER
            return entries.firstOrNull { it.wireName == norm } ?: CHAPTER
        }
    }
}

data class PlaybackChapter(
    val title: String,
    val startMs: Long,
    val endMs: Long? = null,
    val kind: PlaybackChapterKind = PlaybackChapterKind.CHAPTER,
)

data class LiveDanmakuHost(
    val host: String,
    val wssPort: Int = 443,
)

data class LiveDanmakuConfig(
    val provider: String,
    val roomId: Long,
    val token: String? = null,
    val hostList: List<LiveDanmakuHost> = emptyList(),
    val uid: Long = 0L,
    val buvid: String? = null,
)

data class MappedPlaybackResult(
    val info: PlaybackInfo,
    val chapters: List<PlaybackChapter> = emptyList(),
    val liveDanmaku: LiveDanmakuConfig? = null,
)

enum class ProgressEvent(val wireName: String) {
    START("start"),
    PAUSE("pause"),
    PROGRESS("progress"),
    STOP("stop"),
    FINISH("finish"),
}

data class UserProfile(
    val name: String,
    val avatar: Artwork? = null,
)

data class FormLoginResult(
    val ok: Boolean,
    val user: UserProfile? = null,
)

data class QrLoginStart(
    val qr: String,
    val hint: String? = null,
    val expiresInSec: Int,
    val state: String,
)

data class DeviceLoginStart(
    val url: String,
    val code: String,
    val expiresInSec: Int,
    val state: String,
)

enum class LoginPollStatus(val wireName: String) {
    PENDING("pending"),
    SCANNED("scanned"),
    DONE("done"),
    EXPIRED("expired");

    companion object {
        fun fromWire(raw: String): LoginPollStatus =
            entries.firstOrNull { it.wireName == raw } ?: PENDING
    }
}

data class LoginPollResult(
    val status: LoginPollStatus,
    val user: UserProfile? = null,
)

data class PluginMetaIds(
    val tmdb: String? = null,
    val imdb: String? = null,
    val douban: String? = null,
)

data class PluginMetaCandidate(
    val id: String,
    val kind: String,
    val title: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val overview: String? = null,
    val poster: Artwork? = null,
    val ids: PluginMetaIds = PluginMetaIds(),
)

data class PluginMetaRating(
    val value: Float,
    val source: String,
)

data class PluginMetaPerson(
    val name: String,
    val role: String? = null,
    val job: String? = null,
    val image: Artwork? = null,
)

data class PluginMetaEpisode(
    val episode: Int,
    val name: String? = null,
    val overview: String? = null,
    val still: Artwork? = null,
    val airDate: String? = null,
)

data class PluginMetaSeason(
    val season: Int,
    val name: String? = null,
    val poster: Artwork? = null,
    val episodes: List<PluginMetaEpisode> = emptyList(),
)

data class PluginMetaDetail(
    val id: String,
    val kind: String,
    val title: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val overview: String? = null,
    val poster: Artwork? = null,
    val ids: PluginMetaIds = PluginMetaIds(),
    val backdrop: Artwork? = null,
    val rating: PluginMetaRating? = null,
    val genres: List<String> = emptyList(),
    val runtimeMin: Int? = null,
    val people: List<PluginMetaPerson> = emptyList(),
    val seasons: List<PluginMetaSeason> = emptyList(),
)

/**
 * Validates raw JSON results against shared `protocol-types.schema.json` and
 * maps them to depth3d models following §11.2 forward-compatibility rules and
 * §11.3 URL security boundaries:
 * - Optional fields equal to `null` are treated as omitted
 * - Items with unknown `kind` are silently dropped rather than failing the call
 * - Unknown enum values fall back to defaults
 * - Out-of-range numeric fields are ignored (mapped to `null`)
 * - Danmaku `color` accepts `"#RRGGBB"` string or `0xRRGGBB` integer
 * - Image, stream, MPD, and subtitle URLs are checked against [NetworkPolicy]
 */
class PluginProtocolMapper(
    val networkPolicy: NetworkPolicy,
    private val logger: PluginLogger? = null,
    private val androidContext: Context? = null,
) {
    fun mapHome(element: JsonElement): List<Shelf> {
        requireSchema("HomeResult", element)
        val arr = element as JsonArray
        return arr.map { mapShelf(it as JsonObject) }
    }

    fun mapItemPage(element: JsonElement, nextPageNumber: Int? = null): Page<Item> {
        requireSchema("ItemPage", element)
        val obj = element as JsonObject
        val items = (obj["items"] as JsonArray).mapNotNull { mapItemOrNull(it as JsonObject) }
        val nextCursor = obj.optString("next")?.takeIf { it.isNotEmpty() }
        return Page(
            items = items,
            nextPage = if (nextCursor != null) nextPageNumber else null,
            nextCursor = nextCursor,
        )
    }

    fun mapItem(element: JsonElement): Item {
        requireSchema("Item", element)
        return mapItemOrNull(element as JsonObject)
            ?: throw PluginErrorMapper.toException(
                PluginErrorPayload(PluginErrorCode.UNSUPPORTED),
                context = androidContext,
            )
    }

    fun mapPlayback(element: JsonElement, fallbackTitle: String?): PlaybackInfo =
        mapPlaybackDetailed(element, fallbackTitle).info

    fun mapPlaybackDetailed(element: JsonElement, fallbackTitle: String?): MappedPlaybackResult {
        requireSchema("PlaybackInfo", element)
        val obj = element as JsonObject

        val isLive = obj.optBoolean("live") ?: false
        val dashObj = obj["dash"] as? JsonObject
        if (isLive && dashObj != null) {
            // §11.2: live: true with dash is unsupported in v1
            throw PluginErrorMapper.toException(
                PluginErrorPayload(PluginErrorCode.UNSUPPORTED),
                context = androidContext,
            )
        }

        val url = obj.optString("url")
        if (url != null) {
            validateResourceUrl(url)
        }

        val dash = dashObj?.let { d ->
            val video = (d["video"] as JsonArray).map { mapTrack(it as JsonObject) }
            val audio = (d["audio"] as JsonArray).map { mapTrack(it as JsonObject) }
            DashStream(video = video, audio = audio)
        }
        val mpd = obj.optString("mpd")
        if (mpd != null) {
            for (u in PlaybackMediaSourceFactory.extractUrlsFromMpd(mpd)) {
                validateResourceUrl(u)
            }
        }

        val headers = mapHeaders(obj["headers"] as? JsonObject)
        val qualities = (obj["qualities"] as? JsonArray)?.map { qEl ->
            val q = qEl as JsonObject
            QualityOption(
                id = (q["id"] as JsonPrimitive).content,
                label = (q["label"] as JsonPrimitive).content,
                selected = q.optBoolean("selected") ?: false,
                locked = q.optString("locked"),
            )
        } ?: emptyList()

        val subtitles = (obj["subtitles"] as? JsonArray)?.mapNotNull { sEl ->
            val s = sEl as JsonObject
            val fmt = when ((s["format"] as JsonPrimitive).content.lowercase(Locale.ROOT)) {
                "srt" -> SubtitleFormat.SRT
                "vtt" -> SubtitleFormat.VTT
                "ass" -> SubtitleFormat.ASS
                "json" -> SubtitleFormat.JSON
                else -> return@mapNotNull null // §11.2: ignore unknown subtitle format gracefully
            }
            val subUrl = (s["url"] as JsonPrimitive).content
            validateResourceUrl(subUrl)
            SubtitleTrack(
                id = (s["id"] as JsonPrimitive).content,
                label = (s["label"] as JsonPrimitive).content,
                lang = s.optString("lang"),
                url = subUrl,
                format = fmt,
                headers = mapHeaders(s["headers"] as? JsonObject),
                isDefault = s.optBoolean("default") ?: false,
            )
        } ?: emptyList()

        val audios = (obj["audios"] as? JsonArray)?.map { aEl ->
            val a = aEl as JsonObject
            AudioTrackOption(
                id = (a["id"] as JsonPrimitive).content,
                label = (a["label"] as JsonPrimitive).content,
                lang = a.optString("lang"),
            )
        } ?: emptyList()

        val chapters = mapChapters(obj["chapters"] as? JsonArray)
        val liveDanmaku = (obj["liveDanmaku"] as? JsonObject)?.let(::mapLiveDanmaku)

        val durationMs = obj.optDouble("durationMs")?.takeIf { it.isFinite() && it > 0.0 }?.toLong()
        val startMs = obj.optDouble("startMs")?.takeIf { it.isFinite() && it >= 0.0 }?.toLong() ?: 0L
        val expiresAt = obj.optDouble("expiresAt")?.takeIf { it.isFinite() && it > 0.0 }?.toLong()
        val resolvedTitle = obj.optString("title")?.takeIf { it.isNotBlank() } ?: fallbackTitle

        val info = PlaybackInfo(
            url = url ?: "",
            headers = headers,
            title = resolvedTitle,
            startPositionMs = startMs,
            stereoHint = mapStereo(obj.optString("stereo")),
            dash = dash,
            mpd = mpd,
            mimeType = obj.optString("mime"),
            durationMs = durationMs,
            qualities = qualities,
            subtitles = subtitles,
            audios = audios,
            isLive = isLive,
            expiresAtMs = expiresAt,
            nextItemId = obj.optString("next"),
            sessionId = obj.optString("session"),
            sourceKind = SourceKind.PLUGIN,
        )
        return MappedPlaybackResult(
            info = info,
            chapters = chapters,
            liveDanmaku = liveDanmaku,
        )
    }

    private fun mapChapters(arr: JsonArray?): List<PlaybackChapter> {
        if (arr == null || arr.isEmpty()) return emptyList()
        val out = ArrayList<PlaybackChapter>(minOf(arr.size, MAX_PLAYBACK_CHAPTERS))
        for (el in arr) {
            if (out.size >= MAX_PLAYBACK_CHAPTERS) break
            val ch = el as? JsonObject ?: continue
            val title = ch.optString("title")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val startMs = ch.optDouble("startMs")?.takeIf { it.isFinite() && it >= 0.0 }?.toLong() ?: continue
            val endMs = ch.optDouble("endMs")?.takeIf { it.isFinite() && it >= startMs.toDouble() }?.toLong()
            val kind = PlaybackChapterKind.fromWire(ch.optString("kind"))
            out.add(PlaybackChapter(title = title, startMs = startMs, endMs = endMs, kind = kind))
        }
        if (out.size > 1) {
            out.sortBy { it.startMs }
        }
        return out
    }

    private fun mapLiveDanmaku(obj: JsonObject): LiveDanmakuConfig? {
        val provider = obj.optString("provider")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            ?: return null
        val roomId = obj.optDouble("roomId")?.takeIf { it.isFinite() && it >= 1.0 }?.toLong() ?: return null
        val token = obj.optString("token")?.takeIf { it.isNotEmpty() }
        val uid = obj.optDouble("uid")?.takeIf { it.isFinite() && it >= 0.0 }?.toLong() ?: 0L
        val buvid = obj.optString("buvid")?.takeIf { it.isNotEmpty() }
        val hosts = (obj["hostList"] as? JsonArray)?.mapNotNull { hEl ->
            val hObj = hEl as? JsonObject ?: return@mapNotNull null
            val rawHost = hObj.optString("host")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val port = hObj.optInt("wssPort")?.takeIf { it in 1..65535 } ?: 443
            val bracketed = if (rawHost.contains(':') && !rawHost.startsWith("[")) "[$rawHost]" else rawHost
            validateLiveDanmakuHost("https://$bracketed:$port/sub", provider)
            LiveDanmakuHost(host = rawHost, wssPort = port)
        } ?: emptyList()
        return LiveDanmakuConfig(
            provider = provider,
            roomId = roomId,
            token = token,
            hostList = hosts,
            uid = uid,
            buvid = buvid,
        )
    }

    fun mapFilters(element: JsonElement): FiltersSpec {
        requireSchema("FiltersResult", element)
        val obj = element as JsonObject
        val sorts = (obj["sorts"] as JsonArray).map { mapOption(it as JsonObject) }
        val groups = (obj["filters"] as JsonArray).map { gEl ->
            val g = gEl as JsonObject
            val kind = FilterGroupKind.fromWire(g.optString("kind")) ?: FilterGroupKind.SELECT
            val sections = (g["sections"] as? JsonArray)?.mapNotNull { sEl ->
                val s = sEl as? JsonObject ?: return@mapNotNull null
                val secId = s.optString("id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val secLabel = s.optString("label")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val secOpts = (s["options"] as? JsonArray)?.map { mapOption(it as JsonObject) } ?: emptyList()
                FilterSection(id = secId, label = secLabel, options = secOpts)
            } ?: emptyList()
            val pairedToggle = (g["pairedToggle"] as? JsonObject)?.let { pt ->
                val ptKey = pt.optString("key")?.takeIf { it.isNotEmpty() }
                val ptLabel = pt.optString("label")?.takeIf { it.isNotEmpty() }
                if (ptKey != null && ptLabel != null) {
                    PairedToggle(
                        key = ptKey,
                        label = ptLabel,
                        hint = pt.optString("hint")?.takeIf { it.isNotBlank() },
                        onValue = pt.optString("onValue")?.takeIf { it.isNotEmpty() } ?: "on",
                        defaultOn = pt.optBoolean("defaultOn") ?: false,
                    )
                } else {
                    null
                }
            }
            val yearRange = (g["yearRange"] as? JsonObject)?.let { yr ->
                val minY = yr.optInt("min")?.takeIf { it in 1800..3000 }
                val maxY = yr.optInt("max")?.takeIf { it in 1800..3000 }
                if (minY != null && maxY != null && minY <= maxY) YearRange(minY, maxY) else null
            }
            FilterGroup(
                key = (g["key"] as JsonPrimitive).content,
                label = (g["label"] as JsonPrimitive).content,
                options = (g["options"] as JsonArray).map { mapOption(it as JsonObject) },
                kind = kind,
                searchable = g.optBoolean("searchable") ?: false,
                sections = sections,
                pairedToggle = pairedToggle,
                yearRange = yearRange,
                allowMonth = g.optBoolean("allowMonth") ?: true,
                defaultValue = mapFilterSelection(g["defaultValue"], expectedMulti = kind == FilterGroupKind.MULTI),
                onValue = g.optString("onValue")?.takeIf { it.isNotEmpty() } ?: "true",
            )
        }
        return FiltersSpec(
            sorts = sorts,
            filters = groups,
            defaultSort = obj.optString("defaultSort")?.takeIf { it.isNotEmpty() },
            supportsSearchWithFilters = obj.optBoolean("supportsSearchWithFilters") ?: false,
            supportsBrowseQuery = obj.optBoolean("supportsBrowseQuery") ?: false,
            supportsHideWatched = obj.optBoolean("supportsHideWatched") ?: true,
            presetFilters = mapFilterSelectionMap(obj["presetFilters"] as? JsonObject),
        )
    }

    fun mapDanmaku(element: JsonElement): List<DanmakuItem> {
        if (element !is JsonArray) {
            requireSchema("DanmakuResult", element)
            return emptyList()
        }
        val out = ArrayList<DanmakuItem>(minOf(element.size, MAX_DANMAKU_PER_WINDOW))
        for (el in element) {
            if (out.size >= MAX_DANMAKU_PER_WINDOW) break
            val o = el as? JsonObject ?: continue
            val timeMs = o.optDouble("timeMs")
                ?.takeIf { it.isFinite() && it >= 0.0 && it <= MAX_DANMAKU_TIME_MS }
                ?.toLong() ?: continue
            val textPrim = o["text"] as? JsonPrimitive ?: continue
            if (!textPrim.isString) continue
            val text = textPrim.content
            if (text.isBlank()) continue
            val color = parseDanmakuColor(o["color"])
            out.add(
                DanmakuItem(
                    timeMs = timeMs,
                    text = text,
                    color = color,
                    mode = DanmakuMode.fromWire(o.optString("mode")),
                ),
            )
        }
        return out
    }

    fun mapCategories(element: JsonElement): List<Category> {
        requireSchema("CategoriesResult", element)
        return (element as JsonArray).map { el ->
            val o = el as JsonObject
            Category(
                id = (o["id"] as JsonPrimitive).content,
                title = (o["title"] as JsonPrimitive).content,
                icon = o.optString("icon"),
            )
        }
    }

    fun mapSuggest(element: JsonElement): List<String> {
        requireSchema("SuggestResult", element)
        return (element as JsonArray).map { (it as JsonPrimitive).content }
    }

    fun mapFormLogin(element: JsonElement): FormLoginResult {
        requireSchema("FormLoginResult", element)
        val obj = element as JsonObject
        return FormLoginResult(
            ok = true,
            user = (obj["user"] as? JsonObject)?.let(::mapUserProfile),
        )
    }

    fun mapQrLoginStart(element: JsonElement): QrLoginStart {
        requireSchema("QrLoginStartResult", element)
        val obj = element as JsonObject
        val exp = obj.optDouble("expiresInSec")?.takeIf { it.isFinite() && it > 0 }?.toInt() ?: 180
        return QrLoginStart(
            qr = (obj["qr"] as JsonPrimitive).content,
            hint = obj.optString("hint"),
            expiresInSec = exp,
            state = (obj["state"] as JsonPrimitive).content,
        )
    }

    fun mapDeviceLoginStart(element: JsonElement): DeviceLoginStart {
        requireSchema("DeviceLoginStartResult", element)
        val obj = element as JsonObject
        val exp = obj.optDouble("expiresInSec")?.takeIf { it.isFinite() && it > 0 }?.toInt() ?: 300
        return DeviceLoginStart(
            url = (obj["url"] as JsonPrimitive).content,
            code = (obj["code"] as JsonPrimitive).content,
            expiresInSec = exp,
            state = (obj["state"] as JsonPrimitive).content,
        )
    }

    fun mapLoginPoll(element: JsonElement): LoginPollResult {
        requireSchema("LoginPollResult", element)
        val obj = element as JsonObject
        return LoginPollResult(
            status = LoginPollStatus.fromWire((obj["status"] as JsonPrimitive).content),
            user = (obj["user"] as? JsonObject)?.let(::mapUserProfile),
        )
    }

    fun mapMetaCandidates(element: JsonElement): List<PluginMetaCandidate> {
        val arr = element as? JsonArray
            ?: throw PluginErrorMapper.toException(
                PluginErrorPayload(PluginErrorCode.INTERNAL),
                context = androidContext,
            )
        val warn = TruncationWarnOnce(logger, "matchMetadata")
        if (arr.size > MAX_META_CANDIDATES) {
            warn.record("candidates count ${arr.size} exceeded cap $MAX_META_CANDIDATES")
        }
        val out = ArrayList<PluginMetaCandidate>(minOf(arr.size, MAX_META_CANDIDATES))
        for (el in arr) {
            if (out.size >= MAX_META_CANDIDATES) break
            val obj = el as? JsonObject
            if (obj == null) {
                warn.record("dropped non-object candidate entry")
                continue
            }
            val mapped = mapMetaCandidateOrNull(obj, warn)
            if (mapped == null) {
                warn.record("dropped invalid candidate entry")
                continue
            }
            out += mapped
        }
        return out
    }

    fun mapMetaDetail(element: JsonElement): PluginMetaDetail {
        val obj = element as? JsonObject
            ?: throw PluginErrorMapper.toException(
                PluginErrorPayload(PluginErrorCode.INTERNAL),
                context = androidContext,
            )
        val warn = TruncationWarnOnce(logger, "metadataDetail")
        val base = mapMetaCandidateOrNull(obj, warn)
            ?: throw PluginErrorMapper.toException(
                PluginErrorPayload(PluginErrorCode.INTERNAL),
                context = androidContext,
            )
        val ratingObj = obj["rating"] as? JsonObject
        val rating = if (ratingObj != null) {
            val v = ratingObj.optFloat("value")?.takeIf { it.isFinite() && it in 0f..10f }
            val src = sanitizeShortField(ratingObj.optString("source"), MAX_META_SHORT_LEN, warn, "rating.source")
            if (v != null && src != null) PluginMetaRating(value = v, source = src) else null
        } else {
            null
        }
        val rawGenres = obj["genres"] as? JsonArray
        if (rawGenres != null && rawGenres.size > MAX_META_GENRES) {
            warn.record("genres count ${rawGenres.size} exceeded cap $MAX_META_GENRES")
        }
        val genres = rawGenres
            ?.asSequence()
            ?.mapNotNull { el ->
                val raw = (el as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return@mapNotNull null
                sanitizeShortField(raw, MAX_META_SHORT_LEN, warn, "genre")
            }
            ?.distinct()
            ?.take(MAX_META_GENRES)
            ?.toList()
            ?: emptyList()
        val runtimeMin = obj.optInt("runtimeMin")?.takeIf { it in 1..2000 }
        val rawPeople = obj["people"] as? JsonArray
        if (rawPeople != null && rawPeople.size > MAX_META_PEOPLE) {
            warn.record("people count ${rawPeople.size} exceeded cap $MAX_META_PEOPLE")
        }
        val people = rawPeople
            ?.asSequence()
            ?.mapNotNull { pEl ->
                val p = pEl as? JsonObject ?: return@mapNotNull null
                val name = sanitizeShortField(p.optString("name"), MAX_META_SHORT_LEN, warn, "person.name")
                    ?: return@mapNotNull null
                PluginMetaPerson(
                    name = name,
                    role = sanitizeShortField(p.optString("role"), MAX_META_SHORT_LEN, warn, "person.role"),
                    job = sanitizeShortField(p.optString("job"), MAX_META_SHORT_LEN, warn, "person.job"),
                    image = p["image"]?.let { mapMetadataImage(it, warn) },
                )
            }
            ?.take(MAX_META_PEOPLE)
            ?.toList()
            ?: emptyList()
        val rawSeasons = obj["seasons"] as? JsonArray
        if (rawSeasons != null && rawSeasons.size > MAX_META_SEASONS) {
            warn.record("seasons count ${rawSeasons.size} exceeded cap $MAX_META_SEASONS")
        }
        val seasons = rawSeasons
            ?.asSequence()
            ?.take(MAX_META_SEASONS)
            ?.mapNotNull { sEl ->
                val s = sEl as? JsonObject ?: return@mapNotNull null
                val seasonNum = s.optInt("season")?.takeIf { it in 0..9999 } ?: return@mapNotNull null
                val rawEpisodes = s["episodes"] as? JsonArray
                if (rawEpisodes != null && rawEpisodes.size > MAX_META_EPISODES_PER_SEASON) {
                    warn.record("season $seasonNum episodes count ${rawEpisodes.size} exceeded cap $MAX_META_EPISODES_PER_SEASON")
                }
                val episodes = rawEpisodes
                    ?.asSequence()
                    ?.take(MAX_META_EPISODES_PER_SEASON)
                    ?.mapNotNull { eEl ->
                        val e = eEl as? JsonObject ?: return@mapNotNull null
                        val epNum = e.optInt("episode")?.takeIf { it in 0..99999 } ?: return@mapNotNull null
                        PluginMetaEpisode(
                            episode = epNum,
                            name = sanitizeShortField(e.optString("name"), MAX_META_SHORT_LEN, warn, "episode.name"),
                            overview = sanitizeMultilineField(e.optString("overview"), MAX_META_OVERVIEW_LEN, warn, "episode.overview"),
                            still = e["still"]?.let { mapMetadataImage(it, warn) },
                            airDate = sanitizeShortField(e.optString("airDate"), MAX_META_SHORT_LEN, warn, "episode.airDate"),
                        )
                    }
                    ?.toList()
                    ?: emptyList()
                PluginMetaSeason(
                    season = seasonNum,
                    name = sanitizeShortField(s.optString("name"), MAX_META_SHORT_LEN, warn, "season.name"),
                    poster = s["poster"]?.let { mapMetadataImage(it, warn) },
                    episodes = episodes,
                )
            }
            ?.toList()
            ?: emptyList()

        return PluginMetaDetail(
            id = base.id,
            kind = base.kind,
            title = base.title,
            originalTitle = base.originalTitle,
            year = base.year,
            overview = base.overview,
            poster = base.poster,
            ids = base.ids,
            backdrop = obj["backdrop"]?.let { mapMetadataImage(it, warn) },
            rating = rating,
            genres = genres,
            runtimeMin = runtimeMin,
            people = people,
            seasons = seasons,
        )
    }

    private class TruncationWarnOnce(
        private val logger: PluginLogger?,
        private val method: String,
    ) {
        private var warned = false
        fun record(reason: String) {
            if (warned) return
            warned = true
            logger?.warn("$method payload sanitized: $reason")
        }
    }

    private fun sanitizeShortField(
        raw: String?,
        maxLen: Int,
        warn: TruncationWarnOnce,
        field: String,
    ): String? {
        val cleaned = raw
            ?.replace('\r', ' ')
            ?.replace('\n', ' ')
            ?.replace('\u0000', ' ')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        if (cleaned.length > maxLen) {
            warn.record("$field length ${cleaned.length} exceeded cap $maxLen")
            return cleaned.take(maxLen).trimEnd()
        }
        return cleaned
    }

    private fun sanitizeMultilineField(
        raw: String?,
        maxLen: Int,
        warn: TruncationWarnOnce,
        field: String,
    ): String? {
        val cleaned = raw?.replace('\u0000', ' ')?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (cleaned.length > maxLen) {
            warn.record("$field length ${cleaned.length} exceeded cap $maxLen")
            return cleaned.take(maxLen).trimEnd()
        }
        return cleaned
    }

    private fun mapMetaCandidateOrNull(obj: JsonObject, warn: TruncationWarnOnce): PluginMetaCandidate? {
        val rawId = obj.optString("id")?.trim().orEmpty()
        if (!META_ID_REGEX.matches(rawId)) {
            warn.record("rejected invalid metadata id")
            return null
        }
        val kind = obj.optString("kind")?.trim()?.lowercase(Locale.ROOT)
        if (kind != "movie" && kind != "series") return null
        val title = sanitizeShortField(obj.optString("title"), MAX_META_TITLE_LEN, warn, "title") ?: return null
        val year = obj.optInt("year")?.takeIf { it in 1800..3000 }
        val idsObj = obj["ids"] as? JsonObject
        val rawTmdb = idsObj?.optString("tmdb")?.trim()?.takeIf { it.isNotEmpty() }
        val cleanTmdb = rawTmdb?.takeIf { TMDB_ID_REGEX.matches(it) }
        if (rawTmdb != null && cleanTmdb == null) warn.record("dropped invalid ids.tmdb")
        val rawImdb = idsObj?.optString("imdb")?.trim()?.takeIf { it.isNotEmpty() }
        val cleanImdb = rawImdb?.takeIf { IMDB_ID_REGEX.matches(it) }
        if (rawImdb != null && cleanImdb == null) warn.record("dropped invalid ids.imdb")
        val rawDouban = idsObj?.optString("douban")?.trim()?.takeIf { it.isNotEmpty() }
        val cleanDouban = rawDouban?.takeIf { DOUBAN_ID_REGEX.matches(it) }
        if (rawDouban != null && cleanDouban == null) warn.record("dropped invalid ids.douban")
        val ids = PluginMetaIds(
            tmdb = cleanTmdb,
            imdb = cleanImdb,
            douban = cleanDouban,
        )
        return PluginMetaCandidate(
            id = rawId,
            kind = kind,
            title = title,
            originalTitle = sanitizeShortField(obj.optString("originalTitle"), MAX_META_TITLE_LEN, warn, "originalTitle"),
            year = year,
            overview = sanitizeMultilineField(obj.optString("overview"), MAX_META_OVERVIEW_LEN, warn, "overview"),
            poster = obj["poster"]?.let { mapMetadataImage(it, warn) },
            ids = ids,
        )
    }

    private fun mapShelf(obj: JsonObject): Shelf {
        val id = (obj["id"] as JsonPrimitive).content
        val title = (obj["title"] as JsonPrimitive).content
        val items = (obj["items"] as JsonArray).mapNotNull { mapItemOrNull(it as JsonObject) }
        val style = when (obj.optString("style")) {
            "thumb" -> ShelfStyle.THUMB
            "continue" -> ShelfStyle.CONTINUE
            "hero" -> ShelfStyle.HERO
            "category" -> ShelfStyle.CATEGORY
            else -> ShelfStyle.POSTER
        }
        val more = obj.optString("more")
        return Shelf(
            category = Category(id = more ?: id, title = title, count = items.size),
            items = items,
            style = style,
            moreCategoryId = more,
        )
    }

    /**
     * Maps an Item object, returning `null` if `kind` is unrecognized (§11.2:
     * "`kind` 不认识的条目被丢弃"). Out-of-range numeric fields are ignored.
     */
    private fun mapItemOrNull(obj: JsonObject): Item? {
        val kind = mapKindOrNull((obj["kind"] as JsonPrimitive).content) ?: return null
        val year = obj.optInt("year")?.takeIf { it in 1800..3000 }
        val rating = obj.optFloat("rating")?.takeIf { it.isFinite() && it in 0f..10f }
        val durationMs = obj.optDouble("durationMs")?.takeIf { it.isFinite() && it >= 0.0 }?.toLong()
        val progressMs = obj.optDouble("progressMs")?.takeIf { it.isFinite() && it >= 0.0 }?.toLong()
        val index = obj.optInt("index")?.takeIf { it >= 0 }
        val childCount = obj.optInt("childCount")?.takeIf { it >= 0 }
        val sizeBytes = obj.optDouble("sizeBytes")?.takeIf { it.isFinite() && it >= 0.0 }?.toLong()
        val modifiedAtMs = obj.optDouble("modifiedAtMs")?.takeIf { it.isFinite() && it >= 0.0 }?.toLong()

        return Item(
            id = (obj["id"] as JsonPrimitive).content,
            kind = kind,
            title = (obj["title"] as JsonPrimitive).content,
            poster = obj["poster"]?.let(::mapImage),
            backdrop = obj["backdrop"]?.let(::mapImage),
            year = year,
            overview = obj.optString("overview"),
            rating = rating,
            durationMs = durationMs,
            progressMs = progressMs,
            stereoHint = mapStereo(obj.optString("stereo")),
            subtitle = obj.optString("subtitle"),
            childCount = childCount,
            thumb = obj["thumb"]?.let(::mapImage),
            played = obj.optBoolean("played"),
            favorite = obj.optBoolean("favorite"),
            badges = (obj["badges"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString && p.content.isNotEmpty() }?.content }
                ?: emptyList(),
            parentId = obj.optString("parentId"),
            index = index,
            seasons = (obj["seasons"] as? JsonArray)?.mapNotNull { mapItemOrNull(it as JsonObject) } ?: emptyList(),
            episodes = (obj["episodes"] as? JsonArray)?.mapNotNull { mapItemOrNull(it as JsonObject) } ?: emptyList(),
            related = (obj["related"] as? JsonArray)?.mapNotNull { mapItemOrNull(it as JsonObject) } ?: emptyList(),
            people = (obj["people"] as? JsonArray)?.map { pEl ->
                val p = pEl as JsonObject
                PersonCredit(
                    name = (p["name"] as JsonPrimitive).content,
                    role = p.optString("role"),
                    image = p["image"]?.let(::mapImage),
                    id = p.optString("id"),
                    action = (p["action"] as? JsonObject)?.let(::mapScopedActionOrNull),
                )
            } ?: emptyList(),
            genres = (obj["genres"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString && p.content.isNotEmpty() }?.content }
                ?: emptyList(),
            tags = (obj["tags"] as? JsonArray)?.mapNotNull { tEl ->
                val t = tEl as? JsonObject ?: return@mapNotNull null
                val label = t.optString("label")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                ActionChip(
                    label = label,
                    value = t.optString("value")?.takeIf { it.isNotEmpty() },
                    action = (t["action"] as? JsonObject)?.let(::mapScopedActionOrNull),
                )
            } ?: emptyList(),
            extra = (obj["extra"] as? JsonArray)?.map { eEl ->
                val e = eEl as JsonObject
                ExtraField(
                    label = (e["label"] as JsonPrimitive).content,
                    value = (e["value"] as JsonPrimitive).content,
                    action = (e["action"] as? JsonObject)?.let(::mapScopedActionOrNull),
                )
            } ?: emptyList(),
            sizeBytes = sizeBytes,
            modifiedAtMs = modifiedAtMs,
        )
    }

    private fun mapTrack(obj: JsonObject): MediaTrack {
        val url = (obj["url"] as JsonPrimitive).content
        validateResourceUrl(url)
        val backups = (obj["backupUrls"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?.onEach(::validateResourceUrl)
            ?: emptyList()
        val bw = obj.optDouble("bandwidth")?.takeIf { it.isFinite() && it >= 0.0 }?.toLong() ?: 0L
        return MediaTrack(
            id = (obj["id"] as JsonPrimitive).content,
            url = url,
            backupUrls = backups,
            mime = (obj["mime"] as JsonPrimitive).content,
            codecs = (obj["codecs"] as JsonPrimitive).content,
            bandwidth = bw,
            width = obj.optInt("width")?.takeIf { it > 0 },
            height = obj.optInt("height")?.takeIf { it > 0 },
            frameRate = obj.optDouble("frameRate")?.takeIf { it.isFinite() && it > 0.0 },
            quality = obj.optString("quality"),
            initRange = obj.optString("initRange")?.takeIf { RANGE_REGEX.matches(it) },
            indexRange = obj.optString("indexRange")?.takeIf { RANGE_REGEX.matches(it) },
        )
    }

    /**
     * Maps and validates a plugin [Artwork] URL against §11.3 rules:
     * rejects `file:`, `content:`, `data:`, loopback, link-local, reserved, and
     * disallowed private URLs.
     */
    private fun mapImage(el: JsonElement): Artwork? {
        if (el is JsonNull) return null
        val (url, headers, blurhash) = when (el) {
            is JsonPrimitive -> {
                if (!el.isString || el.content.isBlank()) return null
                Triple(el.content, emptyMap(), null)
            }
            is JsonObject -> {
                val u = el.optString("url") ?: return null
                Triple(u, mapHeaders(el["headers"] as? JsonObject), el.optString("blurhash"))
            }
            else -> return null
        }
        return try {
            networkPolicy.validateResourceUrlPrecheck(url)
            Artwork(url = url, headers = headers, blurhash = blurhash, sourceKind = SourceKind.PLUGIN)
        } catch (e: NetworkPolicyException) {
            logger?.warn("Rejected disallowed image URL: ${e.message}")
            null
        }
    }

    /**
     * Maps and validates an [Artwork] URL returned by the `metadata` capability strictly
     * against `permissions.hosts` (and declared `userHosts`), rejecting any unlisted host,
     * non-http(s) scheme, loopback/link-local/reserved IP, or plaintext public HTTP.
     */
    private fun mapMetadataImage(el: JsonElement, warn: TruncationWarnOnce? = null): Artwork? {
        if (el is JsonNull) return null
        val (url, headers, blurhash) = when (el) {
            is JsonPrimitive -> {
                if (!el.isString || el.content.isBlank()) return null
                Triple(el.content, emptyMap(), null)
            }
            is JsonObject -> {
                val u = el.optString("url") ?: return null
                Triple(
                    u,
                    mapMetadataHeaders(el["headers"] as? JsonObject, warn),
                    el.optString("blurhash")?.take(MAX_META_SHORT_LEN),
                )
            }
            else -> return null
        }
        if (url.length > MAX_META_URL_LEN) {
            warn?.record("dropped oversized metadata image URL (len=${url.length})")
            return null
        }
        return try {
            networkPolicy.validateMetadataImageUrlPrecheck(url)
            Artwork(url = url, headers = headers, blurhash = blurhash, sourceKind = SourceKind.PLUGIN)
        } catch (e: NetworkPolicyException) {
            logger?.warn("Rejected disallowed metadata image URL: ${e.message}")
            null
        }
    }

    private fun mapUserProfile(obj: JsonObject): UserProfile = UserProfile(
        name = (obj["name"] as JsonPrimitive).content,
        avatar = obj["avatar"]?.let(::mapImage),
    )

    private fun mapOption(obj: JsonObject): FilterOption = FilterOption(
        value = (obj["value"] as JsonPrimitive).content,
        label = (obj["label"] as JsonPrimitive).content,
        count = obj.optInt("count")?.takeIf { it >= 0 },
    )

    private fun mapScopedActionOrNull(obj: JsonObject): ScopedBrowseOrSearchAction? {
        val kind = ScopedActionKind.fromWire(obj.optString("kind")) ?: return null
        return ScopedBrowseOrSearchAction(
            kind = kind,
            categoryId = obj.optString("categoryId"),
            title = obj.optString("title")?.takeIf { it.isNotBlank() },
            query = obj.optString("query")?.takeIf { it.isNotBlank() },
            sort = obj.optString("sort")?.takeIf { it.isNotEmpty() },
            filters = mapFilterSelectionMap(obj["filters"] as? JsonObject),
        )
    }

    private fun mapFilterSelection(el: JsonElement?, expectedMulti: Boolean? = null): FilterSelection? {
        if (el == null || el is JsonNull) return null
        return when (el) {
            is JsonPrimitive -> {
                if (!el.isString || el.content.isEmpty()) return null
                if (expectedMulti == true) FilterSelection.Multi(listOf(el.content))
                else FilterSelection.Single(el.content)
            }
            is JsonArray -> {
                val values = el.mapNotNull { item ->
                    (item as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content
                }.distinct()
                if (values.isEmpty()) return null
                if (expectedMulti == false) return null
                FilterSelection.Multi(values)
            }
            else -> null
        }
    }

    private fun mapFilterSelectionMap(obj: JsonObject?): Map<String, FilterSelection> {
        if (obj == null || obj.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, FilterSelection>(obj.size)
        for ((rawKey, el) in obj) {
            val key = rawKey.trim()
            if (key.isEmpty()) continue
            val mapped = mapFilterSelection(el, expectedMulti = null) ?: continue
            out[key] = mapped
        }
        return out
    }

    private fun mapHeaders(obj: JsonObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>(obj.size)
        for ((k, v) in obj) {
            if (v !is JsonPrimitive || v is JsonNull) continue
            val name = k.trim()
            val value = v.content
            if (name.isEmpty() || name.lowercase(Locale.ROOT) in FORBIDDEN_TRANSPORT_HEADERS) continue
            if (containsHeaderControlChars(name) || containsHeaderControlChars(value)) continue
            out[name] = value
        }
        return out
    }

    /**
     * Strict non-credential header whitelist for persisted metadata-plugin artwork:
     * allows ONLY safe presentation/anti-hotlink headers (`Referer`, `User-Agent`, `Accept`,
     * `Accept-Language`) and drops `Host`, `Cookie`, `Authorization`, credentials, and any
     * non-whitelisted header so secrets can never enter Room or leak across requests.
     */
    private fun mapMetadataHeaders(
        obj: JsonObject?,
        warn: TruncationWarnOnce? = null,
    ): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in obj) {
            if (v !is JsonPrimitive || v is JsonNull) continue
            val canonical = SAFE_METADATA_IMAGE_HEADERS[k.trim().lowercase(Locale.ROOT)]
            if (canonical == null) {
                warn?.record("dropped disallowed metadata image header '$k'")
                continue
            }
            val value = v.content.trim()
            if (value.isEmpty() || value.length > MAX_META_SHORT_LEN || containsHeaderControlChars(value)) {
                warn?.record("dropped invalid metadata image header value for '$canonical'")
                continue
            }
            if (canonical == "Referer" && containsUrlUserInfo(value)) {
                warn?.record("dropped Referer header containing credentials")
                continue
            }
            out[canonical] = value
        }
        return out
    }

    private fun containsHeaderControlChars(s: String): Boolean =
        s.any { ch -> ch == '\r' || ch == '\n' || ch == '\u0000' || (ch.code < 0x20 && ch != '\t') || ch.code == 0x7F }

    private fun containsUrlUserInfo(raw: String): Boolean {
        val schemeIdx = raw.indexOf("://")
        if (schemeIdx < 0) return raw.contains('@')
        val authorityStart = schemeIdx + 3
        val authorityEnd = raw.indexOfAny(charArrayOf('/', '?', '#'), authorityStart).let { if (it < 0) raw.length else it }
        return raw.substring(authorityStart, authorityEnd).contains('@')
    }

    private fun parseDanmakuColor(el: JsonElement?): String? {
        if (el == null || el is JsonNull) return null
        val prim = el as? JsonPrimitive ?: return null
        if (prim.isString) {
            val s = prim.content.trim()
            return if (HEX_COLOR_REGEX.matches(s)) {
                if (s.startsWith("#")) s.uppercase(Locale.ROOT) else "#${s.uppercase(Locale.ROOT)}"
            } else {
                null
            }
        }
        // §11.2: accept 0xRRGGBB integer
        val intVal = prim.longOrNull ?: return null
        if (intVal !in 0L..0xFFFFFFL) return null
        return String.format(Locale.US, "#%06X", intVal)
    }

    private fun mapKindOrNull(raw: String): ItemKind? = when (raw) {
        "movie" -> ItemKind.MOVIE
        "series" -> ItemKind.SERIES
        "season" -> ItemKind.SEASON
        "episode" -> ItemKind.EPISODE
        "video" -> ItemKind.VIDEO
        "folder" -> ItemKind.FOLDER
        "live" -> ItemKind.LIVE
        "collection" -> ItemKind.COLLECTION
        "person" -> ItemKind.PERSON
        else -> null
    }

    private fun mapStereo(raw: String?): StereoHint = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "2d", "mono" -> StereoHint.MONO
        "sbs" -> StereoHint.SBS
        "ou" -> StereoHint.OU
        "mvhevc" -> StereoHint.MVHEVC
        "180" -> StereoHint.VR180
        "360" -> StereoHint.VR360
        else -> StereoHint.MONO
    }

    private fun validateLiveDanmakuHost(url: String, provider: String) {
        try {
            networkPolicy.validateLiveDanmakuHostPrecheck(url, provider)
        } catch (e: NetworkPolicyException) {
            logger?.error("Rejected liveDanmaku host by security policy: ${e.message}")
            throw PluginErrorMapper.toException(
                PluginErrorPayload(PluginErrorCode.FORBIDDEN, e.message),
                context = androidContext,
                cause = e,
            )
        }
    }

    private fun validateResourceUrl(url: String) {
        try {
            networkPolicy.validateResourceUrlPrecheck(url)
        } catch (e: NetworkPolicyException) {
            logger?.error("Rejected PlaybackInfo URL by security policy: ${e.message}")
            throw PluginErrorMapper.toException(
                PluginErrorPayload(PluginErrorCode.FORBIDDEN, e.message),
                context = androidContext,
                cause = e,
            )
        }
    }

    private fun requireSchema(defName: String, element: JsonElement) {
        val res = JsonSchemaValidator.validateProtocolType(defName, element)
        if (!res.valid) {
            logger?.error("Plugin returned invalid $defName: ${res.errors.joinToString("; ")}")
            throw PluginErrorMapper.toException(
                PluginErrorPayload(PluginErrorCode.INTERNAL),
                context = androidContext,
            )
        }
    }

    private fun JsonObject.optString(key: String): String? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private fun JsonObject.optBoolean(key: String): Boolean? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.booleanOrNull
    }

    private fun JsonObject.optInt(key: String): Int? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.intOrNull
    }

    private fun JsonObject.optFloat(key: String): Float? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.floatOrNull
    }

    private fun JsonObject.optDouble(key: String): Double? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.doubleOrNull
    }

    companion object {
        const val MAX_DANMAKU_PER_WINDOW = 2_000
        const val MAX_PLAYBACK_CHAPTERS = 500
        const val MAX_META_CANDIDATES = 10
        const val MAX_META_TITLE_LEN = 256
        const val MAX_META_OVERVIEW_LEN = 8_000
        const val MAX_META_SHORT_LEN = 512
        const val MAX_META_URL_LEN = 2_048
        const val MAX_META_PEOPLE = 50
        const val MAX_META_GENRES = 20
        const val MAX_META_SEASONS = 100
        const val MAX_META_EPISODES_PER_SEASON = 500
        private const val MAX_DANMAKU_TIME_MS = 86_400_000.0 * 7.0
        private val RANGE_REGEX = Regex("\\A\\d+-\\d+\\z")
        private val HEX_COLOR_REGEX = Regex("\\A#?[0-9a-fA-F]{6}([0-9a-fA-F]{2})?\\z")
        val META_ID_REGEX = Regex("\\A[A-Za-z0-9._:-]{1,128}\\z")
        val TMDB_ID_REGEX = Regex("\\A\\d{1,16}\\z")
        val IMDB_ID_REGEX = Regex("\\Att\\d{5,10}\\z")
        val DOUBAN_ID_REGEX = Regex("\\A[A-Za-z0-9._:-]{1,64}\\z")
        private val FORBIDDEN_TRANSPORT_HEADERS = setOf(
            "host",
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "content-length",
        )
        private val SAFE_METADATA_IMAGE_HEADERS = mapOf(
            "referer" to "Referer",
            "user-agent" to "User-Agent",
            "accept" to "Accept",
            "accept-language" to "Accept-Language",
        )
    }
}
