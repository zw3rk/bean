/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-09, the {@code HeaderMonitor} half — a header the monitor <b>refuses</b> must not
 * leave the maintained Praos nonce state ahead of the chain.
 *
 * <p>{@code check} advances the maintained nonce across every epoch boundary the header's slot
 * crosses ({@code nonces = nonces.tickEpoch(); currentEpoch++}) <em>before</em> any crypto runs,
 * because the VRF check needs that epoch's η. In <b>enforce</b> mode a failed verdict throws — the
 * block is never adopted and this header is never folded — but the tick was not undone, and {@code
 * currentEpoch} is monotone, so η stayed permanently one or more epochs ahead. Every later
 * legitimate header is then scored against the wrong epoch nonce (the same class as #198/#201), and
 * the producer's {@code forEpoch} view goes null, so forging halts until a restart.
 * {@code HeaderSlotBound.MAX_SLOT_ADVANCE} bounds how FAR one header can push it; it does not
 * prevent the push.
 *
 * <p>{@code PeerHeaderValidator.verify} is the reference shape: it snapshots {@code nonces}/{@code
 * currentEpoch} before its tick and restores both on a false verdict.
 *
 * <p><b>Monitor mode is deliberately asymmetric</b>, and the last test pins that. There the follow
 * loop adopts the block regardless — {@code NodeFollower} discards this method's boolean; only the
 * enforce throw stops adoption — and {@code check} folds the header's VRF output into the nonce on
 * the way out. Undoing the tick there would make η <em>miss</em> a block that IS on the adopted
 * chain: the identical corruption in the opposite direction.
 *
 * <p>Reachability note: before the consensus-side ocert length gate, a malformed operational cert
 * threw out of the header crypto instead of arriving here as a {@code false} verdict, so this path
 * was harder to reach. It is an ordinary verdict now.
 */
final class Regression_ar09_header_monitor_restores_eta_on_reject {

  /** Preview: 86 400-slot epochs from slot 0. */
  private static final long EPOCH_LENGTH = 86_400L;

  /** A slot three epochs past the monitor's snapshot epoch, so the tick is unmistakable. */
  private static final long SLOT_IN_EPOCH_3 = 3 * EPOCH_LENGTH + 17;

  private static final byte[] ISSUER = filled(32, 0xAB);

  @Test
  void theFixtureHeaderReallyIsRejected() {
    // The premise of every test below: this filler header fails Praos validation. Asserted rather
    // than assumed, so a change that made it pass could never turn the rest into vacuous greens.
    HeaderMonitor m = monitor(0);
    assertFalse(m.check(header(SLOT_IN_EPOCH_3, ISSUER, 0)), "the fixture header must be rejected");
  }

  @Test
  void enforceRestoresTheNonceStateWhenAPraosVerdictRejectsAHeader() {
    HeaderMonitor m = monitor(0);
    m.setEnforce(true);
    // Wired-but-empty σ source: this regression exercises the crypto-only Praos verdict past the
    // snapshot epoch. Leaving the source UNWIRED under enforce is now a loud IllegalStateException
    // (N-MED-05), which would mask the HeaderValidationException this test pins.
    m.setLiveDistribution(epoch -> Optional.empty());
    PraosNonces beforeNonces = m.nonces();
    byte[] beforeEta = m.liveEpochNonce();
    byte[] beforeCandidate = m.nextEpochNonce();
    assertEquals(0L, m.currentEpoch(), "precondition: the monitor starts at its snapshot epoch");

    assertThrows(
        HeaderValidationException.class, () -> m.check(header(SLOT_IN_EPOCH_3, ISSUER, 0)));

    assertEquals(
        0L,
        m.currentEpoch(),
        "a refused header is never adopted, so the epoch counter must not have advanced — it is"
            + " monotone, so an advance here is permanent");
    assertEquals(beforeNonces, m.nonces(), "no part of the maintained nonce state may change");
    assertArrayEquals(beforeEta, m.liveEpochNonce(), "η is byte-identical");
    assertArrayEquals(beforeCandidate, m.nextEpochNonce(), "the candidate nonce is byte-identical");
  }

  @Test
  void enforceRestoresTheNonceStateWhenTheOpcertCounterRejectsAHeader() {
    // The other enforce throw in the same method (CONS-5), which sits between the tick and the
    // crypto verdict and therefore leaked exactly the same state.
    HeaderMonitor m = monitor(0, Map.of(issuerHex(ISSUER), 5L));
    m.setEnforce(true);
    PraosNonces beforeNonces = m.nonces();
    byte[] beforeEta = m.liveEpochNonce();
    byte[] beforeCandidate = m.nextEpochNonce();

    // counter 0 against a recorded baseline of 5 violates m <= n <= m+1 (a replayed KES key).
    assertThrows(
        HeaderValidationException.class, () -> m.check(header(SLOT_IN_EPOCH_3, ISSUER, 0)));

    assertEquals(0L, m.currentEpoch(), "the epoch counter must not have advanced");
    assertEquals(beforeNonces, m.nonces(), "no part of the maintained nonce state may change");
    assertArrayEquals(beforeEta, m.liveEpochNonce(), "η is byte-identical");
    assertArrayEquals(beforeCandidate, m.nextEpochNonce(), "the candidate nonce is byte-identical");
  }

  @Test
  void aMonitorThatRefusedAHeaderIsStateIdenticalToOneThatNeverSawIt() {
    // The consequence, stated as an equivalence: after the refusal the monitor must be
    // indistinguishable from a pristine one, because nothing about the rejected header joined the
    // chain. This is what "η never comes back" cost — the two diverged forever.
    HeaderMonitor refused = monitor(0);
    refused.setEnforce(true);
    // Wired-but-empty σ source, as above (N-MED-05): keep the crypto-only Praos verdict path.
    refused.setLiveDistribution(epoch -> Optional.empty());
    HeaderMonitor pristine = monitor(0);

    assertThrows(
        HeaderValidationException.class, () -> refused.check(header(SLOT_IN_EPOCH_3, ISSUER, 0)));

    assertEquals(pristine.currentEpoch(), refused.currentEpoch(), "same epoch");
    assertEquals(pristine.nonces(), refused.nonces(), "same maintained nonce state");
    assertArrayEquals(pristine.liveEpochNonce(), refused.liveEpochNonce(), "same η");
    assertArrayEquals(pristine.nextEpochNonce(), refused.nextEpochNonce(), "same candidate");
  }

  @Test
  void monitorModeStillFollowsTheAdoptedChainAcrossTheBoundary() {
    // Deliberate asymmetry, pinned so the enforce fix above can never be "generalised" into monitor
    // mode by a later reader. Monitor mode does not stop adoption (the follow loop discards the
    // boolean), and check() folds the header on the way out — so the tick MUST stand, or η would
    // miss a block that is on the chain.
    HeaderMonitor m = monitor(0);
    PraosNonces before = m.nonces();

    assertFalse(m.check(header(SLOT_IN_EPOCH_3, ISSUER, 0)), "monitor reports the divergence");

    assertEquals(
        3L, m.currentEpoch(), "monitor mode follows the chain the follow loop is adopting anyway");
    assertNotEquals(before, m.nonces(), "and folds the adopted header into the nonce");
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String issuerHex(byte[] issuerVkey) {
    return HexFormat.of().formatHex(Blake2b.hash224(issuerVkey));
  }

  /** A Conway header [header_body, kes_sig] at {@code slot} with the given opcert counter. */
  private static byte[] header(long slot, byte[] issuerVkey, long opcertCounter) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(issuerVkey) // 3 issuer cold vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert [output, proof]
        .writeUInt(4) // 6 block_body_size
        .writeBytes(filled(32, 0x55)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(opcertCounter) // 8 operational_cert [hot_vkey, counter, kes_period, sigma]
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version major, minor]
        .writeBytes(filled(448, 0x88)) // body_signature (KES)
        .toByteArray();
  }

  private static PoolDistribution distrWith(byte[] issuerVkey) {
    byte[] poolId = Blake2b.hash224(issuerVkey); // poolId = Blake2b-224(cold vkey)
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(poolId, filled(32, 0x01), 1, 100, 1_000_000)),
        1_000_000);
  }

  private static HeaderMonitor monitor(long snapshotEpoch) {
    return monitor(snapshotEpoch, Map.of());
  }

  private static HeaderMonitor monitor(long snapshotEpoch, Map<String, Long> ocertCounters) {
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x0E)), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
    return new HeaderMonitor(
        nonces,
        snapshotEpoch,
        EpochSchedule.forNetwork("preview"),
        distrWith(ISSUER),
        ocertCounters,
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432),
        129_600,
        62);
  }
}
