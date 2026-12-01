package com.limelight.local;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.util.Base64;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Just enough WebDAV to browse a folder and hand a file's URL to the player:
 * one PROPFIND at depth 1 per folder. The Mac side is rclone serving Google
 * Drive (scripts/serve-gdrive.sh), which also announces itself as
 * _webdav._tcp so the headset can find it without an address typed in.
 */
public final class WebDav {
    static final String PREFS = "depth3d_webdav";

    public static final class Server {
        public final String base;  // http://host:port, no trailing slash
        public final String user;
        public final String pass;
        public final String name;  // what the wall calls it; null when the user typed the address

        public Server(String base, String user, String pass) {
            this(base, user, pass, null);
        }

        public Server(String base, String user, String pass, String name) {
            this.base = base.replaceAll("/+$", "");
            this.user = user;
            this.pass = pass;
            this.name = name == null || name.trim().isEmpty() ? null : name.trim();
        }

        public String auth() {
            String raw = user + ":" + pass;
            return "Basic " + Base64.encodeToString(raw.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        }
    }

    public static final class Item implements Comparable<Item> {
        public final String href;   // as the server sent it, percent-encoded
        public final String name;
        public final boolean dir;
        public final long size;
        public final long modifiedAt; // epoch millis, 0 when server omitted or date unparseable
        public final String etag;     // nullable, trimmed raw getetag value

        Item(String href, String name, boolean dir, long size) {
            this(href, name, dir, size, 0L, null);
        }

        public Item(String href, String name, boolean dir, long size, long modifiedAt, String etag) {
            this.href = href;
            this.name = name;
            this.dir = dir;
            this.size = size;
            this.modifiedAt = modifiedAt;
            this.etag = etag;
        }

        @Override
        public int compareTo(Item o) {
            if (dir != o.dir) {
                return dir ? -1 : 1;
            }
            return name.compareToIgnoreCase(o.name);
        }
    }

    private static final String[] IMAGE_EXT = {
            ".jpg", ".jpeg", ".png", ".webp"
    };

    /** Videos the player opens and those it lists as 「暂不支持」 (RMVB, WMV, ISO…). */
    public static boolean isVideo(String name) {
        return com.limelight.local.media.ContainerSupport.isVideoName(name);
    }

    /** As [isVideo], for a listing that gives the size (-1 when it does not): a small .ts is a TypeScript source. */
    public static boolean isVideo(String name, long size) {
        return com.limelight.local.media.ContainerSupport.isVideoFile(name, size);
    }

    public static boolean isNfo(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".nfo");
    }

    public static boolean isSidecarImage(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        for (String e : IMAGE_EXT) {
            if (n.endsWith(e)) {
                return true;
            }
        }
        return false;
    }

    private static final OkHttpClient HTTP = newOriginScopedClientBuilder(null)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient LIBRARY_LIST_HTTP = newOriginScopedClientBuilder(null)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient LIBRARY_FILE_HTTP = newOriginScopedClientBuilder(null)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient PROBE_HTTP = newOriginScopedClientBuilder(null)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient XUNLEI_HTTP = newOriginScopedClientBuilder(null)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build();

    /**
     * Builds an [OkHttpClient.Builder] enforcing origin-scoped redirect stripping
     * (strips `Authorization` & `Cookie` across origins and HTTPS->HTTP downgrades).
     */
    public static OkHttpClient.Builder newOriginScopedClientBuilder(OkHttpClient base) {
        OkHttpClient.Builder b = base != null ? base.newBuilder() : new OkHttpClient.Builder();
        return b.followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(new com.limelight.local.media.OriginScopedRedirectInterceptor());
    }

    /**
     * Returns an audited [com.limelight.local.subtitle.XunleiHttpTransport] backed by
     * [WebDav]'s origin-scoped OkHttp client (preserving the plugin network boundary).
     */
    public static com.limelight.local.subtitle.XunleiHttpTransport newXunleiHttpTransport() {
        return newXunleiHttpTransport(XUNLEI_HTTP);
    }

    public static com.limelight.local.subtitle.XunleiHttpTransport newXunleiHttpTransport(OkHttpClient customClient) {
        final OkHttpClient client = customClient != null ? customClient : XUNLEI_HTTP;
        return new com.limelight.local.subtitle.XunleiHttpTransport() {
            @Override
            public String getText(String url) {
                Request req = new Request.Builder()
                        .url(url)
                        .header("Accept", "application/json")
                        .get()
                        .build();
                try (Response resp = client.newCall(req).execute()) {
                    if (!resp.isSuccessful()) return null;
                    return resp.body().string();
                } catch (IOException e) {
                    return null;
                }
            }

            @Override
            public byte[] getBytes(String url, int maxBytes) {
                Request req = new Request.Builder().url(url).get().build();
                try (Response resp = client.newCall(req).execute()) {
                    if (!resp.isSuccessful()) {
                        throw new RuntimeException(new IOException("HTTP " + resp.code()));
                    }
                    int cap = Math.max(0, maxBytes);
                    okio.BufferedSource source = resp.body().source();
                    if (source.request((long) cap + 1L)) {
                        throw new RuntimeException(new IOException("Subtitle exceeds cap"));
                    }
                    return source.readByteArray();
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }

            @Override
            public com.limelight.local.subtitle.XunleiRangeResponse getRange(
                    String url, java.util.Map<String, String> headers, long start, long endInclusive, int maxReadBytes) {
                Request.Builder b = new Request.Builder()
                        .url(url)
                        .header("Range", "bytes=" + start + "-" + endInclusive)
                        .get();
                if (headers != null) {
                    for (java.util.Map.Entry<String, String> e : headers.entrySet()) {
                        if (!"Range".equalsIgnoreCase(e.getKey())) {
                            b.header(e.getKey(), e.getValue());
                        }
                    }
                }
                try (Response resp = client.newCall(b.build()).execute()) {
                    int code = resp.code();
                    if (code != 206 && code != 200) return null;
                    int cap = Math.max(1, maxReadBytes);
                    okio.BufferedSource source = resp.body().source();
                    boolean truncated = source.request((long) cap + 1L);
                    long available = Math.min(source.getBuffer().size(), (long) cap);
                    byte[] outBytes = source.readByteArray(available);
                    String contentRange = resp.header("Content-Range");
                    Long contentLength = null;
                    String clStr = resp.header("Content-Length");
                    if (clStr != null) {
                        try { contentLength = Long.parseLong(clStr.trim()); } catch (NumberFormatException ignored) { }
                    }
                    return new com.limelight.local.subtitle.XunleiRangeResponse(
                            code, outBytes, contentRange, contentLength, truncated);
                } catch (IOException e) {
                    return null;
                }
            }
        };
    }

    /**
     * Media3 [androidx.media3.datasource.HttpDataSource.Factory] backed by [WebDav]'s audited
     * origin-scoped OkHttp client so cross-origin 302 redirects (OpenList / CloudDrive2 / 115 /
     * Quark / S3) strip `Authorization` and `Cookie` headers before hitting third-party CDNs.
     */
    @androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
    public static final class OriginScopedHttpDataSourceFactory
            implements androidx.media3.datasource.HttpDataSource.Factory {
        private final androidx.media3.datasource.HttpDataSource.RequestProperties defaultProps =
                new androidx.media3.datasource.HttpDataSource.RequestProperties();
        private final OkHttpClient client;
        private String userAgent;

        public OriginScopedHttpDataSourceFactory() {
            this(null, null);
        }

        public OriginScopedHttpDataSourceFactory(OkHttpClient baseClient, String userAgent) {
            this.userAgent = userAgent;
            this.client = newOriginScopedClientBuilder(baseClient)
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build();
        }

        public OriginScopedHttpDataSourceFactory setUserAgent(String ua) {
            this.userAgent = ua;
            return this;
        }

        @Override
        public OriginScopedHttpDataSourceFactory setDefaultRequestProperties(
                java.util.Map<String, String> defaultRequestProperties) {
            defaultProps.clearAndSet(defaultRequestProperties);
            return this;
        }

        @Override
        public androidx.media3.datasource.HttpDataSource createDataSource() {
            return new OriginScopedHttpDataSourceImpl(client, userAgent, defaultProps);
        }
    }

    @androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
    private static final class OriginScopedHttpDataSourceImpl
            extends androidx.media3.datasource.BaseDataSource
            implements androidx.media3.datasource.HttpDataSource {
        private final OkHttpClient client;
        private final String userAgent;
        private final RequestProperties defaultProps;
        private final RequestProperties requestProps = new RequestProperties();
        private androidx.media3.datasource.DataSpec dataSpec;
        private Response response;
        private InputStream stream;
        private boolean opened;
        private long bytesToRead;
        private long bytesRead;

        OriginScopedHttpDataSourceImpl(OkHttpClient client, String userAgent, RequestProperties defaultProps) {
            super(true);
            this.client = client;
            this.userAgent = userAgent;
            this.defaultProps = defaultProps;
        }

        @Override
        public void setRequestProperty(String name, String value) {
            requestProps.set(name, value);
        }

        @Override
        public void clearRequestProperty(String name) {
            requestProps.remove(name);
        }

        @Override
        public void clearAllRequestProperties() {
            requestProps.clear();
        }

        @Override
        public int getResponseCode() {
            return response != null ? response.code() : -1;
        }

        @Override
        public java.util.Map<String, List<String>> getResponseHeaders() {
            return response != null ? response.headers().toMultimap() : Collections.emptyMap();
        }

        @Override
        public android.net.Uri getUri() {
            if (response != null) {
                return android.net.Uri.parse(response.request().url().toString());
            }
            return dataSpec != null ? dataSpec.uri : null;
        }

        @Override
        public long open(androidx.media3.datasource.DataSpec spec) throws HttpDataSourceException {
            this.dataSpec = spec;
            bytesRead = 0L;
            bytesToRead = 0L;
            transferInitializing(spec);
            okhttp3.HttpUrl parsedUrl = okhttp3.HttpUrl.parse(spec.uri.toString());
            if (parsedUrl == null) {
                throw new HttpDataSourceException(
                        "Malformed URL: " + spec.uri,
                        spec,
                        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        HttpDataSourceException.TYPE_OPEN);
            }
            Request.Builder rb = new Request.Builder().url(parsedUrl);
            java.util.LinkedHashMap<String, String> merged = new java.util.LinkedHashMap<>();
            merged.putAll(defaultProps.getSnapshot());
            merged.putAll(requestProps.getSnapshot());
            merged.putAll(spec.httpRequestHeaders);
            boolean hasUa = false;
            for (java.util.Map.Entry<String, String> e : merged.entrySet()) {
                if ("User-Agent".equalsIgnoreCase(e.getKey())) hasUa = true;
                rb.header(e.getKey(), e.getValue());
            }
            if (!hasUa && userAgent != null && !userAgent.isEmpty()) {
                rb.header("User-Agent", userAgent);
            }
            if (spec.position != 0L || spec.length != androidx.media3.common.C.LENGTH_UNSET) {
                String rangeEnd = spec.length != androidx.media3.common.C.LENGTH_UNSET
                        ? Long.toString(spec.position + spec.length - 1L) : "";
                rb.header("Range", "bytes=" + spec.position + "-" + rangeEnd);
            }
            if (!spec.isFlagSet(androidx.media3.datasource.DataSpec.FLAG_ALLOW_GZIP)) {
                rb.header("Accept-Encoding", "identity");
            }
            Response resp;
            try {
                resp = client.newCall(rb.build()).execute();
            } catch (IOException e) {
                throw HttpDataSourceException.createForIOException(e, spec, HttpDataSourceException.TYPE_OPEN);
            }
            this.response = resp;
            if (!resp.isSuccessful()) {
                java.util.Map<String, List<String>> hdrs = resp.headers().toMultimap();
                byte[] errBody = new byte[0];
                try { errBody = resp.body().bytes(); } catch (IOException ignored) { }
                closeQuiet();
                throw new InvalidResponseCodeException(resp.code(), resp.message(), null, hdrs, spec, errBody);
            }
            this.stream = resp.body().byteStream();
            long cl = resp.body().contentLength();
            if (spec.length != androidx.media3.common.C.LENGTH_UNSET) {
                bytesToRead = spec.length;
            } else if (cl >= 0L) {
                bytesToRead = cl;
            } else {
                bytesToRead = androidx.media3.common.C.LENGTH_UNSET;
            }
            opened = true;
            transferStarted(spec);
            return bytesToRead;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws HttpDataSourceException {
            if (length == 0) return 0;
            if (bytesToRead != androidx.media3.common.C.LENGTH_UNSET) {
                long rem = bytesToRead - bytesRead;
                if (rem <= 0L) return androidx.media3.common.C.RESULT_END_OF_INPUT;
                length = (int) Math.min(length, rem);
            }
            if (stream == null) return androidx.media3.common.C.RESULT_END_OF_INPUT;
            int n;
            try {
                n = stream.read(buffer, offset, length);
            } catch (IOException e) {
                throw HttpDataSourceException.createForIOException(e, dataSpec, HttpDataSourceException.TYPE_READ);
            }
            if (n == -1) return androidx.media3.common.C.RESULT_END_OF_INPUT;
            bytesRead += n;
            bytesTransferred(n);
            return n;
        }

        @Override
        public void close() {
            if (opened) {
                opened = false;
                transferEnded();
            }
            closeQuiet();
            dataSpec = null;
        }

        private void closeQuiet() {
            if (stream != null) {
                try { stream.close(); } catch (IOException ignored) { }
                stream = null;
            }
            if (response != null) {
                response.close();
                response = null;
            }
        }
    }

    private static final MediaType XML = MediaType.get("application/xml; charset=utf-8");

    private static final String PROPFIND_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<d:propfind xmlns:d=\"DAV:\"><d:prop>"
            + "<d:resourcetype/><d:getcontentlength/><d:displayname/>"
            + "<d:getlastmodified/><d:getetag/>"
            + "</d:prop></d:propfind>";

    private static final String KEY_AUTO_CONFIG_SUPPRESSED = "auto_config_suppressed";

    /**
     * Loads strictly the canonical {@link com.limelight.local.media.WebDavSource#ID} slot
     * (used by Dreama Host auto-configuration so sibling user WebDAV shares do not suppress it).
     */
    public static Server load(Context c) {
        com.limelight.local.media.WebDavStore store = com.limelight.local.media.WebDavStore.of(c);
        com.limelight.local.media.WebDavServerConfig canonical =
                store.get(com.limelight.local.media.WebDavSource.ID);
        return canonical != null ? canonical.toWebDavServer() : null;
    }

    /** Loads the canonical WebDAV share or, if absent, the first configured sibling share. */
    public static Server loadPrimary(Context c) {
        com.limelight.local.media.WebDavStore store = com.limelight.local.media.WebDavStore.of(c);
        com.limelight.local.media.WebDavServerConfig primary =
                store.get(com.limelight.local.media.WebDavSource.ID);
        if (primary == null) {
            primary = store.primary();
        }
        return primary != null ? primary.toWebDavServer() : null;
    }

    public static void save(Context c, Server s) {
        com.limelight.local.media.WebDavStore store = com.limelight.local.media.WebDavStore.of(c);
        String id = com.limelight.local.media.WebDavSource.ID;
        com.limelight.local.media.WebDavPreset preset =
                com.limelight.local.media.WebDavStore.detectPreset(s.base, s.name);
        String label = s.name != null ? s.name : preset.getLabel();
        store.save(new com.limelight.local.media.WebDavServerConfig(
                id, label, s.base, s.user, s.pass, preset, preset.getAllowBackgroundSpider()));
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_AUTO_CONFIG_SUPPRESSED)
                .apply();
    }

    /**
     * Forgets the legacy/auto-configured WebDAV slot (`webdav`) without touching sibling
     * multi-WebDAV entries (`webdav-*`), and suppresses host auto-reconfiguration until the
     * user saves a server explicitly or re-pairs.
     */
    public static void clear(Context c) {
        com.limelight.local.media.WebDavStore.of(c).remove(com.limelight.local.media.WebDavSource.ID);
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove("base").remove("user").remove("pass").remove("name")
                .putBoolean(KEY_AUTO_CONFIG_SUPPRESSED, true)
                .commit();
    }

    /**
     * Removes one configured WebDAV server by [sourceId] without touching sibling instances.
     * Removing the legacy auto-configured slot (`webdav`) also suppresses host auto-reconfiguration.
     */
    public static void removeServer(Context c, String sourceId) {
        if (com.limelight.local.media.WebDavSource.ID.equals(sourceId)) {
            clear(c);
            return;
        }
        com.limelight.local.media.WebDavStore.of(c).remove(sourceId);
    }

    /** True after {@link #clear} until the next {@link #save}: a host must not auto-reconfigure it. */
    public static boolean isAutoConfigSuppressed(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_CONFIG_SUPPRESSED, false);
    }

    public static List<com.limelight.local.media.WebDavServerConfig> loadAll(Context c) {
        return com.limelight.local.media.WebDavStore.of(c).all();
    }

    /** Typed WebDAV error so UI layers render localized Chinese copy without raw codes/exceptions. */
    public static final class WebDavException extends IOException {
        public enum Reason {
            UNAUTHORIZED,
            HTTP_ERROR,
            PARSE_ERROR,
        }

        public final Reason reason;
        public final int statusCode;

        public WebDavException(Reason reason, int statusCode, String debugMessage, Throwable cause) {
            super(debugMessage, cause);
            this.reason = reason;
            this.statusCode = statusCode;
        }
    }

    /** Files and folders directly under path (which starts with "/"). Network, not on main. */
    public static List<Item> list(Server s, String path) throws IOException {
        return listInternal(s, path, false, HTTP);
    }

    /** Opaque cancellable handle for [enqueueProbe] so callers never touch raw OkHttp types. */
    public interface ProbeHandle {
        void cancel();
    }

    /** Callback for [enqueueProbe]. */
    public interface ProbeCallback {
        void onSuccess();
        void onUnauthorized(int statusCode);
        void onFailure(IOException error);
    }

    /**
     * Enqueues a short-timeout reachability probe (`PROPFIND Depth: 0` on `/`) so callers can
     * fail fast when a WebDAV server is offline and cancel the underlying socket immediately
     * without leaking raw OkHttp types outside [WebDav].
     */
    public static ProbeHandle enqueueProbe(Server s, long timeoutMs, ProbeCallback callback) {
        long clampedMs = Math.max(200L, timeoutMs);
        OkHttpClient client = PROBE_HTTP.newBuilder()
                .connectTimeout(Math.min(3_000L, clampedMs), TimeUnit.MILLISECONDS)
                .readTimeout(clampedMs, TimeUnit.MILLISECONDS)
                .callTimeout(clampedMs, TimeUnit.MILLISECONDS)
                .build();
        Request req = new Request.Builder()
                .url(s.base + "/")
                .method("PROPFIND", RequestBody.create(PROPFIND_BODY, XML))
                .header("Depth", "0")
                .header("Authorization", s.auth())
                .build();
        okhttp3.Call call = client.newCall(req);
        call.enqueue(new okhttp3.Callback() {
            @Override
            public void onFailure(okhttp3.Call c, IOException e) {
                callback.onFailure(e);
            }

            @Override
            public void onResponse(okhttp3.Call c, Response r) {
                try (Response resp = r) {
                    int code = resp.code();
                    if (code == 401 || code == 403) {
                        callback.onUnauthorized(code);
                    } else if (code >= 200 && code < 400) {
                        callback.onSuccess();
                    } else {
                        callback.onFailure(new WebDavException(
                                WebDavException.Reason.HTTP_ERROR, code, "HTTP " + code, null));
                    }
                }
            }
        });
        return call::cancel;
    }

    /**
     * Folder listing for library scanning: retains directories, videos, `.nfo` sidecars,
     * and sidecar artwork images (`.jpg`/`.jpeg`/`.png`/`.webp`), with a 15 s call timeout.
     * Does not affect [list], which continues returning only folders and videos for browsing.
     */
    public static List<Item> listForLibrary(Server s, String path) throws IOException {
        return listInternal(s, path, true, LIBRARY_LIST_HTTP);
    }

    /**
     * Per-scan cancellable HTTP session owned by WebDAV so callers outside `WebDav` never touch
     * raw [OkHttpClient] instances directly (preserving the plugin HTTP boundary).
     */
    public static final class LibrarySession {
        private final okhttp3.Dispatcher listDispatcher = new okhttp3.Dispatcher();
        private final okhttp3.Dispatcher fileDispatcher = new okhttp3.Dispatcher();
        private final OkHttpClient listClient;
        private final OkHttpClient fileClient;

        public LibrarySession(long folderTimeoutMs, long fileTimeoutMs) {
            this(null, folderTimeoutMs, fileTimeoutMs);
        }

        public LibrarySession(OkHttpClient baseClient, long folderTimeoutMs, long fileTimeoutMs) {
            long listConnect = Math.min(5_000L, folderTimeoutMs);
            long fileConnect = Math.min(5_000L, fileTimeoutMs);
            this.listClient = newOriginScopedClientBuilder(baseClient)
                    .dispatcher(listDispatcher)
                    .connectTimeout(listConnect, TimeUnit.MILLISECONDS)
                    .readTimeout(folderTimeoutMs, TimeUnit.MILLISECONDS)
                    .callTimeout(folderTimeoutMs, TimeUnit.MILLISECONDS)
                    .build();
            this.fileClient = newOriginScopedClientBuilder(baseClient)
                    .dispatcher(fileDispatcher)
                    .connectTimeout(fileConnect, TimeUnit.MILLISECONDS)
                    .readTimeout(fileTimeoutMs, TimeUnit.MILLISECONDS)
                    .callTimeout(fileTimeoutMs, TimeUnit.MILLISECONDS)
                    .build();
        }

        public List<Item> listForLibrary(Server s, String path) throws IOException {
            return WebDav.listForLibrary(s, path, listClient);
        }

        public byte[] readBytes(Server s, String href, int maxBytes) throws IOException {
            return WebDav.readBytes(s, href, maxBytes, fileClient);
        }

        public void cancelAll() {
            try {
                listDispatcher.cancelAll();
            } catch (Throwable ignored) {
            }
            try {
                fileDispatcher.cancelAll();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Variant of [listForLibrary] allowing callers/tests to inject an [OkHttpClient]. */
    public static List<Item> listForLibrary(Server s, String path, OkHttpClient client) throws IOException {
        return listInternal(s, path, true, client != null ? client : LIBRARY_LIST_HTTP);
    }

    /**
     * Fetches up to [maxBytes] bytes of a sidecar file (e.g. `.nfo`) via HTTP GET with
     * `Range: bytes=0-<maxBytes-1>`. Returns `null` if the server returns 404/non-2xx or
     * if the response body exceeds [maxBytes].
     */
    public static byte[] readBytes(Server s, String href, int maxBytes) throws IOException {
        return readBytes(s, href, maxBytes, LIBRARY_FILE_HTTP);
    }

    /**
     * The first [bytes] bytes of a file however large it is (fewer when it is
     * shorter), through one ranged GET; none for an empty file (416). For
     * telling a container by its signature when a file is opened. Any other
     * answer throws [WebDavException]: 401 as UNAUTHORIZED, a missing file
     * (404) and the rest as HTTP_ERROR with the status.
     */
    public static byte[] readHead(Server s, String href, int bytes) throws IOException {
        return readHead(s, href, bytes, LIBRARY_FILE_HTTP);
    }

    /** Variant of [readHead] allowing callers/tests to inject an [OkHttpClient]. */
    public static byte[] readHead(Server s, String href, int bytes, OkHttpClient client) throws IOException {
        if (bytes <= 0 || href == null || href.isEmpty()) {
            return null;
        }
        Request req = new Request.Builder()
                .url(s.base + href)
                .header("Authorization", s.auth())
                .header("Range", "bytes=0-" + (bytes - 1))
                .get()
                .build();
        try (Response r = client.newCall(req).execute()) {
            int code = r.code();
            if (code == 416) {
                return new byte[0];  // nothing at byte 0: an empty file
            }
            if (code != 200 && code != 206) {
                throw new WebDavException(code == 401 ? WebDavException.Reason.UNAUTHORIZED
                        : WebDavException.Reason.HTTP_ERROR, code, "HTTP " + code, null);
            }
            if (r.body() == null) {
                return null;
            }
            // A server that ignores Range sends the whole file: stop reading at the head
            InputStream in = r.body().byteStream();
            byte[] b = new byte[bytes];
            int n = 0;
            while (n < bytes) {
                int got = in.read(b, n, bytes - n);
                if (got < 0) {
                    break;
                }
                n += got;
            }
            return n == bytes ? b : java.util.Arrays.copyOf(b, n);
        }
    }

    /** Variant of [readBytes] allowing callers/tests to inject an [OkHttpClient]. */
    public static byte[] readBytes(Server s, String href, int maxBytes, OkHttpClient client) throws IOException {
        if (maxBytes <= 0 || href == null || href.isEmpty()) {
            return null;
        }
        OkHttpClient http = client != null ? client : LIBRARY_FILE_HTTP;
        String rangeHeader = "bytes=0-" + (maxBytes - 1);
        Request req = new Request.Builder()
                .url(s.base + href)
                .header("Authorization", s.auth())
                .header("Range", rangeHeader)
                .get()
                .build();
        try (Response r = http.newCall(req).execute()) {
            int code = r.code();
            if (code == 416) {
                return new byte[0];  // nothing at byte 0: an empty file
            }
            if (code == 401) {
                throw new WebDavException(WebDavException.Reason.UNAUTHORIZED, 401, "HTTP 401", null);
            }
            if (code != 200 && code != 206) {
                throw new WebDavException(WebDavException.Reason.HTTP_ERROR, code, "HTTP " + code, null);
            }
            if (r.body() == null) {
                return null;
            }
            // If server honors Range (206) for an oversized file (> maxBytes), Content-Range
            // reports the total length (e.g. `bytes 0-1048575/5242880`); skip immediately.
            String contentRange = r.header("Content-Range");
            if (contentRange != null) {
                int slash = contentRange.lastIndexOf('/');
                if (slash >= 0 && slash + 1 < contentRange.length()) {
                    try {
                        long totalLen = Long.parseLong(contentRange.substring(slash + 1).trim());
                        if (totalLen > maxBytes) {
                            return null;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            // Enforce strict cap even if server ignores Range and streams > maxBytes on 200 OK
            InputStream in = r.body().byteStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
            byte[] buf = new byte[8192];
            int total = 0;
            while (true) {
                int toRead = Math.min(buf.length, (maxBytes + 1) - total);
                int n = in.read(buf, 0, toRead);
                if (n < 0) {
                    break;
                }
                total += n;
                if (total > maxBytes) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static List<Item> listInternal(Server s, String path, boolean includeSidecars, OkHttpClient client)
            throws IOException {
        Request req = new Request.Builder()
                .url(s.base + path)
                .header("Authorization", s.auth())
                .header("Depth", "1")
                .method("PROPFIND", RequestBody.create(PROPFIND_BODY, XML))
                .build();
        try (Response r = client.newCall(req).execute()) {
            if (r.code() == 401) {
                throw new WebDavException(WebDavException.Reason.UNAUTHORIZED, 401, "HTTP 401", null);
            }
            if (r.code() != 207) {
                throw new WebDavException(WebDavException.Reason.HTTP_ERROR, r.code(), "HTTP " + r.code(), null);
            }
            if (r.body() == null) {
                throw new WebDavException(WebDavException.Reason.PARSE_ERROR, r.code(), "Empty PROPFIND response body", null);
            }
            List<Item> items = parse(r.body().byteStream(), path, includeSidecars);
            Collections.sort(items);
            return items;
        } catch (org.xmlpull.v1.XmlPullParserException e) {
            throw new WebDavException(WebDavException.Reason.PARSE_ERROR, 0, "XML parse error", e);
        }
    }

    private static List<Item> parse(InputStream in, String self, boolean includeSidecars)
            throws org.xmlpull.v1.XmlPullParserException, IOException {
        XmlPullParser x = Xml.newPullParser();
        x.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        x.setInput(in, "UTF-8");
        List<Item> out = new ArrayList<>();
        String href = null, name = null, etag = null, field = null;
        StringBuilder textBuf = new StringBuilder();
        boolean dir = false;
        boolean sawMultistatusStart = false;
        boolean sawMultistatusEnd = false;
        long size = -1;
        long modifiedAt = 0L;
        String selfDecoded = decode(self).replaceAll("/+$", "");
        for (int ev = x.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = x.next()) {
            if (ev == XmlPullParser.START_TAG && "DAV:".equals(x.getNamespace())) {
                switch (x.getName()) {
                    case "multistatus":
                        sawMultistatusStart = true;
                        break;
                    case "response":
                        href = null; name = null; etag = null; dir = false; size = -1; modifiedAt = 0L;
                        break;
                    case "collection":
                        dir = true;
                        break;
                    case "href":
                    case "displayname":
                    case "getcontentlength":
                    case "getlastmodified":
                    case "getetag":
                        field = x.getName();
                        textBuf.setLength(0);
                        break;
                }
            } else if (ev == XmlPullParser.TEXT && field != null) {
                textBuf.append(x.getText());
            } else if (ev == XmlPullParser.END_TAG) {
                if ("multistatus".equals(x.getName()) && "DAV:".equals(x.getNamespace())) {
                    sawMultistatusEnd = true;
                }
                if (field != null && field.equals(x.getName()) && "DAV:".equals(x.getNamespace())) {
                    String t = textBuf.toString().trim();
                    if (!t.isEmpty()) {
                        if ("href".equals(field)) {
                            href = t;
                        } else if ("displayname".equals(field)) {
                            name = t;
                        } else if ("getcontentlength".equals(field)) {
                            try { size = Long.parseLong(t); } catch (NumberFormatException ignored) { }
                        } else if ("getlastmodified".equals(field)) {
                            long parsed = parseHttpDate(t);
                            if (parsed > 0L) {
                                modifiedAt = parsed;
                            }
                        } else if ("getetag".equals(field)) {
                            etag = t;
                        }
                    }
                    field = null;
                    textBuf.setLength(0);
                }
                if ("response".equals(x.getName()) && "DAV:".equals(x.getNamespace()) && href != null) {
                    String path = pathOf(href);
                    if (decode(path).replaceAll("/+$", "").equals(selfDecoded)) {
                        continue;  // the folder itself
                    }
                    if (name == null || name.isEmpty()) {
                        String d = decode(path).replaceAll("/+$", "");
                        name = d.substring(d.lastIndexOf('/') + 1);
                    }
                    if (name.startsWith(".")) {
                        continue;
                    }
                    boolean keep = dir || isVideo(name, size)
                            || com.limelight.local.strm.StrmResolver.isStrmFile(name)
                            || (includeSidecars && (isNfo(name) || isSidecarImage(name)));
                    if (keep) {
                        out.add(new Item(path, name, dir, size, modifiedAt, etag));
                    }
                }
            }
        }
        if (!sawMultistatusStart || !sawMultistatusEnd) {
            throw new WebDavException(
                    WebDavException.Reason.PARSE_ERROR,
                    0,
                    "Incomplete PROPFIND response (missing DAV:multistatus)",
                    null);
        }
        return out;
    }

    // Thread-safe reusable formatters for WebDAV getlastmodified HTTP & ISO-8601 dates
    private static final DateTimeFormatter RFC_1123_FMT = DateTimeFormatter.RFC_1123_DATE_TIME;
    private static final DateTimeFormatter RFC_850_FMT = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("EEEE, dd-MMM-yy HH:mm:ss zzz")
            .toFormatter(Locale.US);
    private static final DateTimeFormatter RFC_850_SHORT_FMT = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("EEE, dd-MMM-yy HH:mm:ss zzz")
            .toFormatter(Locale.US);
    private static final DateTimeFormatter ASCTIME_FMT = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("EEE MMM ")
            .padNext(2)
            .appendPattern("d HH:mm:ss yyyy")
            .toFormatter(Locale.US);
    private static final DateTimeFormatter ASCTIME_COMPACT_FMT = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("EEE MMM d HH:mm:ss yyyy")
            .toFormatter(Locale.US);
    private static final DateTimeFormatter ISO_OFFSET_FMT = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    public static long parseHttpDate(String raw) {
        if (raw == null || raw.isEmpty()) {
            return 0L;
        }
        String trimmed = raw.trim();
        try {
            return ZonedDateTime.parse(trimmed, RFC_1123_FMT).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return Instant.parse(trimmed).toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return ZonedDateTime.parse(trimmed, ISO_OFFSET_FMT).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return ZonedDateTime.parse(trimmed, RFC_850_SHORT_FMT).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return ZonedDateTime.parse(trimmed, RFC_850_FMT).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(trimmed, ASCTIME_COMPACT_FMT).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(trimmed, ASCTIME_FMT).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        return 0L;
    }

    // Some servers send a full URL in href, some only the path
    private static String pathOf(String href) {
        int scheme = href.indexOf("://");
        if (scheme < 0) {
            return href;
        }
        int slash = href.indexOf('/', scheme + 3);
        return slash < 0 ? "/" : href.substring(slash);
    }

    public static String decode(String s) {
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    /**
     * Looks for a _webdav._tcp service on the Wi-Fi for up to timeoutMs and
     * returns its http://host:port, or null. Network, not on main.
     */
    public static String discover(Context c, int timeoutMs) {
        WifiManager wifi = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        WifiManager.MulticastLock lock = wifi.createMulticastLock("depth3d-dav");
        lock.setReferenceCounted(false);
        lock.acquire();
        JmDNS dns = null;
        try {
            dns = JmDNS.create(localAddress());
            ServiceInfo[] found = dns.list("_webdav._tcp.local.", timeoutMs);
            ServiceInfo best = null;
            for (ServiceInfo si : found) {
                if (best == null || isOwnShareName(si.getName())) {
                    best = si;
                }
            }
            if (best != null) {
                for (Inet4Address a : best.getInet4Addresses()) {
                    return "http://" + a.getHostAddress() + ":" + best.getPort();
                }
            }
            return null;
        } catch (IOException e) {
            return null;
        } finally {
            if (dns != null) {
                try { dns.close(); } catch (IOException ignored) { }
            }
            lock.release();
        }
    }

    static boolean isOwnShareName(String name) {
        return name != null && (name.startsWith("Dreama") || name.startsWith("depth3d"));
    }

    private static InetAddress localAddress() throws IOException {
        Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
        while (ifs != null && ifs.hasMoreElements()) {
            NetworkInterface ni = ifs.nextElement();
            if (!ni.isUp() || ni.isLoopback()) {
                continue;
            }
            Enumeration<InetAddress> as = ni.getInetAddresses();
            while (as.hasMoreElements()) {
                InetAddress a = as.nextElement();
                if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                    return a;
                }
            }
        }
        return InetAddress.getLocalHost();
    }

    private WebDav() {
    }
}
