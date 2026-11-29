package com.limelight.local

import com.limelight.local.media.CodecNames
import com.limelight.local.subtitle.ExternalSubtitleDescriptor
import com.limelight.local.subtitle.SubtitleDefaultLang
import java.util.Locale

/** Localized labels for track formatting, injected from Android string resources. */
data class TrackLabelStrings(
    val subtitleOrdinalFmt: String = "字幕 %1\$d",
    val audioOrdinalFmt: String = "音轨 %1\$d",
    val langZhHant: String = "繁體中文",
    val langZhHans: String = "简体中文",
    val langEn: String = "英语",
    val langJa: String = "日语",
    val langKo: String = "韩语",
    val langFr: String = "法语",
    val langDe: String = "德语",
    val langEs: String = "西班牙语",
    val langRu: String = "俄语",
    val unsupportedSuffix: String = "不支持",
)

/** Pure metadata snapshot extracted from an ExoPlayer Tracks.Group entry (100% JVM-testable). */
data class RawTrackInfo(
    val groupIndex: Int,
    val trackIndex: Int,
    val formatId: String?,
    val language: String?,
    val label: String?,
    val sampleMimeType: String?,
    val channelCount: Int = 0,
    val isSelected: Boolean = false,
    val isDefaultFlag: Boolean = false,
    val isSupported: Boolean = true,
)

/** Result of transforming raw ExoPlayer tracks into stable-ID palette tracks + natural defaults. */
data class BuiltTrackSnapshot(
    val subtitles: List<PaletteSubtitleTrack>,
    val audios: List<PaletteAudioTrack>,
    val naturalDefaultSubId: String,
    val naturalDefaultAudId: String?,
)

/** Pure declarative instruction for updating ExoPlayer DefaultTrackSelector parameters. */
data class TrackSelectorPlan(
    val resetAll: Boolean,
    val disableText: Boolean,
    val textOverrideGroup: Int,
    val textOverrideTrack: Int,
    val audioOverrideGroup: Int,
    val audioOverrideTrack: Int,
)

/**
 * Pure JVM-testable track identity, formatting, single-capture default logic, and
 * ExoPlayer track-selector planner for the VR Quick Palette (G2 review #2, #3, #5, #7).
 */
object PaletteTrackManager {
    private const val MIME_PGS = "application/pgs"
    private const val MIME_VOBSUB = "application/vobsub"
    private const val MIME_DVBSUBS = "application/dvbsubs"

    @JvmStatic
    fun isBitmapSubtitleMime(mime: String?): Boolean {
        if (mime == null) return false
        return mime == MIME_PGS || mime == MIME_VOBSUB || mime == MIME_DVBSUBS || mime.startsWith("image/")
    }

    @JvmStatic
    fun friendlyLanguageName(code: String?, strings: TrackLabelStrings): String {
        val trimmed = code?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("und", ignoreCase = true)) return ""
        val c = trimmed.lowercase(Locale.US)
        if (c.startsWith("zh-tw") || c.startsWith("zh-hk") || c.startsWith("zh-hant") || c == "cht") {
            return strings.langZhHant
        }
        if (c.startsWith("zh") || c == "chi" || c == "zho" || c == "chs") {
            return strings.langZhHans
        }
        if (c.startsWith("en") || c == "eng") return strings.langEn
        if (c.startsWith("ja") || c == "jpn") return strings.langJa
        if (c.startsWith("ko") || c == "kor") return strings.langKo
        if (c.startsWith("fr") || c == "fra" || c == "fre") return strings.langFr
        if (c.startsWith("de") || c == "deu" || c == "ger") return strings.langDe
        if (c.startsWith("es") || c == "spa") return strings.langEs
        if (c.startsWith("ru") || c == "rus") return strings.langRu
        return trimmed
    }

    @JvmStatic
    fun formatSubtitleLabel(raw: RawTrackInfo, ordinal: Int, strings: TrackLabelStrings): String {
        val lang = friendlyLanguageName(raw.language, strings)
        val label = raw.label?.trim().orEmpty()
        if (label.isNotEmpty() && lang.isNotEmpty() && !label.contains(lang)) {
            return "$lang · $label"
        }
        if (label.isNotEmpty()) return label
        if (lang.isNotEmpty()) return lang
        return String.format(Locale.getDefault(), strings.subtitleOrdinalFmt, ordinal)
    }

    @JvmStatic
    fun formatAudioLabel(raw: RawTrackInfo, ordinal: Int, strings: TrackLabelStrings): String {
        val lang = friendlyLanguageName(raw.language, strings)
        val label = raw.label?.trim().orEmpty()
        val base = when {
            label.isNotEmpty() -> label
            lang.isNotEmpty() -> lang
            else -> String.format(Locale.getDefault(), strings.audioOrdinalFmt, ordinal)
        }
        // "英语 · DTS-HD 7.1": the codec and layout, unless the track's own name says them
        val codec = CodecNames.audio(raw.sampleMimeType).orEmpty()
        val ch = CodecNames.channels(raw.channelCount)
        val what = listOf(codec, ch)
            .filter { it.isNotEmpty() && !base.contains(it, ignoreCase = true) }
            .joinToString(" ")
        val named = if (what.isNotEmpty()) "$base · $what" else base
        return if (!raw.isSupported && !named.contains(strings.unsupportedSuffix)) {
            "$named (${strings.unsupportedSuffix})"
        } else {
            named
        }
    }

    /**
     * Strips Media3 `MergingMediaSource`'s leading `"<childIndex>:"` prefix (e.g. `"1:sub_zh"` ->
     * `"sub_zh"`) so persisted track IDs stay matched even when sidecar subtitle order changes.
     * Plain numeric IDs without a colon (e.g. MKV track `"2"`) are preserved unchanged.
     */
    @JvmStatic
    fun normalizeFormatId(rawId: String?): String {
        val s = rawId?.trim().orEmpty()
        if (s.isEmpty()) return ""
        val colon = s.indexOf(':')
        if (colon > 0) {
            var allDigits = true
            for (i in 0 until colon) {
                if (s[i] !in '0'..'9') {
                    allDigits = false
                    break
                }
            }
            if (allDigits) {
                return s.substring(colon + 1)
            }
        }
        return s
    }

    /**
     * Normalizes a previously persisted track ID whose `id=` segment may still carry a legacy
     * Media3 `"<childIndex>:"` prefix, enabling seamless matching across upgrades.
     */
    @JvmStatic
    fun normalizeLegacyTrackId(trackId: String?): String? {
        if (trackId == null) return null
        val marker = "|id="
        val start = trackId.indexOf(marker)
        if (start < 0) return trackId
        val valStart = start + marker.length
        val valEnd = trackId.indexOf("|lang=", valStart)
        if (valEnd < 0) return trackId
        val rawFmtId = trackId.substring(valStart, valEnd)
        val norm = normalizeFormatId(rawFmtId)
        if (norm == rawFmtId) return trackId
        return trackId.substring(0, valStart) + norm + trackId.substring(valEnd)
    }

    /**
     * Resolves the initial stereo source format synchronously BEFORE `ExoPlayer.prepare()` so a
     * plugin SBS/OU hint immediately suppresses unnecessary depth-model startup unless the user
     * explicitly persisted an AUTO override for this video.
     */
    @JvmStatic
    fun resolveInitialSourceFormat(
        savedVideoOverride: StereoSourceFormat?,
        pluginHint: StereoSourceFormat,
    ): StereoSourceFormat = savedVideoOverride ?: pluginHint

    /**
     * Builds a stable track identifier based on `Format.id` (stripped of Media3's `childIndex:`
     * prefix) + `language` + `label` (plus audio channel count), disambiguating identical metadata
     * via occurrence ordinal. Falls back to group/track indices ONLY when all metadata fields are empty.
     */
    @JvmStatic
    fun buildStableTrackId(kind: String, raw: RawTrackInfo, duplicateOrdinal: Int): String {
        val fmtId = normalizeFormatId(raw.formatId)
        val lang = raw.language?.trim()?.lowercase(Locale.US).orEmpty()
        val lbl = raw.label?.trim().orEmpty()
        if (fmtId.isEmpty() && lang.isEmpty() && lbl.isEmpty()) {
            return "$kind|idx:${raw.groupIndex}:${raw.trackIndex}"
        }
        val base = buildString {
            append(kind)
            append("|id=").append(fmtId)
            append("|lang=").append(lang)
            append("|lbl=").append(lbl)
            if (kind == "aud" && raw.channelCount > 0) {
                append("|ch=").append(raw.channelCount)
            }
        }
        return if (duplicateOrdinal > 0) "$base#$duplicateOrdinal" else base
    }

    /**
     * Builds stable-ID subtitle/audio track lists and extracts the natural default track IDs.
     * Note: callers must capture defaults ONCE per media item (before applying user overrides),
     * while still calling [buildTracks] on later `onTracksChanged` callbacks to refresh group indices.
     */
    @JvmStatic
    fun buildTracks(
        rawSubtitles: List<RawTrackInfo>,
        rawAudios: List<RawTrackInfo>,
        strings: TrackLabelStrings = TrackLabelStrings(),
    ): BuiltTrackSnapshot {
        val subSeen = HashMap<String, Int>()
        val subs = ArrayList<PaletteSubtitleTrack>(rawSubtitles.size)
        var selectedSubId: String? = null
        var flagDefaultSubId: String? = null
        for (raw in rawSubtitles) {
            val baseKey = buildStableTrackId("sub", raw, 0)
            val dup = subSeen[baseKey] ?: 0
            subSeen[baseKey] = dup + 1
            val id = if (dup == 0) baseKey else buildStableTrackId("sub", raw, dup)
            val bitmap = isBitmapSubtitleMime(raw.sampleMimeType)
            val unsupported = !raw.isSupported
            val baseLabel = formatSubtitleLabel(raw, subs.size + 1, strings)
            val label = if (unsupported && !baseLabel.contains(strings.unsupportedSuffix)) {
                "$baseLabel (${strings.unsupportedSuffix})"
            } else {
                baseLabel
            }
            subs.add(
                PaletteSubtitleTrack(
                    id = id,
                    label = label,
                    isBitmap = bitmap,
                    groupIndex = raw.groupIndex,
                    trackIndex = raw.trackIndex,
                    isExternal = false,
                    isUnsupported = unsupported,
                    language = raw.language,
                ),
            )
            if (!unsupported) {
                if (raw.isSelected && selectedSubId == null) selectedSubId = id
                if (raw.isDefaultFlag && flagDefaultSubId == null) flagDefaultSubId = id
            }
        }

        val audSeen = HashMap<String, Int>()
        val auds = ArrayList<PaletteAudioTrack>(rawAudios.size)
        var selectedAudId: String? = null
        var flagDefaultAudId: String? = null
        for (raw in rawAudios) {
            val baseKey = buildStableTrackId("aud", raw, 0)
            val dup = audSeen[baseKey] ?: 0
            audSeen[baseKey] = dup + 1
            val id = if (dup == 0) baseKey else buildStableTrackId("aud", raw, dup)
            val label = formatAudioLabel(raw, auds.size + 1, strings)
            val unsupported = !raw.isSupported
            auds.add(PaletteAudioTrack(id, label, raw.groupIndex, raw.trackIndex, unsupported))
            // Never the default while a playable track exists: it would play silence
            if (!unsupported) {
                if (raw.isSelected && selectedAudId == null) selectedAudId = id
                if (raw.isDefaultFlag && flagDefaultAudId == null) flagDefaultAudId = id
            }
        }

        val naturalSub = selectedSubId ?: flagDefaultSubId ?: PaletteController.SUBTITLE_OFF_ID
        val naturalAud = selectedAudId ?: flagDefaultAudId
            ?: auds.firstOrNull { !it.isUnsupported }?.id ?: auds.firstOrNull()?.id
        return BuiltTrackSnapshot(
            subtitles = subs,
            audios = auds,
            naturalDefaultSubId = naturalSub,
            naturalDefaultAudId = naturalAud,
        )
    }

    /** Returns true if a track's language tag matches the user's [SubtitleDefaultLang] preference. */
    @JvmStatic
    fun matchesPreferredLanguage(trackLang: String?, pref: SubtitleDefaultLang): Boolean {
        if (pref == SubtitleDefaultLang.OFF) return false
        val code = trackLang?.trim()?.lowercase(Locale.US).orEmpty()
        if (code.isEmpty() || code == "und") return false
        val isZhHant = code.startsWith("zh-tw") || code.startsWith("zh-hk") ||
            code.startsWith("zh-mo") || code.startsWith("zh-hant") || code == "cht"
        val isZhHans = !isZhHant && (code.startsWith("zh") || code == "chi" || code == "zho" || code == "chs")
        return when (pref) {
            SubtitleDefaultLang.ZH_HANS -> isZhHans
            SubtitleDefaultLang.ZH_HANT -> isZhHant
            SubtitleDefaultLang.EN -> code.startsWith("en") || code == "eng"
            SubtitleDefaultLang.JA -> code.startsWith("ja") || code == "jpn"
            SubtitleDefaultLang.SYSTEM -> {
                val sys = Locale.getDefault()
                val sysLang = sys.language.lowercase(Locale.US)
                val sysCountry = sys.country.uppercase(Locale.US)
                when {
                    sysLang == "zh" && (sysCountry == "TW" || sysCountry == "HK" || sysCountry == "MO") -> isZhHant
                    sysLang == "zh" -> isZhHans
                    sysLang.isNotEmpty() -> code.startsWith(sysLang)
                    else -> isZhHans
                }
            }
            SubtitleDefaultLang.OFF -> false
        }
    }

    /**
     * Merges embedded ExoPlayer tracks with decoupled external plugin/sidecar subtitles and picks
     * the natural default honoring [preferredLang] (never defaulting to an unsupported track).
     */
    @JvmStatic
    @JvmOverloads
    fun mergeWithExternalSubtitles(
        embedded: BuiltTrackSnapshot,
        externals: List<ExternalSubtitleDescriptor>,
        preferredLang: SubtitleDefaultLang = SubtitleDefaultLang.SYSTEM,
        strings: TrackLabelStrings = TrackLabelStrings(),
    ): BuiltTrackSnapshot {
        val merged = ArrayList<PaletteSubtitleTrack>(embedded.subtitles.size + externals.size)
        val seenIds = HashSet<String>(embedded.subtitles.size + externals.size)
        for (t in embedded.subtitles) {
            if (seenIds.add(t.id)) merged.add(t)
        }
        for (ext in externals) {
            if (!seenIds.add(ext.id)) continue
            val raw = RawTrackInfo(
                groupIndex = -1,
                trackIndex = -1,
                formatId = ext.id,
                language = ext.language,
                label = ext.label,
                sampleMimeType = null,
                isDefaultFlag = ext.isDefault,
            )
            val displayLabel = formatSubtitleLabel(raw, merged.size + 1, strings)
            merged.add(
                PaletteSubtitleTrack(
                    id = ext.id,
                    label = displayLabel,
                    isBitmap = false,
                    groupIndex = -1,
                    trackIndex = -1,
                    isExternal = true,
                    isUnsupported = false,
                    language = ext.language,
                ),
            )
        }

        val supported = merged.filter { !it.isUnsupported }
        val naturalSub = when {
            preferredLang == SubtitleDefaultLang.OFF -> PaletteController.SUBTITLE_OFF_ID
            supported.isEmpty() -> PaletteController.SUBTITLE_OFF_ID
            else -> {
                val embeddedDef = supported.firstOrNull { !it.isExternal && it.id == embedded.naturalDefaultSubId }
                val matchingExtDefault = externals.firstOrNull { ext ->
                    ext.isDefault && matchesPreferredLanguage(ext.language, preferredLang)
                }?.let { ext -> supported.firstOrNull { it.id == ext.id } }
                val matchingAny = supported.firstOrNull { matchesPreferredLanguage(it.language, preferredLang) }
                val extDefault = externals.firstOrNull { it.isDefault }?.let { ext ->
                    supported.firstOrNull { it.id == ext.id }
                }
                when {
                    embeddedDef != null && matchesPreferredLanguage(embeddedDef.language, preferredLang) -> embeddedDef.id
                    matchingExtDefault != null -> matchingExtDefault.id
                    matchingAny != null -> matchingAny.id
                    embeddedDef != null -> embeddedDef.id
                    extDefault != null -> extDefault.id
                    externals.isNotEmpty() -> supported.firstOrNull { it.isExternal }?.id ?: PaletteController.SUBTITLE_OFF_ID
                    else -> PaletteController.SUBTITLE_OFF_ID
                }
            }
        }
        return BuiltTrackSnapshot(
            subtitles = merged,
            audios = embedded.audios,
            naturalDefaultSubId = naturalSub,
            naturalDefaultAudId = embedded.naturalDefaultAudId,
        )
    }

    /** Plan applied before loading every new media item so disabled subtitles never leak across videos. */
    @JvmStatic
    fun planNewItemReset(): TrackSelectorPlan = TrackSelectorPlan(
        resetAll = true,
        disableText = false,
        textOverrideGroup = -1,
        textOverrideTrack = -1,
        audioOverrideGroup = -1,
        audioOverrideTrack = -1,
    )

    /** Computes ExoPlayer DefaultTrackSelector override instructions from current palette selection. */
    @JvmStatic
    fun planSelection(
        hasSubtitles: Boolean,
        selectedSubtitle: PaletteSubtitleTrack?,
        selectedAudio: PaletteAudioTrack?,
    ): TrackSelectorPlan {
        // External or unsupported tracks disable ExoPlayer's internal text track so only the VR
        // external renderer drives subtitle output (and never shows conflicting embedded cues).
        val useEmbeddedText = hasSubtitles && selectedSubtitle != null &&
            !selectedSubtitle.isExternal && !selectedSubtitle.isUnsupported &&
            selectedSubtitle.groupIndex >= 0 && selectedSubtitle.trackIndex >= 0
        val disableText = hasSubtitles && !useEmbeddedText
        val textG = if (useEmbeddedText) selectedSubtitle.groupIndex else -1
        val textT = if (useEmbeddedText) selectedSubtitle.trackIndex else -1
        // An unsupported audio track is never handed to the player (no renderer would take
        // it, or one would fail on it): whatever played before keeps playing
        val playableAudio = selectedAudio?.takeIf { !it.isUnsupported }
        val audG = playableAudio?.groupIndex ?: -1
        val audT = playableAudio?.trackIndex ?: -1
        return TrackSelectorPlan(
            resetAll = false,
            disableText = disableText,
            textOverrideGroup = textG,
            textOverrideTrack = textT,
            audioOverrideGroup = audG,
            audioOverrideTrack = audT,
        )
    }

    /**
     * Splits the full single-line gesture hint string on '：' (or ':') into two lines for the
     * 1024x160 VR Toast card so neither line is truncated or ellipsized.
     */
    @JvmStatic
    fun splitGestureHintForToast(fullHint: String): Array<String?> {
        val sepIdx = fullHint.indexOf('：').let { if (it >= 0) it else fullHint.indexOf(':') }
        if (sepIdx <= 0 || sepIdx >= fullHint.length - 1) {
            return arrayOf(fullHint, null)
        }
        val line1 = fullHint.substring(0, sepIdx).trim()
        val line2 = fullHint.substring(sepIdx + 1).trim()
        return arrayOf(line1, line2.ifEmpty { null })
    }
}
