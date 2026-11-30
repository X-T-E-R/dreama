package com.limelight.local.dreamahost

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** SHA-256 of a certificate's DER encoding (spec "身份"). */
object Fingerprint {
    fun of(cert: X509Certificate): ByteArray = of(cert.encoded)
    fun of(der: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(der)
}

/**
 * Bitwise commitment math (spec "配对" step 3):
 *
 *     Ca_i = HMAC-SHA256(key=Na_i, "dreama-pair-c" ‖ fpC ‖ fpH ‖ u8 i ‖ u8 (0x80 | r_i))
 *     Cb_i = HMAC-SHA256(key=Nb_i, "dreama-pair-h" ‖ fpC ‖ fpH ‖ u8 i ‖ u8 (0x80 | r_i))
 */
object PairingCommitments {
    private val LABEL_C = "dreama-pair-c".toByteArray(StandardCharsets.US_ASCII)
    private val LABEL_H = "dreama-pair-h".toByteArray(StandardCharsets.US_ASCII)

    fun headset(nonce: ByteArray, fpC: ByteArray, fpH: ByteArray, round: Int, bit: Int): ByteArray =
        hmac(nonce, LABEL_C, fpC, fpH, round, bit)

    fun host(nonce: ByteArray, fpC: ByteArray, fpH: ByteArray, round: Int, bit: Int): ByteArray =
        hmac(nonce, LABEL_H, fpC, fpH, round, bit)

    /** r_i = (p >> i) & 1. */
    fun bit(pin: Int, round: Int): Int = (pin ushr round) and 1

    private fun hmac(key: ByteArray, label: ByteArray, fpC: ByteArray, fpH: ByteArray, round: Int, bit: Int): ByteArray {
        require(key.size == DreamaProtocol.PAIR_NONCE_BYTES)
        require(fpC.size == DreamaProtocol.FINGERPRINT_BYTES && fpH.size == DreamaProtocol.FINGERPRINT_BYTES)
        require(round in 0 until DreamaProtocol.PAIR_ROUNDS && (bit == 0 || bit == 1))
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(label)
        mac.update(fpC)
        mac.update(fpH)
        mac.update(round.toByte())
        mac.update((0x80 or bit).toByte())
        return mac.doFinal()
    }

    /**
     * Parses a PIN typed by the user: exactly [digits] ASCII digits (spaces ignored), value < 2^20.
     * Returns null when it is not a valid PIN.
     */
    fun parsePin(text: String, digits: Int = DreamaProtocol.PIN_DIGITS): Int? {
        val clean = text.filter { it != ' ' }
        if (clean.length != digits || clean.any { it !in '0'..'9' }) return null
        val v = clean.toIntOrNull() ?: return null
        return if (v < (1 shl DreamaProtocol.PAIR_ROUNDS)) v else null
    }
}

/** Typed results of a pairing attempt. */
sealed class PairingOutcome {
    data class Success(val record: TrustRecord) : PairingOutcome()
    /** PAIR_RESULT(1): the Mac found the PIN wrong (「PIN 不对或连接不安全」). */
    object WrongPinOrInsecure : PairingOutcome()
    /**
     * The headset's own check of the Mac's reveal failed (wrong PIN or a man in the middle). The Mac may still
     * be waiting on this round, so the user cancels it there and starts again from the headset for a new PIN.
     */
    object HostVerificationFailed : PairingOutcome()
    object TimedOut : PairingOutcome()
    data class Busy(val retryAfterSec: Int) : PairingOutcome()
    object RejectedOnHost : PairingOutcome()
    /** PAIR_RESULT(5): pairing is not open on the Mac (its 「配对新头显…」 window). No PIN was made. */
    object PairingClosed : PairingOutcome()
    /** The user dismissed the PIN prompt. */
    object Cancelled : PairingOutcome()
    data class ProtocolError(val detail: String) : PairingOutcome()
    data class ConnectionLost(val detail: String) : PairingOutcome()

    companion object {
        fun fromResult(result: Int, retryAfterSec: Int): PairingOutcome = when (result) {
            PairResultCode.WRONG_PIN -> WrongPinOrInsecure
            PairResultCode.TIMED_OUT -> TimedOut
            PairResultCode.BUSY -> Busy(retryAfterSec)
            PairResultCode.REJECTED -> RejectedOnHost
            PairResultCode.PAIRING_CLOSED -> PairingClosed
            else -> ProtocolError("unexpected PAIR_RESULT $result")
        }
    }
}

/**
 * Headset side of the 20-round commitment exchange, as a pure state machine. The caller sends whatever
 * [start] and [onMessage] return; a [Step.Finished] ends the attempt. Strict order: the headset reveals
 * Na_i only after it has received Cb_i, and checks Cb_i (constant-time) before committing to round i+1.
 */
class PairingClient(
    private val fpC: ByteArray,
    private val fpH: ByteArray,
    private val pin: Int,
    private val random: SecureRandom,
) {
    sealed class Step {
        data class Send(val message: ControlMessage) : Step()
        data class Finished(val outcome: Outcome) : Step()
    }

    /** Local verdicts; the session maps [Verified] to a stored trust record. */
    sealed class Outcome {
        /** All 20 rounds verified and the Mac answered PAIR_RESULT(0) to PAIR_DONE. */
        object Verified : Outcome()
        data class Failed(val outcome: PairingOutcome, val sendBye: Boolean) : Outcome()
    }

    private enum class Phase { IDLE, AWAIT_COMMIT_H, AWAIT_REVEAL_H, AWAIT_RESULT, DONE }

    private var phase = Phase.IDLE
    private var round = 0
    private var na = ByteArray(0)
    private var cb = ByteArray(0)

    init {
        require(pin in 0 until (1 shl DreamaProtocol.PAIR_ROUNDS))
        require(fpC.size == 32 && fpH.size == 32)
    }

    /** First commitment; call after PAIR_READY and PIN entry. */
    fun start(): Step {
        check(phase == Phase.IDLE)
        round = 0
        return commit()
    }

    private fun commit(): Step {
        na = ByteArray(DreamaProtocol.PAIR_NONCE_BYTES).also { random.nextBytes(it) }
        val ca = PairingCommitments.headset(na, fpC, fpH, round, PairingCommitments.bit(pin, round))
        phase = Phase.AWAIT_COMMIT_H
        return Step.Send(ControlMessage.PairCommit(ControlType.PAIR_COMMIT_C, round, ca))
    }

    fun onMessage(msg: ControlMessage): Step {
        if (phase == Phase.DONE) return protocolError("message after pairing finished")
        if (msg is ControlMessage.PairResult) return onResult(msg)
        return when (phase) {
            Phase.AWAIT_COMMIT_H -> {
                if (msg !is ControlMessage.PairCommit || msg.type != ControlType.PAIR_COMMIT_H || msg.round != round) {
                    return protocolError("expected PAIR_COMMIT_H($round), got ${describe(msg)}")
                }
                cb = msg.commitment.copyOf()
                phase = Phase.AWAIT_REVEAL_H
                Step.Send(ControlMessage.PairReveal(ControlType.PAIR_REVEAL_C, round, na))
            }
            Phase.AWAIT_REVEAL_H -> {
                if (msg !is ControlMessage.PairReveal || msg.type != ControlType.PAIR_REVEAL_H || msg.round != round) {
                    return protocolError("expected PAIR_REVEAL_H($round), got ${describe(msg)}")
                }
                val expected = PairingCommitments.host(msg.nonce, fpC, fpH, round, PairingCommitments.bit(pin, round))
                if (!MessageDigest.isEqual(expected, cb)) {
                    phase = Phase.DONE
                    return Step.Finished(Outcome.Failed(PairingOutcome.HostVerificationFailed, sendBye = true))
                }
                round++
                if (round < DreamaProtocol.PAIR_ROUNDS) {
                    commit()
                } else {
                    phase = Phase.AWAIT_RESULT
                    Step.Send(ControlMessage.PairDone(1))
                }
            }
            else -> protocolError("unexpected ${describe(msg)}")
        }
    }

    private fun onResult(msg: ControlMessage.PairResult): Step {
        val wasAwaitingResult = phase == Phase.AWAIT_RESULT
        phase = Phase.DONE
        if (msg.result == PairResultCode.OK) {
            return if (wasAwaitingResult) Step.Finished(Outcome.Verified)
            else Step.Finished(Outcome.Failed(PairingOutcome.ProtocolError("PAIR_RESULT(0) before PAIR_DONE"), true))
        }
        return Step.Finished(Outcome.Failed(PairingOutcome.fromResult(msg.result, msg.retryAfterSec), sendBye = false))
    }

    private fun protocolError(detail: String): Step {
        phase = Phase.DONE
        return Step.Finished(Outcome.Failed(PairingOutcome.ProtocolError(detail), sendBye = true))
    }

    private fun describe(msg: ControlMessage) = "type 0x${Integer.toHexString(msg.type)}"
}

/** What the headset remembers about a paired Mac. */
data class TrustRecord(
    val hostId: String,
    val hostName: String,
    /** SHA-256 of the Mac's certificate DER. */
    val hostFingerprint: ByteArray,
    val pairedAtMs: Long,
) {
    override fun equals(other: Any?): Boolean = other is TrustRecord && hostId == other.hostId &&
        hostName == other.hostName && hostFingerprint.contentEquals(other.hostFingerprint) &&
        pairedAtMs == other.pairedAtMs

    override fun hashCode(): Int = hostId.hashCode() * 31 + hostFingerprint.contentHashCode()

    override fun toString() = "TrustRecord(host=$hostId, name=$hostName, fp=${Hex.shortFingerprint(hostFingerprint)})"
}

/** Persistent trust records keyed by hostId. B2 provides a SharedPreferences implementation. */
interface TrustStore {
    fun get(hostId: String): TrustRecord?
    fun put(record: TrustRecord)
    fun remove(hostId: String)
    fun all(): List<TrustRecord>
}

class InMemoryTrustStore : TrustStore {
    private val map = ConcurrentHashMap<String, TrustRecord>()
    override fun get(hostId: String) = map[hostId]
    override fun put(record: TrustRecord) {
        map[record.hostId] = record
    }
    override fun remove(hostId: String) {
        map.remove(hostId)
    }
    override fun all() = map.values.toList()
}
