package com.limelight.local

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import com.limelight.LimeLog
import com.limelight.local.plugin.PluginLogger
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/**
 * Thread-safe cancellation token bridging coroutine cancellation / wall-clock deadlines to
 * blocking network handles (`HttpURLConnection.disconnect()` and `InputStream.close()`) so
 * stalled probes and slow-drip body reads abort immediately (T1).
 */
class SidecarCancelToken {
    private val lock = Any()
    private var cancelled = false
    private val handles = ArrayList<Closeable>(2)

    val isCancelled: Boolean
        get() = synchronized(lock) { cancelled }

    fun register(handle: Closeable) {
        val closeNow: Boolean
        synchronized(lock) {
            closeNow = cancelled
            if (!closeNow) {
                handles.add(handle)
            }
        }
        if (closeNow) {
            runCatching { handle.close() }
        }
    }

    fun unregister(handle: Closeable) {
        synchronized(lock) { handles.remove(handle) }
    }

    fun cancel() {
        val toClose: List<Closeable>
        synchronized(lock) {
            if (cancelled) return
            cancelled = true
            toClose = handles.toList()
            handles.clear()
        }
        for (h in toClose) {
            runCatching { h.close() }
        }
    }
}

/**
 * Marker interface for an [java.io.InputStream] whose underlying transport socket is already
 * wired to a [SidecarCancelToken] (e.g. via `HttpURLConnection.disconnect()`), so the token
 * tears down the connection without contending on synchronized stream locks.
 */
interface CancelTokenManagedStream

/**
 * Shared diagnostic log sanitizer ensuring zero URLs (with or without scheme), cookies, auth
 * headers, query secrets, or raw plugin track IDs ever enter LimeLog (N1 / D1).
 */
object DiagnosticLogSanitizer {
    private const val SECRET_KEY_STEM =
        "(?:key|token|sig|sign|sess|jct|csrf|auth|pass|secret|pwd|cookie|w_rid|dedeuserid|buvid\\w*)"

    // 1. Redact everything after Cookie / Set-Cookie / Authorization to end of line
    private val HEADER_LINE_SECRET_RE = Regex(
        """(?i)(?<![A-Za-z0-9_-])((?:set-)?cookie|authorization)\s*[:=][^\r\n]*""",
    )
    // 2. Strip full http(s) URLs
    private val FULL_URL_RE = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    // 3. Strip scheme-less user:pass@host credentials (F2)
    private val USERINFO_HOST_RE = Regex(
        """(?i)(?<![A-Za-z0-9._-])[^\s:/@"'<>]+:[^\s/@"'<>]+@[a-z0-9.-]+(?::\d{1,5})?(?:/[^\s"'<>]*)?""",
    )
    // 4. Strip scheme-less host/path URLs (e.g. api.bilibili.com/x/v2/dm?access_key=...)
    private val SCHEMELESS_URL_RE = Regex(
        """(?i)(?<![A-Za-z0-9@._-])(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+)(?::\d{1,5})?/[^\s"'<>]*""",
    )
    // 5. Redact query/semicolon secret params regardless of underscore prefix/suffix (including w_rid, DedeUserID, buvid3)
    private val QUERY_SECRET_RE = Regex(
        """(?i)([?&;]\w*$SECRET_KEY_STEM\w*=)[^&#;\s"'<>]+""",
    )
    // 6. Redact remaining standalone secret key=value / key: value tokens (supports single/double quoted keys & values, F2)
    private val KV_SECRET_RE = Regex(
        """(?i)(?<![A-Za-z0-9])(["']?[\w-]*$SECRET_KEY_STEM[\w-]*["']?\s*[:=]\s*(?:(?:bearer|basic)\s+)?["']?)[^\s&;,"'}\]\r\n]+""",
    )
    // 7. Redact bare Bearer / Basic auth tokens outside Authorization headers (F2)
    private val BARE_AUTH_SCHEME_RE = Regex(
        """(?i)(?<![A-Za-z0-9_-])(bearer|basic)\s+[^\s&;,"'}\]\r\n]+""",
    )
    private val WS_RE = Regex("""[\r\n\t]+""")

    private fun percentDecodeOnce(input: String): String {
        if (input.indexOf('%') < 0) return input
        val n = input.length
        val sb = StringBuilder(n)
        var i = 0
        while (i < n) {
            val c = input[i]
            if (c == '%' && i + 2 < n) {
                val hi = Character.digit(input[i + 1], 16)
                val lo = Character.digit(input[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    val b = (hi shl 4) or lo
                    if (b in 0x20..0x7E) {
                        sb.append(b.toChar())
                        i += 3
                        continue
                    }
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    @JvmStatic
    @JvmOverloads
    fun sanitizeMessageHead(
        raw: String?,
        maxLen: Int = 80,
        knownSecrets: Collection<String> = emptyList(),
    ): String {
        if (raw.isNullOrBlank()) return ""
        var out = PluginLogger.redact(raw, knownSecrets)
        out = percentDecodeOnce(out)
        out = HEADER_LINE_SECRET_RE.replace(out, "$1=<redacted>")
        out = FULL_URL_RE.replace(out, "<url>")
        out = USERINFO_HOST_RE.replace(out, "<redacted>@<host>")
        out = SCHEMELESS_URL_RE.replace(out, "<url>")
        out = QUERY_SECRET_RE.replace(out, "$1<redacted>")
        out = KV_SECRET_RE.replace(out, "$1<redacted>")
        out = BARE_AUTH_SCHEME_RE.replace(out, "$1 <redacted>")
        val collapsed = WS_RE.replace(out, " ").trim()
        return if (collapsed.length <= maxLen) collapsed else collapsed.substring(0, maxLen) + "..."
    }

    /**
     * Produces a safe, deterministic short hash tag for a subtitle track ID so plugin-provided
     * IDs (which might embed URLs, paths, or tokens) are never logged verbatim (N1).
     */
    @JvmStatic
    fun trackLogTag(trackId: String?): String {
        if (trackId.isNullOrBlank()) return "off"
        val digest = MessageDigest.getInstance("SHA-256").digest(trackId.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(10).append('#')
        for (i in 0 until 4) {
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX_CHARS[b ushr 4]).append(HEX_CHARS[b and 0x0F])
        }
        return sb.toString()
    }

    private const val HEX_CHARS = "0123456789abcdef"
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
        // Compared in NFC: a name written from macOS (or over SMB from it) spells 'é' or 'が' as
        // a base letter plus a combining mark, the same title typed elsewhere as one character.
        // Names already in NFC (every ASCII name among them) come back unchanged.
        val name = nfc(fileName)
        val stem = nfc(videoStem)
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot >= name.length - 1) return null
        val ext = name.substring(dot + 1).lowercase(Locale.US)
        if (ext !in allowedExts) return null
        val base = name.substring(0, dot)
        if (base.equals(stem, ignoreCase = true)) {
            return ext to null
        }
        if (allowLangSuffix &&
            base.startsWith("$stem.", ignoreCase = true) &&
            base.length > stem.length + 1
        ) {
            return ext to base.substring(stem.length + 1)
        }
        return null
    }

    private fun nfc(s: String): String =
        if (Normalizer.isNormalized(s, Normalizer.Form.NFC)) s else Normalizer.normalize(s, Normalizer.Form.NFC)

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

    /**
     * Returns true ONLY for local `file://` URIs and Android MediaStore (`content://media/...`)
     * URIs — explicitly excluding SAF / third-party `content://` providers where All Files Access
     * would not apply (F3).
     */
    @JvmStatic
    fun isLocalFileOrMediaStoreUri(videoUri: Uri?): Boolean {
        if (videoUri == null) return false
        val scheme = videoUri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme == "file") return true
        if (scheme == "content") {
            val auth = videoUri.authority?.lowercase(Locale.US).orEmpty()
            return auth == MediaStore.AUTHORITY
        }
        return false
    }

    /**
     * Returns true when a local (`file://` or MediaStore `content://media/...`) video on Android
     * 11+ (API 30+) lacks `Environment.isExternalStorageManager()`, meaning Scoped Storage may
     * hide non-media sibling `.srt`/`.ass`/`.ssa`/`.vtt`/`.xml` files (T6 / F3).
     */
    @JvmStatic
    fun needsAllFilesAccessForLocalSidecars(context: Context, videoUri: Uri?): Boolean {
        if (!isLocalFileOrMediaStoreUri(videoUri)) return false
        if (Build.VERSION.SDK_INT < 30) return false
        return runCatching { !Environment.isExternalStorageManager() }.getOrDefault(false)
    }

    /**
     * Checks whether `android.permission.MANAGE_EXTERNAL_STORAGE` is declared in this build's
     * `AndroidManifest.xml` so the Palette only offers the system grant button when the manifest
     * actually supports it (T6).
     */
    @JvmStatic
    fun isManageExternalStorageDeclared(context: Context): Boolean {
        return runCatching {
            val info = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_PERMISSIONS,
            )
            info.requestedPermissions?.any {
                it == android.Manifest.permission.MANAGE_EXTERNAL_STORAGE
            } == true
        }.getOrDefault(false)
    }

    /** Builds the system settings Intent to grant All Files Access for this app (T6). */
    @JvmStatic
    fun createAllFilesAccessIntent(context: Context): Intent {
        val intent = if (Build.VERSION.SDK_INT >= 30) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent
    }
}
