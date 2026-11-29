package com.limelight.local.smb

import com.limelight.LimeLog
import com.limelight.local.DiagnosticLogSanitizer
import com.limelight.local.LocalSidecarEntry
import com.limelight.local.LocalSidecarResolver
import java.io.InterruptedIOException
import java.util.Locale

/**
 * Same-name subtitles next to a video on a share (`电影.srt`, `电影.zh-CN.ass`), found with one
 * listing of the video's folder instead of an open per candidate extension. The entries carry
 * `smb://` URLs that [SmbFs.openStream] opens with the source's saved credentials.
 */
object SmbSidecars {
    private val SUBTITLE_EXTS = setOf("srt", "ass", "ssa", "vtt")

    @JvmStatic
    fun discoverSubtitles(store: SmbStore, videoUrl: String?): List<LocalSidecarEntry> =
        discoverSubtitles(videoUrl, store::resolve) { cfg, dir -> SmbFs.list(cfg, dir) }

    fun discoverSubtitles(
        videoUrl: String?,
        resolve: (SmbPaths.Parsed) -> SmbServerConfig?,
        lister: (SmbServerConfig, String) -> List<SmbEntry>,
    ): List<LocalSidecarEntry> {
        val parsed = SmbPaths.parse(videoUrl) ?: return emptyList()
        val cfg = resolve(parsed) ?: return emptyList()
        val videoName = SmbPaths.name(parsed.path)
        val stem = videoName.substringBeforeLast('.', "")
        if (stem.isEmpty()) return emptyList()
        val siblings = try {
            lister(cfg, SmbPaths.parent(parsed.path))
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            // A missing subtitle must never get in the way of the film
            val safe = DiagnosticLogSanitizer.sanitizeMessageHead(e.message)
            LimeLog.info("depth3d: smb sidecar listing failed: ${e.javaClass.simpleName}: $safe")
            return emptyList()
        }
        return siblings.mapNotNull { entry ->
            if (entry.dir) return@mapNotNull null
            val (ext, lang) = LocalSidecarResolver.matchSidecarFileName(entry.name, stem, SUBTITLE_EXTS, allowLangSuffix = true)
                ?: return@mapNotNull null
            LocalSidecarEntry(
                uriString = SmbPaths.toUrl(cfg.id, cfg.host, cfg.port, cfg.share, entry.path),
                displayName = entry.name,
                extension = ext,
                languageSuffix = lang,
            )
        }.sortedBy { it.displayName.lowercase(Locale.US) }
    }
}
