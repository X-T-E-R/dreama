package com.limelight.local.smb

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.InterruptedIOException

/**
 * Media3 data source for `smb://` URLs (see [SmbPaths.toUrl]).
 *
 * - Opens at [DataSpec.position] and knows the length from the open, so seeking is a new
 *   open at the new position, no reading through.
 * - Pipelined read-ahead ([ReadAhead]) keeps several large READs in flight.
 * - Media3 cancels a load by interrupting the loading thread; waits map that to
 *   [InterruptedIOException] at once, and [close] never waits for the server.
 * - A dropped connection mid-read (Wi-Fi blip, server idle disconnect) reconnects and
 *   resumes at the same byte, up to [MAX_REOPENS] times per open.
 *
 * Holds no Context: credentials come from [resolve], which the factory backs with the
 * application-context [SmbStore].
 */
@UnstableApi
class SmbDataSource(
    private val resolve: (SmbPaths.Parsed) -> SmbServerConfig?,
    private val opener: RemoteFileOpener,
    private val tuning: ReadAhead.Tuning = ReadAhead.Tuning(),
) : BaseDataSource(/* isNetwork = */ true) {

    private var uri: Uri? = null
    private var cfg: SmbServerConfig? = null
    private var path: String = "/"
    private var file: RemoteFile? = null
    private var ahead: ReadAhead? = null
    private var end = 0L
    private var opened = false
    private var reopens = 0

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        reopens = 0
        transferInitializing(dataSpec)
        val parsed = SmbPaths.parse(dataSpec.uri.toString())
            ?: throw DataSourceException("not an smb url", PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        val config = resolve(parsed)
            ?: throw DataSourceException(
                notRetriable(
                    SmbSetupException(
                        SmbFailure.AUTH_FAILED, "smb: no saved source for this share",
                        SmbPaths.formatHost(parsed.host), parsed.share,
                    ),
                    SmbFailure.AUTH_FAILED,
                ),
                PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            )
        cfg = config
        path = parsed.path
        val f = try {
            opener.open(config, parsed.path)
        } catch (e: IOException) {
            throw toDataSourceException(e, config, parsed.path)
        }
        if (dataSpec.position > f.length) {
            f.close()
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        file = f
        val available = f.length - dataSpec.position
        val bounded = dataSpec.length != C.LENGTH_UNSET.toLong()
        end = dataSpec.position + if (bounded) minOf(dataSpec.length, available) else available
        ahead = ReadAhead(f, dataSpec.position, end, tuning)
        opened = true
        transferStarted(dataSpec)
        return end - dataSpec.position
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val reader = ahead ?: throw IOException("smb read on a closed data source")
        while (true) {
            val n = try {
                (ahead ?: reader).read(buffer, offset, length)
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: IOException) {
                val failure = (e as? SmbException)?.failure ?: SmbErrors.classify(e)
                if ((failure.reconnectable || failure == SmbFailure.TIMEOUT) && reopens < MAX_REOPENS) {
                    reopen()
                    continue
                }
                throw toDataSourceException(e, cfg, path)
            }
            if (n < 0) return C.RESULT_END_OF_INPUT
            bytesTransferred(n)
            return n
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        ahead?.cancel()
        ahead = null
        file?.close()
        file = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    /** Reconnects and continues at the byte the failed read was waiting for. */
    private fun reopen() {
        reopens++
        val at = ahead?.position ?: return
        ahead?.cancel()
        file?.invalidate()
        file?.close()
        file = null
        ahead = null
        val f = try {
            opener.open(cfg ?: throw IOException("smb reopen without config"), path)
        } catch (e: IOException) {
            throw toDataSourceException(e, cfg, path)
        }
        file = f
        end = minOf(end, f.length)
        ahead = ReadAhead(f, at, end, tuning)
    }

    class Factory(
        private val resolve: (SmbPaths.Parsed) -> SmbServerConfig?,
        private val opener: RemoteFileOpener = SmbjFileOpener(),
        private val tuning: ReadAhead.Tuning = ReadAhead.Tuning(),
    ) : DataSource.Factory {
        private var listener: TransferListener? = null

        /** Credentials from the application-context store; the [context] itself is not kept. */
        constructor(context: Context) : this(storeResolver(context))

        fun setTransferListener(l: TransferListener?): Factory = apply { listener = l }

        override fun createDataSource(): SmbDataSource =
            SmbDataSource(resolve, opener, tuning).also { ds -> listener?.let(ds::addTransferListener) }
    }

    companion object {
        const val MAX_REOPENS = 2

        fun storeResolver(context: Context): (SmbPaths.Parsed) -> SmbServerConfig? {
            val store = SmbStore.of(context)
            return { parsed -> store.resolve(parsed) }
        }

        fun isSmb(uri: Uri?): Boolean = uri?.scheme.equals(SmbPaths.SCHEME, ignoreCase = true)

        /**
         * Media3's exception with an error code, around the wall's domain exception
         * ([SmbSetupException], [SmbUnavailableException], ItemNotFoundException) so the player
         * shows the same sentence the add-source form does, with the host and share in it.
         *
         * Failures only a settings change fixes, a file that is not there and a host name that
         * does not resolve fail the playback on the first attempt (see [SmbNotRetriableException]);
         * network trouble and a file in use keep Media3's retries.
         */
        fun toDataSourceException(e: IOException, cfg: SmbServerConfig? = null, path: String? = null): IOException {
            if (e is InterruptedIOException || e is DataSourceException) return e
            val failure = (e as? SmbException)?.failure ?: SmbErrors.classify(e, cfg?.guest ?: false)
            val code = when (failure) {
                SmbFailure.HOST_UNREACHABLE, SmbFailure.HOST_NOT_FOUND, SmbFailure.CONNECTION_LOST,
                SmbFailure.SESSION_EXPIRED ->
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                SmbFailure.TIMEOUT -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                SmbFailure.NOT_FOUND -> PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
                SmbFailure.AUTH_FAILED, SmbFailure.GUEST_REJECTED, SmbFailure.SHARE_NOT_FOUND,
                SmbFailure.ACCESS_DENIED -> PlaybackException.ERROR_CODE_IO_NO_PERMISSION
                else -> PlaybackException.ERROR_CODE_IO_UNSPECIFIED
            }
            val domain = SmbErrors.toSourceException(
                e,
                itemId = path,
                guest = cfg?.guest ?: false,
                host = cfg?.let { SmbPaths.formatHost(it.host) }.orEmpty(),
                share = cfg?.share.orEmpty(),
            )
            // Only a name that has never resolved in this process is "not found" (SmbHostResolver):
            // one that did and now does not gives its last address, so a Wi-Fi drop is unreachable
            // and retried, and this is a typo, which the next seconds will not fix
            val fatal = failure.needsSetup || failure == SmbFailure.NOT_FOUND || failure == SmbFailure.HOST_NOT_FOUND
            return DataSourceException(if (fatal) notRetriable(domain, failure) else domain, code)
        }

        /**
         * Puts the not-retriable marker under [domain] (as its cause), so the domain exception
         * stays the DataSourceException's direct cause for the player and wall to find. An
         * unavailable share already carries the smbj error; it moves under the marker.
         */
        internal fun notRetriable(domain: Exception, failure: SmbFailure): Exception {
            val marker = SmbNotRetriableException(failure)
            if (domain.cause == null && runCatching { domain.initCause(marker) }.isSuccess) return domain
            if (domain is SmbUnavailableException) {
                marker.initCause(domain.cause)
                return SmbUnavailableException(domain.failure, domain.message ?: failure.name, marker, domain.host, domain.share)
            }
            return marker.also { it.initCause(domain) }
        }
    }
}

/**
 * Marks an SMB load that trying again cannot fix: a refused account, a missing share, an
 * SMB1-only server, a file that is not there, a host name that has never resolved. Media3's DefaultLoadErrorHandlingPolicy never
 * retries a load with a FileNotFoundException anywhere in its cause chain, so with this in the
 * chain the first failed open fails the playback, instead of logging in again (and maybe
 * getting the account locked) on every retry. Nothing else in Dreama looks for it.
 */
class SmbNotRetriableException(val failure: SmbFailure) :
    java.io.FileNotFoundException("smb: $failure, not retried")

/**
 * Sends `smb://` to [SmbDataSource] and everything else to [fallback] (Media3's
 * DefaultDataSource with the app's HTTP stack), decided per open.
 */
@UnstableApi
class SmbRoutingDataSource(
    private val fallback: DataSource,
    private val smb: DataSource,
) : DataSource {
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        fallback.addTransferListener(transferListener)
        smb.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val target = if (SmbDataSource.isSmb(dataSpec.uri)) smb else fallback
        active = target
        return target.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        (active ?: throw IOException("read before open")).read(buffer, offset, length)

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()

    override fun close() {
        val a = active
        active = null
        a?.close()
    }

    class Factory(
        private val fallback: DataSource.Factory,
        private val smb: DataSource.Factory,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            SmbRoutingDataSource(fallback.createDataSource(), smb.createDataSource())
    }
}
