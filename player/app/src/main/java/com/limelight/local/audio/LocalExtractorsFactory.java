package com.limelight.local.audio;

import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.TsExtractor;

import com.limelight.local.extractor.HdmvPayloadReaderFactory;
import com.limelight.local.extractor.M2tsExtractor;
import com.limelight.local.extractor.MatroskaAllAudioExtractor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Media3's extractors as local, WebDAV and DLNA playback uses them: the
 * defaults, with two changes to MPEG-TS and one to Matroska.
 *
 * <p>Media3's TsExtractor becomes one with the Blu-ray stream types
 * ({@link HdmvPayloadReaderFactory}): TrueHD, E-AC-3 and DTS-HD under their
 * Blu-ray numbers, and PGS subtitles. DTS under 0x82 (HDMV DTS, which Blu-ray
 * tools and FFmpeg write) was the first of these; Media3 leaves it out because
 * SCTE-27 subtitles share the type, but those are a North American cable
 * thing and DTS soundtracks in .ts files are not.
 *
 * <p>Just before it comes an {@link M2tsExtractor}, for .m2ts and .mts files
 * (192-byte packets), which Media3 does not read at all.
 *
 * <p>Media3's MatroskaExtractor becomes a {@link MatroskaAllAudioExtractor},
 * which lists the audio tracks Media3 cannot read (MLP above all) instead of
 * leaving them out.
 */
@OptIn(markerClass = UnstableApi.class)
public final class LocalExtractorsFactory implements ExtractorsFactory {

    /** Builds everything but the TS and Matroska extractors, whose settings are made here. */
    private final DefaultExtractorsFactory media3 = new DefaultExtractorsFactory();
    // DefaultExtractorsFactory's defaults, mirrored for the extractors built here
    private boolean textTrackTranscodingEnabled = true;
    private SubtitleParser.Factory subtitleParserFactory = new DefaultSubtitleParserFactory();
    private boolean parseHagcMetadata = true;

    private LocalExtractorsFactory() {
    }

    public static LocalExtractorsFactory create() {
        return new LocalExtractorsFactory();
    }

    @Override
    public synchronized LocalExtractorsFactory experimentalSetTextTrackTranscodingEnabled(
            boolean textTrackTranscodingEnabled) {
        this.textTrackTranscodingEnabled = textTrackTranscodingEnabled;
        media3.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled);
        return this;
    }

    @Override
    public synchronized LocalExtractorsFactory setSubtitleParserFactory(
            SubtitleParser.Factory subtitleParserFactory) {
        this.subtitleParserFactory = subtitleParserFactory;
        media3.setSubtitleParserFactory(subtitleParserFactory);
        return this;
    }

    @Override
    public synchronized LocalExtractorsFactory experimentalSetCodecsToParseWithinGopSampleDependencies(
            int codecsToParseWithinGopSampleDependencies) {
        media3.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies);
        return this;
    }

    @Override
    public synchronized LocalExtractorsFactory setParseHagcMetadata(boolean parseHagcMetadata) {
        this.parseHagcMetadata = parseHagcMetadata;
        media3.setParseHagcMetadata(parseHagcMetadata);
        return this;
    }

    @Override
    public synchronized Extractor[] createExtractors() {
        return replace(media3.createExtractors());
    }

    @Override
    public synchronized Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
        return replace(media3.createExtractors(uri, responseHeaders));
    }

    /**
     * Media3's TsExtractor swapped for ours, with the .m2ts one just before it,
     * and its MatroskaExtractor for ours, each in the place Media3 gave it.
     */
    private Extractor[] replace(Extractor[] extractors) {
        List<Extractor> out = new ArrayList<>(extractors.length + 1);
        for (Extractor extractor : extractors) {
            if (extractor instanceof TsExtractor) {
                out.add(new M2tsExtractor(subtitleParserFactory, textTrackTranscodingEnabled));
                out.add(new TsExtractor(
                        TsExtractor.MODE_SINGLE_PMT,
                        textTrackTranscodingEnabled ? 0 : TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                        subtitleParserFactory,
                        new TimestampAdjuster(0),
                        new HdmvPayloadReaderFactory(/* forceHdmv= */ false),
                        TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES));
            } else if (extractor instanceof MatroskaExtractor) {
                out.add(new MatroskaAllAudioExtractor(subtitleParserFactory,
                        (textTrackTranscodingEnabled ? 0 : MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA)
                                | (parseHagcMetadata ? 0 : MatroskaExtractor.FLAG_DISABLE_HAGC_METADATA)));
            } else {
                out.add(extractor);
            }
        }
        return out.toArray(new Extractor[0]);
    }
}
