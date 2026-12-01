package com.limelight.local.media

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.util.Locale

/**
 * Strict origin-scoped redirect policy preventing WebDAV / OpenList / CloudDrive2 credentials
 * from leaking to third-party CDN presigned URLs (115, Quark, Aliyun, S3) where sending a
 * foreign `Authorization` header also triggers HTTP 403 InvalidArgument/Forbidden.
 *
 * All raw HTTP client construction lives inside audited [com.limelight.local.WebDav] to preserve
 * the repository's plugin network boundary (`PluginBoundaryGuardTest`).
 */
object OriginScopedRedirectPolicy {
    const val MAX_REDIRECTS = 10

    private val SENSITIVE_HEADERS = setOf("authorization", "proxy-authorization", "cookie")

    @JvmStatic
    fun originKey(url: HttpUrl): String {
        val scheme = url.scheme.lowercase(Locale.ROOT)
        val host = url.host.lowercase(Locale.ROOT)
        return "$scheme://$host:${url.port}"
    }

    /**
     * Returns true ONLY when [next] has the exact same `(scheme, host, port)` as [current],
     * or is a same-host `http` (port 80) -> `https` (port 443) upgrade.
     * Any different host, different port, or `https -> http` downgrade returns false.
     */
    @JvmStatic
    fun shouldPreserveAuthHeaders(current: HttpUrl, next: HttpUrl): Boolean {
        if (originKey(current) == originKey(next)) {
            return true
        }
        val curScheme = current.scheme.lowercase(Locale.ROOT)
        val nextScheme = next.scheme.lowercase(Locale.ROOT)
        val sameHost = current.host.equals(next.host, ignoreCase = true)
        return sameHost && curScheme == "http" && nextScheme == "https" &&
            current.port == 80 && next.port == 443
    }

    @JvmStatic
    fun isSensitiveHeader(name: String): Boolean = name.lowercase(Locale.ROOT) in SENSITIVE_HEADERS

    @JvmStatic
    fun isRedirectCode(code: Int): Boolean =
        code == 301 || code == 302 || code == 303 || code == 307 || code == 308

    /**
     * Builds the redirected [Request] for [location], stripping `Authorization`, `Cookie`, and
     * `Proxy-Authorization` whenever [shouldPreserveAuthHeaders] is false.
     */
    @JvmStatic
    fun buildRedirectRequest(original: Request, statusCode: Int, location: String): Request? {
        val nextUrl = original.url.resolve(location) ?: return null
        val scheme = nextUrl.scheme.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            return null
        }
        val keepAuth = shouldPreserveAuthHeaders(original.url, nextUrl)
        val builder = original.newBuilder().url(nextUrl)
        if (!keepAuth) {
            for (name in original.headers.names()) {
                if (isSensitiveHeader(name)) {
                    builder.removeHeader(name)
                }
            }
        }
        // RFC 9110: 303 always switches to GET; 301/302 switch non-GET/HEAD to GET
        if (statusCode == 303 || ((statusCode == 301 || statusCode == 302) &&
                original.method != "GET" && original.method != "HEAD")
        ) {
            builder.method("GET", null)
            builder.removeHeader("Transfer-Encoding")
            builder.removeHeader("Content-Length")
            builder.removeHeader("Content-Type")
        }
        return builder.build()
    }
}

/**
 * OkHttp application interceptor that handles HTTP 301/302/303/307/308 redirects explicitly so
 * cross-origin hops NEVER receive source-origin `Authorization` or `Cookie` headers.
 */
class OriginScopedRedirectInterceptor(
    private val maxRedirects: Int = OriginScopedRedirectPolicy.MAX_REDIRECTS,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var currentReq = chain.request()
        var response = chain.proceed(currentReq)
        var hops = 0
        while (OriginScopedRedirectPolicy.isRedirectCode(response.code) && hops < maxRedirects) {
            val location = response.header("Location") ?: break
            val nextReq = OriginScopedRedirectPolicy.buildRedirectRequest(currentReq, response.code, location)
                ?: break
            response.close()
            currentReq = nextReq
            response = chain.proceed(currentReq)
            hops++
        }
        return response
    }
}
