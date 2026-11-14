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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The CONS-1 Praos header monitor's control flow: it evolves the maintained nonce as it follows,
 * checks the leader-stake threshold only where the issuer's stake is known (the snapshot epoch),
 * verifies the σ-independent chain (ocert/KES/VRF) elsewhere with the evolved nonce, and surfaces a
 * divergence when a header fails validation. (A header that genuinely <em>passes</em> needs real
 * KES/VRF/ocert crypto, exercised by the live-oracle soak; here we drive the deterministic monitor
 * logic — every synthetic header fails the crypto chain, so it is reported as a divergence. The
 * nonce-transition math itself is covered by NonceTest/PraosNonces.)
 */
final class HeaderMonitorTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway header with the given slot/issuer; opcert counter 0, protocol major 9. */
  private static byte[] header(long slot, byte[] issuerVkey) {
    return header(slot, issuerVkey, 0, 9);
  }

  /**
   * A Conway header [header_body, kes_sig] with the given slot, issuer, operational-cert counter
   * and protocol major version (other fields filler).
   */
  private static byte[] header(
      long slot, byte[] issuerVkey, long opcertCounter, long protocolMajor) {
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
        .writeUInt(opcertCounter) // 8 operational_cert: [hot_vkey, counter, kes_period, sigma]
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(protocolMajor)
        .writeUInt(0) // 9 [protocol_version major, minor]
        .writeBytes(filled(448, 0x88)) // body_signature (KES)
        .toByteArray();
  }

  /**
   * As {@link #header(long, byte[])} but with a real prev_hash (the parent's hash), not genesis.
   */
  private static byte[] headerWithPrevHash(long slot, byte[] issuerVkey, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeBytes(prevHash) // 2 prev_hash (the parent's header hash — not null)
        .writeBytes(issuerVkey) // 3 issuer cold vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert [output, proof]
        .writeUInt(4) // 6 block_body_size
        .writeBytes(filled(32, 0x55)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(0) // 8 operational_cert
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version]
        .writeBytes(filled(448, 0x88)) // body_signature (KES)
        .toByteArray();
  }

  @Test
  void labNonceIsThePrevHashNotThisHeadersOwnHash() {
    // Regression: the last-applied-block (lab) nonce is the header's PREV-hash (the parent's hash)
    // cast directly to a nonce — ouroboros-consensus reupdateChainDepState
    // (praosStateLabNonce = prevHashToNonce(hvPrevHash b)), NOT a re-hash of this header's own
    // bytes. Using this header's own hash was a one-block-off bug: it corrupted lastEpochBlock at
    // the next epoch boundary, and thus every epoch nonce computed from it — surfacing as
    // crypto-only header divergences from the first epoch after the snapshot whose nonce bean
    // computes itself (epoch 1326 on a Preview epoch-1324 snapshot).
    byte[] issuer = filled(32, 0xAB);
    byte[] prevHash = filled(32, 0xC1); // the parent's header hash
    byte[] hdr = headerWithPrevHash(100, issuer, prevHash);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100));
    m.check(hdr);
    assertEquals(
        new Nonce(prevHash), m.nonces().lab(), "lab nonce must be the prev-hash, used directly");
    assertNotEquals(
        new Nonce(Blake2b.hash256(hdr)),
        m.nonces().lab(),
        "lab must NOT be a re-hash of this header's own bytes (the one-block-off bug)");
  }

  @Test
  void aDuplicateOrEarlierSlotHeaderIsNotFoldedIntoTheNonce() {
    // Idempotency guard (the G1 double-fold fix): the follow loop can re-deliver a block (catch-up→
    // live overlap, batch re-fetch), so check() must skip a header at or before the last folded
    // slot.
    // Re-folding would double-count its VRF contribution into the evolving/candidate nonce and
    // corrupt the next self-evolved epoch nonce η (the live crypto-only divergence cascade).
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100));

    m.check(header(200, issuer));
    PraosNonces afterSlot200 = m.nonces();
    assertNotEquals(Nonce.NEUTRAL, afterSlot200.evolving(), "the first fold evolves the nonce");

    m.check(header(200, issuer)); // exact-slot duplicate → skipped
    assertEquals(afterSlot200, m.nonces(), "an exact-slot duplicate must not be folded again");

    m.check(header(150, issuer)); // earlier slot (out-of-order / rollback re-delivery) → skipped
    assertEquals(afterSlot200, m.nonces(), "a header before the last folded slot must be skipped");

    m.check(header(201, issuer)); // a new, later slot → folds
    assertNotEquals(afterSlot200, m.nonces(), "a new, later slot must fold and advance the nonce");
  }

  @Test
  void enforceModeHaltsOnAHeaderThatFailsValidation() {
    // HE-A1: a synthetic header (filler KES/VRF) fails the Praos crypto chain. In monitor mode that
    // is a logged divergence and the follow continues; in enforce mode it must HALT so the
    // single-peer follower never adopts a header bean rejects.
    byte[] issuer = filled(32, 0xAB);
    byte[] hdr = header(200, issuer);

    HeaderMonitor monitoring = monitor(0, distrWith(issuer, 1, 100));
    assertFalse(
        monitoring.check(hdr), "monitor mode: a failing header is reported (false), never thrown");

    HeaderMonitor enforcing = monitor(0, distrWith(issuer, 1, 100));
    enforcing.setEnforce(true);
    HeaderValidationException rejected =
        assertThrows(HeaderValidationException.class, () -> enforcing.check(hdr));
    assertEquals(200, rejected.slot(), "the rejection names the offending slot");
  }

  @Test
  void enforceModeHaltsOnAnOpcertCounterViolation() {
    // HE-A1 (CONS-5): a replayed/stale opcert counter is rejected in enforce mode. The issuer's
    // baseline counter is 5; a header carrying counter 3 (< 5) is a rotated-out KES key.
    byte[] issuer = filled(32, 0xCD);
    HeaderMonitor enforcing = monitor(0, distrWith(issuer, 1, 100), counters(issuer, 5));
    enforcing.setEnforce(true);
    assertThrows(
        HeaderValidationException.class,
        () -> enforcing.check(header(300, issuer, 3, 9)),
        "an opcert counter below the issuer's baseline halts in enforce mode");
  }

  @Test
  void enforcesLeadershipFromTheLiveDistributionPastTheSnapshotEpoch() {
    // HE-A2: past the snapshot epoch, leadership σ comes from the live per-epoch distribution (the
    // ledger-state tracker, wired via setLiveDistribution — FullNodeMain G1b), not the crypto-only
    // fallback. A header in epoch 1 whose issuer is in the LIVE distribution is leadership-checked;
    // failing the synthetic crypto it then halts in enforce mode — proving the live σ path is both
    // consulted and enforced (the single-peer follow no longer silently defers leadership).
    byte[] issuer = filled(32, 0xEE);
    long slotEpoch1 = EpochSchedule.forNetwork("preview").firstSlotOf(1) + 10;
    PoolDistribution liveE1 = distrWith(issuer, 1, 100);

    HeaderMonitor m = monitor(0, new PoolDistribution(List.of(), 0)); // empty snapshot distribution
    m.setLiveDistribution(epoch -> epoch == 1 ? Optional.of(liveE1) : Optional.empty());
    m.setEnforce(true);

    assertThrows(
        HeaderValidationException.class,
        () -> m.check(header(slotEpoch1, issuer)),
        "a leadership-checked header that fails crypto halts in enforce mode");
    assertTrue(
        m.leadershipCheckedCount() >= 1,
        "the live distribution's σ was consulted past the snapshot epoch (not crypto-only)");
  }

  @Test
  void enforceRefusesSilentCryptoOnlyDeferralWhenTheLiveDistributionIsUnwired() {
    // N-MED-05 (the A-HIGH-14 fail-closed discipline): under enforce, a header past the snapshot
    // epoch with NO live distribution wired must be a loud refusal — otherwise the monitor quietly
    // verifies ocert/KES/VRF only and a non-leader is never rejected, while the posture claims
    // "enforce". FullNodeMain wires setLiveDistribution unconditionally; this guards the wiring.
    byte[] issuer = filled(32, 0xAB);
    long slotEpoch1 = EpochSchedule.forNetwork("preview").firstSlotOf(1) + 10;

    HeaderMonitor enforcing = monitor(0, distrWith(issuer, 1, 100));
    enforcing.setEnforce(true); // deliberately no setLiveDistribution
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> enforcing.check(header(slotEpoch1, issuer)),
            "enforce + unwired live distribution past the snapshot epoch must refuse loudly");
    assertTrue(
        refused.getMessage().contains("setLiveDistribution"),
        "the refusal names the missing wiring");
    assertEquals(
        0, enforcing.currentEpoch(), "the refused header's epoch tick is unwound (η not ahead)");

    // In the snapshot epoch the static snapshot distribution covers σ — the wiring guard must NOT
    // fire (the synthetic header still fails crypto → HeaderValidationException, not the ISE).
    HeaderMonitor inSnapshotEpoch = monitor(0, distrWith(issuer, 1, 100));
    inSnapshotEpoch.setEnforce(true);
    assertThrows(
        HeaderValidationException.class,
        () -> inSnapshotEpoch.check(header(100, issuer)),
        "in the snapshot epoch the guard is silent — validation itself decides");

    // Monitor mode (enforce off) keeps the graceful crypto-only deferral: reported, never thrown.
    HeaderMonitor monitoring = monitor(0, distrWith(issuer, 1, 100));
    assertFalse(
        monitoring.check(header(slotEpoch1, issuer)),
        "monitor mode still degrades to crypto-only past the snapshot epoch");
    assertEquals(1, monitoring.checkedCount());
    assertEquals(0, monitoring.leadershipCheckedCount(), "crypto-only — leadership deferred");
  }

  @Test
  void aSameSlotConflictingHeaderIsNotSilentlyBlessed() {
    // DEF-3: the idempotency guard tolerates a re-delivered block (same slot AND same header — the
    // G1 nonce-double-fold fix, load-bearing for the catch-up→live overlap), but a DIFFERENT
    // header at an already-folded slot with no intervening rollback is a conflicting block
    // (same-slot equivocation or a follow-loop invariant breach), never a re-delivery — it must
    // not be silently blessed as "validated".
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100));
    byte[] first = header(200, issuer);
    m.check(first); // folded (fails crypto in monitor mode, but the state follows the chain)
    PraosNonces afterFirst = m.nonces();
    assertEquals(1, m.divergenceCount(), "the synthetic header's crypto failure is a divergence");

    assertTrue(m.check(first), "an exact re-delivery (same slot, same hash) is still tolerated");
    assertEquals(afterFirst, m.nonces(), "and not folded again");
    assertEquals(0, m.sameSlotConflictCount());

    byte[] conflicting = header(200, issuer, 1, 9); // same slot, different bytes → different hash
    assertFalse(m.check(conflicting), "a same-slot DIFFERENT header is refused, not skipped");
    assertEquals(1, m.sameSlotConflictCount());
    assertEquals(afterFirst, m.nonces(), "the conflicting header is never folded");
    assertEquals(
        1, m.divergenceCount(), "a same-slot conflict has its own counter, not a Praos divergence");
    assertTrue(
        m.headerDiverged(Blake2b.hash256(conflicting)),
        "flagged so a producer refuses to build on that tip");

    // Under enforce the conflict is refused like any other bad header, while the idempotent
    // re-delivery skip stays intact.
    m.setEnforce(true);
    assertTrue(m.check(first), "enforce does not break the idempotent re-delivery skip");
    assertThrows(
        HeaderValidationException.class,
        () -> m.check(header(200, issuer, 2, 9)),
        "enforce refuses a same-slot conflicting header");
    assertEquals(2, m.sameSlotConflictCount());
  }

  private static PoolDistribution distrWith(byte[] issuerVkey, long num, long den) {
    byte[] poolId = Blake2b.hash224(issuerVkey); // poolId = Blake2b-224(cold vkey)
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(poolId, filled(32, 0x01), num, den, 1_000_000)),
        1_000_000);
  }

  private static HeaderMonitor monitor(long snapshotEpoch, PoolDistribution distr) {
    return monitor(snapshotEpoch, distr, Map.of());
  }

  private static HeaderMonitor monitor(
      long snapshotEpoch, PoolDistribution distr, Map<String, Long> ocertCounters) {
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x0E)), // epoch
            Nonce.NEUTRAL, // evolving
            Nonce.NEUTRAL, // candidate
            Nonce.NEUTRAL, // lab
            Nonce.NEUTRAL); // lastEpochBlock
    return new HeaderMonitor(
        nonces,
        snapshotEpoch,
        EpochSchedule.forNetwork("preview"),
        distr,
        ocertCounters,
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432), // Preview k = 432
        129_600,
        62);
  }

  /** The opcert-counter map keyed as the monitor derives it: hex(Blake2b-224(issuer cold vkey)). */
  private static Map<String, Long> counters(byte[] issuerVkey, long counter) {
    return Map.of(HexFormat.of().formatHex(Blake2b.hash224(issuerVkey)), counter);
  }

  @Test
  void monitorMustReceiveTheUnwrappedConwayHeaderNotTheNs8Wrapper() {
    // Regression: the follow loop handed HeaderMonitor the ns8-wrapped chain-sync header
    // ([eraIndex, [header_body, kes_sig]]), but the monitor (and HeaderValidator) decode the BARE
    // Conway header ([header_body, kes_sig]) — so the ns8 bytes failed to decode every header and
    // CONS-1 silently validated NOTHING on the follow path (the unit tests fed bare headers, hiding
    // it). The fix: NodeFollower passes BlockHeader.decode(ns8).rawHeader(). This pins the contract
    // (the call-site itself is not unit-testable — BlockFetchClient is a final mux class).
    byte[] issuer = filled(32, 0xAB);
    byte[] bare = header(100, issuer); // slot 100 → snapshot epoch 0
    byte[] ns8 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockHeader.CONWAY_ERA) // the ns8 era index the chain-sync header carries
            .writeEncoded(bare)
            .toByteArray();

    // BlockHeader.decode unwraps ns8 to exactly the bare header the fix feeds the monitor.
    assertArrayEquals(bare, BlockHeader.decode(ns8).rawHeader());

    // The bug: the ns8-wrapped bytes fail to decode in the monitor → the header is never validated
    // (checkedCount stays 0 — check() returns early before reaching the verification step).
    HeaderMonitor buggy = monitor(0, distrWith(issuer, 1, 100));
    buggy.check(ns8);
    assertEquals(0, buggy.checkedCount(), "ns8-wrapped header fails to decode → CONS-1 never runs");

    // The fix: the unwrapped Conway header decodes and IS validated (checkedCount advances).
    HeaderMonitor fixed = monitor(0, distrWith(issuer, 1, 100));
    fixed.check(BlockHeader.decode(ns8).rawHeader());
    assertEquals(1, fixed.checkedCount(), "the unwrapped Conway header decodes and is validated");
  }

  @Test
  void verifiesWithLeadershipForAKnownIssuerInTheSnapshotEpoch() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100)); // snapshot epoch 0 (Preview)
    // slot 100 → epoch 0 (the snapshot epoch); the issuer is in the distribution → full validation
    // including the leader-stake threshold. The synthetic header has bogus crypto → it fails.
    boolean ok = m.check(header(100, issuer));
    assertFalse(ok, "a header with bogus crypto fails Praos validation");
    assertEquals(1, m.checkedCount());
    assertEquals(1, m.leadershipCheckedCount(), "leadership checked for a known in-epoch issuer");
    assertEquals(1, m.divergenceCount());
    assertEquals(0, m.currentEpoch(), "still in the snapshot epoch");
  }

  @Test
  void recordsTheDivergentHeaderHashSoAProducerCanAvoidForgingOnIt() {
    // G3 enforce-prep: a header that fails Praos validation has its identity hash recorded, so the
    // block producer can refuse to forge on a tip bean considers illegitimate. The hash is exactly
    // BlockHeader.headerHash == ChainDb tip hash (Blake2b-256 of the Conway header).
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100));
    byte[] hdr = header(100, issuer);
    assertFalse(
        m.headerDiverged(Blake2b.hash256(hdr)), "an unchecked header hash is not yet divergent");
    m.check(hdr); // bogus crypto → fails Praos validation
    assertEquals(1, m.divergenceCount());
    assertTrue(
        m.headerDiverged(Blake2b.hash256(hdr)), "the failed header's identity hash is recorded");
    assertFalse(m.headerDiverged(filled(32, 0x99)), "an unrelated hash is not divergent");
  }

  @Test
  void anOpcertCounterViolationIsFlaggedDivergentSoTheProducerAvoidsThatTip() {
    // G3: a header whose opcert counter breaks m ≤ n ≤ m+1 (CONS-5) must also be recorded in the
    // divergent-header set, so the producer's headerDiverged() check refuses to build on that tip —
    // not only the Praos crypto/leadership failures.
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100), counters(issuer, 5)); // baseline n=5
    byte[] hdr = header(100, issuer, 9, 9); // counter 9 ≫ 5..6 — a CONS-5 violation
    m.check(hdr);
    assertEquals(1, m.ocertViolationCount(), "counter 9 against baseline 5 is a CONS-5 violation");
    assertTrue(
        m.headerDiverged(Blake2b.hash256(hdr)),
        "an opcert-counter-divergent tip is flagged so the producer avoids it");
  }

  @Test
  void aFutureProtocolVersionIsObservedButNotAForgeBlockingDivergence() {
    // CONS-10: a header signalling a protocol major above bean's supported max is normal hard-fork
    // SIGNALLING — the network accepts it under the still-lower ENACTED version. bean OBSERVES it
    // (counts it) but must NOT treat it as a divergence, or in enforce mode the producer would
    // wrongly skip every signalled tip (the real false positive seen on Preview's PV12-over-enacted
    // -PV11 signalling, which made bean flag legitimate tips). The genuine "bean too old" condition
    // is ENACTED > supported, a separate check needing the enacted version from the ledger.
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor clean = monitor(0, distrWith(issuer, 1, 100));
    byte[] hdr = header(100, issuer, 0, HeaderMonitor.MAX_SUPPORTED_PROTOCOL_MAJOR + 1);
    long divsBefore = clean.divergenceCount();
    clean.check(hdr);
    assertEquals(
        1, clean.futureProtocolVersionCount(), "the signalled future PV is observed/counted");
    // The future-PV path itself contributes NO divergence: divergenceCount rises only by the crypto
    // failure every synthetic header has (1), not by an extra future-PV divergence. (A
    // crypto-passing
    // synthetic header can't be built in a unit test, so this is the isolable assertion: the count
    // did not gain a second divergence from the future-PV branch.)
    assertEquals(
        divsBefore + 1,
        clean.divergenceCount(),
        "future-PV signalling adds no divergence beyond the synthetic header's crypto failure");
  }

  @Test
  void anIssuerAbsentFromTheSnapshotDistributionIsJudgedAtZeroStake() {
    // C6: this test was verifiesCryptoOnlyForAnUnknownIssuer and asserted a leadership count of 0
    // here ("no leadership without σ"). That is the conflation C6 names: an issuer absent from a
    // distribution that IS in force does not have an unknown σ, it has σ = 0 (upstream
    // VRFKeyUnknown, Overlay.hs:203-206 at a8202cd7f3), so the leader threshold is applied to it.
    // The synthetic header still fails on its proofs first, as every header in this class does.
    byte[] knownIssuer = filled(32, 0xAB);
    byte[] otherIssuer = filled(32, 0xCD);
    HeaderMonitor m = monitor(0, distrWith(knownIssuer, 1, 100));
    // in-epoch (slot 100 → epoch 0): the snapshot distribution is in force, the issuer is not in it
    boolean ok = m.check(header(100, otherIssuer));
    assertFalse(ok);
    assertEquals(1, m.checkedCount());
    assertEquals(
        1, m.leadershipCheckedCount(), "an absent issuer is judged at σ = 0, not deferred");
    assertEquals(1, m.divergenceCount());
  }

  @Test
  void evolvesAcrossTheEpochBoundaryAndVerifiesCryptoOnly() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100));
    // slot 90000 is in epoch 1 (Preview epoch length 86400): the monitor ticks its nonce to epoch 1
    // and verifies the σ-independent chain (leadership deferred past the snapshot epoch).
    boolean ok = m.check(header(90_000, issuer));
    assertFalse(ok, "synthetic header fails the crypto chain");
    assertEquals(1L, m.currentEpoch(), "the monitor advanced to epoch 1");
    assertEquals(1, m.checkedCount());
    assertEquals(0, m.leadershipCheckedCount(), "leadership deferred past the snapshot epoch");
    assertEquals(1, m.divergenceCount());
  }

  @Test
  void checksLeadershipPastTheSnapshotEpochWhenTheLiveDistributionIsWired() {
    // G1b: with the live per-epoch distribution wired (the ledger-state tracker maintains it past
    // the snapshot epoch), leadership (σ) is checked instead of deferred — contrast
    // evolvesAcrossTheEpochBoundaryAndVerifiesCryptoOnly above, which has no live source.
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, new PoolDistribution(List.of(), 0)); // empty static snapshot distr
    m.setLiveDistribution(
        epoch -> epoch == 1L ? Optional.of(distrWith(issuer, 1, 100)) : Optional.empty());

    boolean ok =
        m.check(header(90_000, issuer)); // slot 90_000 → epoch 1, past the snapshot epoch 0
    assertFalse(ok, "synthetic header fails the crypto chain");
    assertEquals(1L, m.currentEpoch(), "the monitor advanced to epoch 1");
    assertEquals(
        1,
        m.leadershipCheckedCount(),
        "leadership checked via the live distribution past the snapshot epoch (G1b)");
  }

  // ---- CONS-5: operational-cert counter rule (m ≤ n ≤ m+1) ----

  @Test
  void acceptsAnInOrderOpcertCounter() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100), counters(issuer, 5));
    // counter 5 vs stored 5 → 5 ∈ [5,6], in order. (The synthetic crypto still fails verify, but
    // the
    // opcert-counter rule is a separate, σ-independent check.)
    m.check(header(100, issuer, 5, 9));
    assertEquals(1, m.ocertCheckedCount());
    assertEquals(0, m.ocertViolationCount(), "an in-order counter is not a violation");
  }

  @Test
  void flagsAReplayedOpcertCounter() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100), counters(issuer, 5));
    m.check(header(100, issuer, 3, 9)); // 3 < stored 5 → a replayed/rotated-out KES key
    assertEquals(1, m.ocertViolationCount(), "a counter below the stored value is a violation");
  }

  @Test
  void flagsASkippedOpcertCounter() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100), counters(issuer, 5));
    m.check(header(100, issuer, 7, 9)); // 7 > stored+1 (6) → skips ahead
    assertEquals(1, m.ocertViolationCount(), "a counter above m+1 is a violation");
  }

  @Test
  void hc11FlagsAFirstSeenCounterAboveUpstreamsDefaultBaseline() {
    // HC11: an issuer absent from the snapshot's (complete) counter map gets upstream's default
    // baseline 0 (Protocol/Praos.hs:648-671 at ouroboros-consensus 0ce94ef21): counter 2 skips it.
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100)); // no baseline counters
    m.setOcertBaselineComplete(true); // a cold snapshot boot: the snapshot's map is complete
    m.check(header(100, issuer, 2, 9));
    assertEquals(1, m.ocertViolationCount(), "first counter 2 against baseline 0 is a violation");
  }

  @Test
  void hc11AWarmRestartMonitorRecordsAFirstSeenCounterAsItComes() {
    // HC11 review follow-up: a warm restart re-seeds the monitor from the snapshot without the
    // stored chain, so an issuer registered after the snapshot may already be at counter 2 with no
    // entry here. That must not be a CONS-5 divergence (an enforcing follow would halt on it).
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100));
    assertFalse(m.ocertBaselineComplete(), "incomplete unless the boot declares it");
    m.check(header(100, issuer, 2, 9));
    assertEquals(0, m.ocertViolationCount(), "the first counter is recorded, not judged");
    m.check(header(101, issuer, 4, 9));
    assertEquals(1, m.ocertViolationCount(), "then CONS-5 applies from the recorded 2");
  }

  @Test
  void hc11AdmitsAFirstSeenCounterOfZeroOrOneAndRecordsIt() {
    byte[] zero = filled(32, 0xAB);
    byte[] one = filled(32, 0xAC);
    HeaderMonitor m = monitor(0, new PoolDistribution(List.of(), 0)); // no baseline counters
    m.setOcertBaselineComplete(true);
    m.check(header(100, zero, 0, 9));
    m.check(header(101, one, 1, 9));
    assertEquals(0, m.ocertViolationCount(), "0 and 1 are within baseline 0..1");
    m.check(header(102, one, 3, 9));
    assertEquals(1, m.ocertViolationCount(), "the recorded 1 now bounds the issuer to 1..2");
  }

  // ---- CONS-10: protocol-version bump detection ----

  @Test
  void tracksAProtocolVersionBump() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer, 1, 100)); // no baseline counters
    m.check(header(100, issuer, 0, 9)); // first header sets the seen major to 9 (no log)
    assertEquals(9L, m.maxProtocolMajorSeen());
    m.check(header(200, issuer, 0, 10)); // a PV 9 → 10 hard-fork bump on the followed chain
    assertEquals(10L, m.maxProtocolMajorSeen(), "the monitor tracks the advanced protocol version");
  }
}
