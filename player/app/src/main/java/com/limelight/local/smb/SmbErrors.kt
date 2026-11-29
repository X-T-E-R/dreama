package com.limelight.local.smb

import com.hierynomus.mssmb.SMB1NotSupportedException
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.limelight.local.media.ItemNotFoundException
import com.limelight.local.media.SourceNeedsSetupException
import com.limelight.local.media.SourceUnavailableException
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException

/** What went wrong talking to an SMB server, in the terms the user can act on. */
enum class SmbFailure {
    /** No route, connection refused or connect timeout. */
    HOST_UNREACHABLE,
    /** The name does not resolve, neither by mDNS nor by DNS (a typo, or a NAS that is off). */
    HOST_NOT_FOUND,
    /** The server rejected the user name, password or domain. */
    AUTH_FAILED,
    /** Guest/anonymous login was refused; the server needs an account. */
    GUEST_REJECTED,
    /** No share by that name (STATUS_BAD_NETWORK_NAME). */
    SHARE_NOT_FOUND,
    /** Logged in, but the account may not open this share or file. */
    ACCESS_DENIED,
    /** The server only speaks SMB1, which Dreama does not support. */
    SMB1_ONLY,
    /** The file or folder does not exist (any more). */
    NOT_FOUND,
    /**
     * Something else has the file open and keeps readers out (STATUS_SHARING_VIOLATION: a
     * download or copy still writing it). It passes when that ends, so it is tried again.
     */
    FILE_IN_USE,
    /** The server stopped answering a request in time. */
    TIMEOUT,
    /** The TCP connection dropped (Wi-Fi blip, server restart, idle disconnect). */
    CONNECTION_LOST,
    /** The server expired or deleted the session; a fresh login fixes it. */
    SESSION_EXPIRED,
    /** Anything the server said that none of the above covers. */
    PROTOCOL,
    /** The caller cancelled (player release, coroutine cancellation). */
    CANCELLED;

    /** Failures a fresh connection may fix, so the pool reconnects and retries once. */
    val reconnectable: Boolean
        get() = this == CONNECTION_LOST || this == SESSION_EXPIRED

    /** Failures only a settings change fixes. */
    val needsSetup: Boolean
        get() = this == AUTH_FAILED || this == GUEST_REJECTED || this == SHARE_NOT_FOUND ||
            this == ACCESS_DENIED || this == SMB1_ONLY
}

/** An SMB failure with its [failure] kind. The message is for logs only and never holds a secret. */
class SmbException(val failure: SmbFailure, message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Account/share problems: the wall offers 检查设置 for these and the error copy comes from
 * [failure]; [host] and [share] name the server and share in that copy.
 */
class SmbSetupException(
    val failure: SmbFailure,
    message: String,
    val host: String = "",
    val share: String = "",
) : SourceNeedsSetupException(message)

/** Server unreachable or connection trouble: the wall offers 重试 for these. */
class SmbUnavailableException(
    val failure: SmbFailure,
    message: String,
    cause: Throwable? = null,
    val host: String = "",
    val share: String = "",
) : SourceUnavailableException(message, cause)

object SmbErrors {

    // NTSTATUS values (MS-ERREF 2.3.1). Raw longs so unknown codes still classify.
    private const val STATUS_NO_SUCH_FILE = 0xC000000FL
    private const val STATUS_ACCESS_DENIED = 0xC0000022L
    private const val STATUS_OBJECT_NAME_INVALID = 0xC0000033L
    private const val STATUS_OBJECT_NAME_NOT_FOUND = 0xC0000034L
    private const val STATUS_OBJECT_PATH_NOT_FOUND = 0xC000003AL
    private const val STATUS_SHARING_VIOLATION = 0xC0000043L
    private const val STATUS_NO_SUCH_USER = 0xC0000064L
    private const val STATUS_WRONG_PASSWORD = 0xC000006AL
    private const val STATUS_LOGON_FAILURE = 0xC000006DL
    private const val STATUS_ACCOUNT_RESTRICTION = 0xC000006EL
    private const val STATUS_INVALID_LOGON_HOURS = 0xC000006FL
    private const val STATUS_INVALID_WORKSTATION = 0xC0000070L
    private const val STATUS_PASSWORD_EXPIRED = 0xC0000071L
    private const val STATUS_ACCOUNT_DISABLED = 0xC0000072L
    private const val STATUS_IO_TIMEOUT = 0xC00000B5L
    private const val STATUS_FILE_IS_A_DIRECTORY = 0xC00000BAL
    private const val STATUS_NOT_SUPPORTED = 0xC00000BBL
    private const val STATUS_BAD_NETWORK_PATH = 0xC00000BEL
    private const val STATUS_NETWORK_NAME_DELETED = 0xC00000C9L
    private const val STATUS_NETWORK_ACCESS_DENIED = 0xC00000CAL
    private const val STATUS_BAD_NETWORK_NAME = 0xC00000CCL
    private const val STATUS_LOGON_TYPE_NOT_GRANTED = 0xC000015BL
    private const val STATUS_ACCOUNT_EXPIRED = 0xC0000193L
    private const val STATUS_USER_SESSION_DELETED = 0xC0000203L
    private const val STATUS_CONNECTION_DISCONNECTED = 0xC000020CL
    private const val STATUS_CONNECTION_RESET = 0xC000020DL
    private const val STATUS_PASSWORD_MUST_CHANGE = 0xC0000224L
    private const val STATUS_NOT_FOUND = 0xC0000225L
    private const val STATUS_ACCOUNT_LOCKED_OUT = 0xC0000234L
    private const val STATUS_NETWORK_SESSION_EXPIRED = 0xC000035CL

    private val AUTH_STATUSES = setOf(
        STATUS_NO_SUCH_USER, STATUS_WRONG_PASSWORD, STATUS_LOGON_FAILURE, STATUS_ACCOUNT_RESTRICTION,
        STATUS_INVALID_LOGON_HOURS, STATUS_INVALID_WORKSTATION, STATUS_PASSWORD_EXPIRED,
        STATUS_ACCOUNT_DISABLED, STATUS_LOGON_TYPE_NOT_GRANTED, STATUS_ACCOUNT_EXPIRED,
        STATUS_PASSWORD_MUST_CHANGE, STATUS_ACCOUNT_LOCKED_OUT,
    )
    private val NOT_FOUND_STATUSES = setOf(
        STATUS_NO_SUCH_FILE, STATUS_OBJECT_NAME_INVALID, STATUS_OBJECT_NAME_NOT_FOUND,
        STATUS_OBJECT_PATH_NOT_FOUND, STATUS_FILE_IS_A_DIRECTORY, STATUS_NOT_FOUND,
    )

    /** Classifies a status code the server returned. */
    fun classifyStatus(status: Long, guest: Boolean = false): SmbFailure = when (status and 0xFFFFFFFFL) {
        in AUTH_STATUSES -> if (guest) SmbFailure.GUEST_REJECTED else SmbFailure.AUTH_FAILED
        STATUS_BAD_NETWORK_NAME -> SmbFailure.SHARE_NOT_FOUND
        STATUS_ACCESS_DENIED, STATUS_NETWORK_ACCESS_DENIED -> SmbFailure.ACCESS_DENIED
        STATUS_SHARING_VIOLATION -> SmbFailure.FILE_IN_USE
        in NOT_FOUND_STATUSES -> SmbFailure.NOT_FOUND
        STATUS_NETWORK_SESSION_EXPIRED, STATUS_USER_SESSION_DELETED, STATUS_NETWORK_NAME_DELETED ->
            SmbFailure.SESSION_EXPIRED
        STATUS_CONNECTION_DISCONNECTED, STATUS_CONNECTION_RESET -> SmbFailure.CONNECTION_LOST
        STATUS_BAD_NETWORK_PATH -> SmbFailure.HOST_UNREACHABLE
        STATUS_IO_TIMEOUT -> SmbFailure.TIMEOUT
        STATUS_NOT_SUPPORTED -> SmbFailure.PROTOCOL
        else -> SmbFailure.PROTOCOL
    }

    /**
     * Classifies anything smbj or the socket layer threw. Specific causes anywhere in the
     * chain win over the generic wrappers smbj puts around them.
     */
    fun classify(t: Throwable, guest: Boolean = false): SmbFailure {
        val chain = causeChain(t)
        chain.firstOrNull { it is SmbException }?.let { return (it as SmbException).failure }
        if (chain.any { it is InterruptedException || it is java.util.concurrent.CancellationException ||
                (it is InterruptedIOException && it !is SocketTimeoutException) }
        ) {
            return SmbFailure.CANCELLED
        }
        // smbj reports an interrupt while it waits for credits as a bare runtime exception with no cause
        if (chain.any { it is SMBRuntimeException && (it.message ?: "").startsWith("Got interrupted") }) {
            return SmbFailure.CANCELLED
        }
        if (chain.any { it is SMB1NotSupportedException }) return SmbFailure.SMB1_ONLY
        chain.firstOrNull { it is SMBApiException }?.let { return classifyStatus((it as SMBApiException).statusCode, guest) }
        if (chain.any { it is UnknownHostException }) return SmbFailure.HOST_NOT_FOUND
        if (chain.any { it is ConnectException || it is NoRouteToHostException || it is PortUnreachableException }
        ) {
            return SmbFailure.HOST_UNREACHABLE
        }
        if (chain.any { it is TimeoutException || it is SocketTimeoutException }) return SmbFailure.TIMEOUT
        if (chain.any { it is TransportException || it is SocketException || it is EOFException }) {
            return SmbFailure.CONNECTION_LOST
        }
        // smbj reports use of a dropped connection/session as a bare runtime exception
        if (chain.any { it is SMBRuntimeException && (it.message ?: "").contains("closed", ignoreCase = true) }) {
            return SmbFailure.CONNECTION_LOST
        }
        return SmbFailure.PROTOCOL
    }

    /**
     * Turns any throwable into the IOException the player and scanner expect: an
     * [InterruptedIOException] for cancellation (so Media3 treats it as a cancelled load),
     * otherwise an [SmbException]. The message names only the failure kind and exception
     * types, never paths with credentials.
     */
    fun toIOException(t: Throwable, guest: Boolean = false, what: String = "smb"): IOException {
        // A cancellation leaves as InterruptedIOException, which callers treat as "stop quietly"
        if (t is SmbException && t.failure != SmbFailure.CANCELLED) return t
        val failure = classify(t, guest)
        if (failure == SmbFailure.CANCELLED) {
            return (t as? InterruptedIOException) ?: InterruptedIOException("$what cancelled").also { it.initCause(t) }
        }
        return SmbException(failure, "$what: $failure (${t.javaClass.simpleName}${statusSuffix(t)})", t)
    }

    /** The media-model exception for a failure, for [com.limelight.local.media.MediaSource] callers. */
    fun toSourceException(
        t: Throwable,
        itemId: String? = null,
        guest: Boolean = false,
        host: String = "",
        share: String = "",
    ): Exception {
        val e = toIOException(t, guest)
        if (e !is SmbException) return e
        return when {
            // The default "no item …" message keeps the path off the screen (the wall shows its own text)
            e.failure == SmbFailure.NOT_FOUND && itemId != null -> ItemNotFoundException(itemId)
            e.failure.needsSetup -> SmbSetupException(e.failure, e.message ?: e.failure.name, host, share)
            else -> SmbUnavailableException(e.failure, e.message ?: e.failure.name, e, host, share)
        }
    }

    internal fun causeChain(t: Throwable): List<Throwable> {
        val out = ArrayList<Throwable>()
        var c: Throwable? = t
        while (c != null && out.none { it === c } && out.size < 16) {
            out += c
            c = c.cause
        }
        return out
    }

    private fun statusSuffix(t: Throwable): String {
        val api = causeChain(t).firstOrNull { it is SMBApiException } as? SMBApiException ?: return ""
        return ", 0x" + java.lang.Long.toHexString(api.statusCode and 0xFFFFFFFFL)
    }
}
