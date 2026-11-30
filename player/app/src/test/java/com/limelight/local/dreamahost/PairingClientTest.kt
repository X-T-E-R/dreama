package com.limelight.local.dreamahost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom

/** The headset pairing state machine against a scripted Mac (spec "配对"). */
class PairingClientTest {
    private val fpC = ByteArray(32) { 0x0C }
    private val fpH = ByteArray(32) { 0x0E }
    private val rnd = SecureRandom()

    /** Honest Mac side of the commitment exchange; [pin] may differ from the headset's. */
    private class MacSide(val fpC: ByteArray, val fpH: ByteArray, val pin: Int) {
        private val rnd = SecureRandom()
        var round = 0
        private var ca = ByteArray(0)
        var nb = ByteArray(0)
        var verifiedRounds = 0
        var failed = false

        /** Returns the Mac's replies to one headset message. */
        fun on(msg: ControlMessage): List<ControlMessage> = when {
            msg is ControlMessage.PairCommit && msg.type == ControlType.PAIR_COMMIT_C -> {
                assertEquals(round, msg.round)
                ca = msg.commitment
                nb = ByteArray(16).also { rnd.nextBytes(it) }
                listOf(ControlMessage.PairCommit(ControlType.PAIR_COMMIT_H, round,
                    PairingCommitments.host(nb, fpC, fpH, round, PairingCommitments.bit(pin, round))))
            }
            msg is ControlMessage.PairReveal && msg.type == ControlType.PAIR_REVEAL_C -> {
                val expect = PairingCommitments.headset(msg.nonce, fpC, fpH, round, PairingCommitments.bit(pin, round))
                if (!MessageDigest.isEqual(expect, ca)) {
                    failed = true
                    listOf(ControlMessage.PairResult(1, 0))
                } else {
                    verifiedRounds++
                    val r = round++
                    listOf(ControlMessage.PairReveal(ControlType.PAIR_REVEAL_H, r, nb))
                }
            }
            msg is ControlMessage.PairDone -> listOf(ControlMessage.PairResult(if (verifiedRounds == 20) 0 else 1, 0))
            else -> error("unexpected $msg")
        }
    }

    /** Runs the exchange to completion; returns the outcome and every message the headset sent. */
    private fun drive(client: PairingClient, mac: (ControlMessage) -> List<ControlMessage>):
        Pair<PairingClient.Outcome, List<ControlMessage>> {
        val sent = ArrayList<ControlMessage>()
        val inbox = ArrayDeque<ControlMessage>()
        var step = client.start()
        while (true) {
            when (val s = step) {
                is PairingClient.Step.Finished -> return s.outcome to sent
                is PairingClient.Step.Send -> {
                    sent += s.message
                    inbox.addAll(mac(s.message))
                }
            }
            step = client.onMessage(inbox.removeFirst())
        }
    }

    @Test
    fun twentyRoundsSucceedWithTheRightPin() {
        val mac = MacSide(fpC, fpH, 123456)
        val (outcome, sent) = drive(PairingClient(fpC, fpH, 123456, rnd), mac::on)
        assertEquals(PairingClient.Outcome.Verified, outcome)
        assertEquals(20, mac.verifiedRounds)
        assertEquals(41, sent.size) // 20 × (commit, reveal) + PAIR_DONE
        assertEquals(ControlMessage.PairDone(1), sent.last())
        // Strict order: commit i, reveal i, commit i+1, ...
        for (i in 0 until 20) {
            val c = sent[2 * i] as ControlMessage.PairCommit
            val r = sent[2 * i + 1] as ControlMessage.PairReveal
            assertEquals(ControlType.PAIR_COMMIT_C, c.type); assertEquals(i, c.round)
            assertEquals(ControlType.PAIR_REVEAL_C, r.type); assertEquals(i, r.round)
        }
        // Nonces are fresh per round.
        val nonces = sent.filterIsInstance<ControlMessage.PairReveal>().map { Hex.encode(it.nonce) }.toSet()
        assertEquals(20, nonces.size)
    }

    @Test
    fun wrongPinIsCaughtByTheMac() {
        // PINs differ in bit 0: the Mac rejects the headset's first reveal.
        val mac = MacSide(fpC, fpH, 123457)
        val (outcome, sent) = drive(PairingClient(fpC, fpH, 123456, rnd), mac::on)
        assertEquals(PairingClient.Outcome.Failed(PairingOutcome.WrongPinOrInsecure, sendBye = false), outcome)
        assertTrue(mac.failed)
        assertEquals(2, sent.size)
    }

    @Test
    fun wrongPinIsCaughtByTheHeadsetWhenTheMacRevealsFirst() {
        // A Mac that reveals its nonce without checking the headset's (or an attacker guessing the PIN): the
        // headset's own check of Cb fails in the first round whose bit differs (bit 5: 123456 vs 123424).
        val wrongPin = 123456 xor (1 shl 5)
        val mac = MacSide(fpC, fpH, wrongPin)
        val (outcome, sent) = drive(PairingClient(fpC, fpH, 123456, rnd)) { m ->
            if (m is ControlMessage.PairReveal) {
                // Reveal regardless of the headset's bit.
                val replies = mac.on(m)
                if (replies.single() is ControlMessage.PairResult) {
                    mac.round++
                    listOf(ControlMessage.PairReveal(ControlType.PAIR_REVEAL_H, mac.round - 1, mac.nb))
                } else replies
            } else mac.on(m)
        }
        // The headset caught it itself: the Mac may still wait on this round, so the user is told to cancel it there.
        assertEquals(PairingClient.Outcome.Failed(PairingOutcome.HostVerificationFailed, sendBye = true), outcome)
        assertEquals("stopped in round 5", 12, sent.size)
    }

    @Test
    fun differentFingerprintsOnEachSideFail() {
        // What a TLS man-in-the-middle produces: each side binds the certificates it actually sees.
        val mitmH = ByteArray(32) { 0x66 }
        val mac = MacSide(fpC, fpH, 123456)
        val (outcome, _) = drive(PairingClient(fpC, mitmH, 123456, rnd), mac::on)
        assertEquals(PairingClient.Outcome.Failed(PairingOutcome.WrongPinOrInsecure, sendBye = false), outcome)
    }

    @Test
    fun outOfOrderMessagesAreProtocolErrors() {
        fun failsWith(vararg script: ControlMessage) {
            val c = PairingClient(fpC, fpH, 1, rnd)
            c.start()
            var last: PairingClient.Step? = null
            for (m in script) {
                last = c.onMessage(m)
                if (last is PairingClient.Step.Finished) break
            }
            val o = (last as PairingClient.Step.Finished).outcome as PairingClient.Outcome.Failed
            assertTrue("$o", o.outcome is PairingOutcome.ProtocolError)
            assertTrue(o.sendBye)
            // Anything after the end is also an error and never a crash.
            assertTrue(c.onMessage(ControlMessage.PairDone(1)) is PairingClient.Step.Finished)
        }
        val cb = ControlMessage.PairCommit(ControlType.PAIR_COMMIT_H, 0, ByteArray(32))
        // Reveal before commit.
        failsWith(ControlMessage.PairReveal(ControlType.PAIR_REVEAL_H, 0, ByteArray(16)))
        // Wrong round.
        failsWith(ControlMessage.PairCommit(ControlType.PAIR_COMMIT_H, 1, ByteArray(32)))
        // Commit twice.
        failsWith(cb, cb)
        // The headset's own message types echoed back.
        failsWith(ControlMessage.PairCommit(ControlType.PAIR_COMMIT_C, 0, ByteArray(32)))
        // Success before PAIR_DONE.
        failsWith(ControlMessage.PairResult(0, 0))
        failsWith(cb, ControlMessage.PairResult(0, 0))
        // Unrelated message mid-exchange.
        failsWith(ControlMessage.Status(0, 0, 0, 0, 0, 0))
    }

    @Test
    fun revealIsOnlySentAfterTheMacCommitted() {
        val c = PairingClient(fpC, fpH, 42, rnd)
        val first = c.start() as PairingClient.Step.Send
        assertTrue(first.message is ControlMessage.PairCommit)
        val second = c.onMessage(ControlMessage.PairCommit(ControlType.PAIR_COMMIT_H, 0, ByteArray(32))) as PairingClient.Step.Send
        val reveal = second.message as ControlMessage.PairReveal
        assertEquals(ControlType.PAIR_REVEAL_C, reveal.type)
        // The nonce is not printed.
        assertFalse(reveal.toString().contains(Hex.encode(reveal.nonce)))
        // The revealed nonce opens the first commitment for bit 0 of 42 (= 0).
        val commit = first.message as ControlMessage.PairCommit
        assertTrue(PairingCommitments.headset(reveal.nonce, fpC, fpH, 0, 0).contentEquals(commit.commitment))
    }

    @Test
    fun macRefusalsAreTyped() {
        fun outcome(result: Int, retry: Int): PairingOutcome {
            val c = PairingClient(fpC, fpH, 1, rnd)
            c.start()
            val s = c.onMessage(ControlMessage.PairResult(result, retry)) as PairingClient.Step.Finished
            return ((s.outcome) as PairingClient.Outcome.Failed).outcome
        }
        assertEquals(PairingOutcome.WrongPinOrInsecure, outcome(1, 0))
        assertEquals(PairingOutcome.TimedOut, outcome(2, 0))
        assertEquals(PairingOutcome.Busy(60), outcome(3, 60))
        assertEquals(PairingOutcome.RejectedOnHost, outcome(4, 0))
        assertEquals(PairingOutcome.PairingClosed, outcome(5, 0))
        assertTrue(outcome(9, 0) is PairingOutcome.ProtocolError)
    }

    @Test
    fun pairingNotOpenOnTheMacIsItsOwnOutcomeAndCrossesTheWire() {
        // Result 5 answers PAIR_START outside the Mac's pairing window; the decoder takes it as is.
        val frame = ControlCodec.frame(ControlMessage.PairResult(PairResultCode.PAIRING_CLOSED, 0))
        val decoded = ControlFrameDecoder().feed(frame, 0, frame.size).single()
        assertEquals(ControlMessage.PairResult(5, 0), decoded)
        assertEquals(PairingOutcome.PairingClosed, PairingOutcome.fromResult(5, 0))
        assertEquals(DreamaEndKind.PAIR_CLOSED, DreamaEndKind.of(EndReason.PairingFailed(PairingOutcome.PairingClosed)))
        assertFalse(DreamaEndKind.PAIR_CLOSED.retriable)
    }

    @Test
    fun pinParsing() {
        // One constant for the session, the keypad and the parser; six digits fit the 20 pairing rounds.
        assertEquals(6, DreamaProtocol.PIN_DIGITS)
        assertTrue(999_999 < (1 shl DreamaProtocol.PAIR_ROUNDS))
        assertEquals(123456, PairingCommitments.parsePin("123456"))
        assertEquals(123456, PairingCommitments.parsePin("123 456"))
        assertEquals(7, PairingCommitments.parsePin("000007"))
        assertEquals(999999, PairingCommitments.parsePin("999999"))
        assertNull(PairingCommitments.parsePin("12345"))
        assertNull(PairingCommitments.parsePin("1234567"))
        assertNull(PairingCommitments.parsePin("12a456"))
        assertNull(PairingCommitments.parsePin("１２３４５６")) // full-width digits are not ASCII
        assertNull(PairingCommitments.parsePin(""))
    }

    @Test
    fun trustStore() {
        val s = InMemoryTrustStore()
        assertNull(s.get("a"))
        val r = TrustRecord("a", "Mac", ByteArray(32) { 1 }, 5)
        s.put(r)
        assertEquals(r, s.get("a"))
        assertEquals(listOf(r), s.all())
        assertFalse("fingerprint shortened in logs", r.toString().contains(Hex.encode(r.hostFingerprint)))
        s.remove("a")
        assertTrue(s.all().isEmpty())
    }
}
