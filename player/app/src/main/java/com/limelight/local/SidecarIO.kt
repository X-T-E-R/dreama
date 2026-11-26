package com.limelight.local

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.limelight.LimeLog
import java.io.File
import java.util.Locale

/**
 * Shared diagnostic log sanitizer ensuring zero URLs, cookies, or auth tokens ever enter LimeLog (D1).
 */
object DiagnosticLogSanitizer {
    private val URL_RE = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val SECRET_KV_RE = Regex(
        """(?i)\b(token|cookie|set-cookie|authorization|auth|apikey|api_key|key|sig|signature|sess|session|password|secret)\s*[=:]\s*\S+""",
    )
    private val WS_RE = Regex("""[\r\n\t]+""")

    @JvmStatic
    @JvmOverloads
    fun sanitizeMessageHead(raw: String?, maxLen: Int = 80): String {
        if (raw.isNullOrBlank()) return ""
        val noUrls = URL_RE.replace(raw, "<url>")
        val noSecrets = SECRET_KV_RE.replace(noUrls, "$1=<redacted>")
        val collapsed = WS_RE.replace(noSecrets, " ").trim()
        return if (collapsed.length <= maxLen) collapsed else collapsed.substring(0, maxLen) + "..."
    }
}

/** One discovered local sibling subtitle or danmaku file. */
data class LocalSidecarEntry(
    val uriString: String,
    val displayName: String,
    val extension: String,
    val languageSuffix: String?,
)

/**
 * Resolves MediaStore `content://` and `file://` video URIs to real filesystem paths (with
 * `MediaStore.Files` fallback) so same-name local sidecar subtitles (`.srt`/`.ass`/`.ssa`/`.vtt`)
 * and danmaku (`.xml`) work seamlessly for local library videos (S10).
 */
object LocalSidecarResolver {
    private val SUBTITLE_EXTS = setOf("srt", "ass", "ssa", "vtt")

    data class ResolvedLocalVideo(
        val file: File?,
        val relativePath: String?,
        val displayName: String?,
    )

    @JvmStatic
    fun resolveLocalVideo(context: Context, videoUri: Uri): ResolvedLocalVideo {
        val scheme = videoUri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme == "file") {
            val f = videoUri.path?.let { File(it) }
            return ResolvedLocalVideo(file = f, relativePath = null, displayName = f?.name)
        }
        if (scheme != "content") {
            return ResolvedLocalVideo(null, null, null)
        }

        var dataPath: String? = null
        var relPath: String? = null
        var dispName: String? = null

        val cols = if (Build.VERSION.SDK_INT >= 29) {
            arrayOf(
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.DISPLAY_NAME,
            )
        } else {
            arrayOf(
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.DISPLAY_NAME,
            )
        }

        runCatching {
            context.contentResolver.query(videoUri, cols, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (dataIdx >= 0) dataPath = c.getString(dataIdx)
                    val dispIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    if (dispIdx >= 0) dispName = c.getString(dispIdx)
                    if (Build.VERSION.SDK_INT >= 29) {
                        val relIdx = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                        if (relIdx >= 0) relPath = c.getString(relIdx)
                    }
                }
            }
        }

        val resolvedDataPath = dataPath
        val resolvedRelPath = relPath
        val resolvedDispName = dispName
        val resolvedFile = when {
            !resolvedDataPath.isNullOrBlank() -> File(resolvedDataPath)
            !resolvedRelPath.isNullOrBlank() && !resolvedDispName.isNullOrBlank() -> {
                val base = Environment.getExternalStorageDirectory()
                File(File(base, resolvedRelPath), resolvedDispName)
            }
            else -> {
                val rawPath = videoUri.path
                if (!rawPath.isNullOrBlank() && File(rawPath).exists()) File(rawPath) else null
            }
        }
        return ResolvedLocalVideo(
            file = resolvedFile,
            relativePath = relPath,
            displayName = dispName ?: resolvedFile?.name,
        )
    }

    @JvmStatic
    fun discoverSiblingSubtitles(context: Context, videoUri: Uri): List<LocalSidecarEntry> {
        val resolved = resolveLocalVideo(context, videoUri)
        val fileMatches = resolved.file?.let { discoverSubtitlesInDirectory(it) }.orEmpty()
        if (fileMatches.isNotEmpty()) {
            return fileMatches
        }
        if (videoUri.scheme.equals("content", ignoreCase = true)) {
            val msMatches = queryMediaStoreSiblings(context, resolved, SUBTITLE_EXTS, allowLangSuffix = true)
            if (msMatches.isNotEmpty()) {
                return msMatches
            }
            if (Build.VERSION.SDK_INT >= 30 && resolved.file != null) {
                LimeLog.info(
                    "depth3d: local sidecar subtitle scan found 0 readable siblings " +
                        "(Android 11+ Scoped Storage may restrict non-media siblings without all-files access)",
                )
            }
        }
        return emptyList()
    }

    @JvmStatic
    fun findSiblingDanmakuXmlUri(context: Context, videoUri: Uri): String? {
        val resolved = resolveLocalVideo(context, videoUri)
        val videoFile = resolved.file
        if (videoFile != null) {
            val parent = videoFile.parentFile
            val stem = videoFile.name.substringBeforeLast('.', "")
            if (parent != null && stem.isNotEmpty()) {
                val exact = File(parent, "$stem.xml")
                if (exact.isFile && exact.canRead()) {
                    return Uri.fromFile(exact).toString()
                }
                val siblings = parent.listFiles()
                if (siblings != null) {
                    val match = siblings.firstOrNull { f ->
                        f.isFile && f.canRead() && f.name.equals("$stem.xml", ignoreCase = true)
                    }
                    if (match != null) {
                        return Uri.fromFile(match).toString()
                    }
                }
            }
        }
        if (videoUri.scheme.equals("content", ignoreCase = true)) {
            val msMatch = queryMediaStoreSiblings(context, resolved, setOf("xml"), allowLangSuffix = false)
                .firstOrNull()
            if (msMatch != null) {
                return msMatch.uriString
            }
        }
        return null
    }

    internal fun discoverSubtitlesInDirectory(videoFile: File): List<LocalSidecarEntry> {
        val parent = videoFile.parentFile ?: return emptyList()
        val stem = videoFile.name.substringBeforeLast('.', "")
        if (stem.isEmpty()) return emptyList()
        val siblings = parent.listFiles() ?: return emptyList()
        return siblings.mapNotNull { f ->
            if (!f.isFile || !f.canRead()) return@mapNotNull null
            matchSidecarFileName(f.name, stem, SUBTITLE_EXTS, allowLangSuffix = true)?.let { (ext, lang) ->
                LocalSidecarEntry(
                    uriString = Uri.fromFile(f).toString(),
                    displayName = f.name,
                    extension = ext,
                    languageSuffix = lang,
                )
            }
        }.sortedBy { it.displayName.lowercase(Locale.US) }
    }

    internal fun matchSidecarFileName(
        fileName: String,
        videoStem: String,
        allowedExts: Set<String>,
        allowLangSuffix: Boolean,
    ): Pair<String, String?>? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot >= fileName.length - 1) return null
        val ext = fileName.substring(dot + 1).lowercase(Locale.US)
        if (ext !in allowedExts) return null
        val base = fileName.substring(0, dot)
        if (base.equals(videoStem, ignoreCase = true)) {
            return ext to null
        }
        if (allowLangSuffix &&
            base.startsWith("$videoStem.", ignoreCase = true) &&
            base.length > videoStem.length + 1
        ) {
            return ext to base.substring(videoStem.length + 1)
        }
        return null
    }

    private fun queryMediaStoreSiblings(
        context: Context,
        resolved: ResolvedLocalVideo,
        allowedExts: Set<String>,
        allowLangSuffix: Boolean,
    ): List<LocalSidecarEntry> {
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        val relPath = resolved.relativePath?.takeIf { it.isNotBlank() } ?: return emptyList()
        val dispName = resolved.displayName?.takeIf { it.isNotBlank() } ?: return emptyList()
        val stem = dispName.substringBeforeLast('.', "")
        if (stem.isEmpty()) return emptyList()

        val filesUri = MediaStore.Files.getContentUri("external")
        val cols = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
        )
        val out = ArrayList<LocalSidecarEntry>()
        runCatching {
            context.contentResolver.query(
                filesUri,
                cols,
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf(relPath),
                null,
            )?.use { c ->
                val idIdx = c.getColumnIndex(MediaStore.Files.FileColumns._ID)
                val nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (idIdx < 0 || nameIdx < 0) return@use
                while (c.moveToNext()) {
                    val id = c.getLong(idIdx)
                    val name = c.getString(nameIdx) ?: continue
                    val matched = matchSidecarFileName(name, stem, allowedExts, allowLangSuffix) ?: continue
                    val itemUri = ContentUris.withAppendedId(filesUri, id)
                    out.add(
                        LocalSidecarEntry(
                            uriString = itemUri.toString(),
                            displayName = name,
                            extension = matched.first,
                            languageSuffix = matched.second,
                        ),
                    )
                }
            }
        }
        return out.sortedBy { it.displayName.lowercase(Locale.US) }
    }
}
