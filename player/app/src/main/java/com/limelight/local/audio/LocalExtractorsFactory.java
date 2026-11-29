package com.limelight.local.audio;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;

/**
 * Media3's extractors as local, WebDAV and DLNA playback uses them: the
 * defaults, plus DTS in MPEG-TS under stream type 0x82 (HDMV DTS, which
 * Blu-ray tools and FFmpeg write), which Media3 otherwise leaves out because
 * SCTE-27 subtitles share the type. Those subtitles are a North American
 * cable thing; DTS soundtracks in .ts files are not.
 */
@OptIn(markerClass = UnstableApi.class)
public final class LocalExtractorsFactory {

    private LocalExtractorsFactory() {
    }

    public static DefaultExtractorsFactory create() {
        return new DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS);
    }
}
