package com.limelight.local.dreamahost

import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

/**
 * The headset's TLS client identity. At runtime this is the app's existing self-signed RSA-2048 streaming
 * identity (AndroidCryptoProvider); tests supply a BouncyCastle-generated certificate.
 */
interface ClientIdentity {
    val certificate: X509Certificate
    val privateKey: PrivateKey
}

/** Thrown when a paired Mac presents a different certificate: 「电脑的身份变了，需要重新配对」. */
class HostIdentityChangedException(message: String) : CertificateException(message)

/**
 * Accepts any server certificate (no CA, no hostname: trust is decided by pairing) but records the
 * SHA-256 fingerprint of the leaf; when [pinned] is set, the leaf must match it exactly.
 */
internal class FingerprintTrustManager(private val pinned: ByteArray?) : X509TrustManager {
    @Volatile var serverFingerprint: ByteArray? = null
        private set
    @Volatile var serverCertificate: X509Certificate? = null
        private set

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("empty server chain")
        val fp = Fingerprint.of(leaf)
        serverFingerprint = fp
        serverCertificate = leaf
        if (pinned != null && !MessageDigest.isEqual(pinned, fp)) {
            throw HostIdentityChangedException("server fingerprint ${Hex.shortFingerprint(fp)} is not the paired one")
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("client role only")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Presents [identity] for every client-auth request (same pattern as NvHTTP). */
internal class IdentityKeyManager(private val identity: ClientIdentity) : X509KeyManager {
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(identity.certificate)
    override fun getPrivateKey(alias: String?): PrivateKey = identity.privateKey

    private companion object {
        const val ALIAS = "dreama-client"
    }
}

class TlsConnection(val socket: SSLSocket, val serverFingerprint: ByteArray, val serverCertificate: X509Certificate)

object ControlTls {
    /**
     * Opens the control channel: TCP connect, TLS 1.3 preferred (1.2 minimum), client certificate,
     * ALPN `dreama-host/1` offered when the platform supports it. Throws [HostIdentityChangedException]
     * (wrapped in an SSLHandshakeException by most providers; see [identityChanged]) when [pinned] mismatches.
     */
    fun connect(
        host: String,
        port: Int,
        identity: ClientIdentity,
        pinned: ByteArray?,
        connectTimeoutMs: Int = 5000,
        handshakeTimeoutMs: Int = 5000,
        random: SecureRandom = SecureRandom(),
    ): TlsConnection {
        val trust = FingerprintTrustManager(pinned)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(IdentityKeyManager(identity)), arrayOf(trust), random)
        val raw = Socket()
        try {
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(host, port), connectTimeoutMs)
            val ssl = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            val supported = ssl.supportedProtocols.toSet()
            val wanted = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
            if (wanted.isEmpty()) throw SSLHandshakeException("no TLS 1.2/1.3 support")
            ssl.enabledProtocols = wanted.toTypedArray()
            val params = ssl.sslParameters
            offerAlpn(params)
            ssl.sslParameters = params
            ssl.soTimeout = handshakeTimeoutMs
            ssl.startHandshake()
            val fp = trust.serverFingerprint ?: throw SSLHandshakeException("no server certificate")
            return TlsConnection(ssl, fp, trust.serverCertificate!!)
        } catch (e: Exception) {
            try {
                raw.close()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    /** True when [e] (or a cause) is a pin mismatch. */
    fun identityChanged(e: Throwable): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth++ < 8) {
            if (t is HostIdentityChangedException) return true
            t = t.cause
        }
        return false
    }

    /**
     * ALPN is offered only where SSLParameters#setApplicationProtocols exists (Java 9+, Android API 29+).
     * The reflective lookup is the version guard: older platforms simply connect without ALPN.
     */
    internal fun offerAlpn(params: SSLParameters): Boolean = try {
        val m = SSLParameters::class.java.getMethod("setApplicationProtocols", Array<String>::class.java)
        m.invoke(params, arrayOf(DreamaProtocol.ALPN) as Any)
        true
    } catch (_: NoSuchMethodException) {
        false
    } catch (_: ReflectiveOperationException) {
        false
    }
}
