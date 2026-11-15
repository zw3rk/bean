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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The new (non-crypto) machinery of {@link PeerHeaderValidator}: per-candidate nonce evolution,
 * epoch ticking, the opcert-counter rule (CONS-5), undo-log rollback, fast-forward through trusted
 * headers, and the leadership-gating policy. The crypto chain itself is injected (a stub here) and
 * separately covered by {@code HeaderValidatorTest}.
 */
final class PeerHeaderValidatorTest {

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final byte[] ISSUER_B = filled(28, 0xB2);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A stub crypto chain: accept/reject by flag, recording the nonce + leadership flag it sees. */
  private static final class StubCrypto implements PeerHeaderValidator.HeaderCrypto {
    boolean accept = true;
    final List<byte[]> noncesSeen = new ArrayList<>();
    final List<Boolean> leadershipSeen = new ArrayList<>();

    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        com.zw3rk.bean.ledger.conway.Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      noncesSeen.add(epochNonce);
      leadershipSeen.add(checkLeadership);
      return accept;
    }
  }

  private static BlockHeader header(long slot, byte[] issuer, long opcert, int vrf, int rawSeed) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot, // blockNo (irrelevant to the validator)
        slot,
        new byte[0],
        issuer,
        filled(64, vrf),
        1L,
        filled(32, 0x44),
        opcert,
        9L,
        0L,
        new byte[] {(byte) rawSeed, (byte) slot});
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)), // epoch
        new Nonce(filled(32, 0x02)), // evolving
        new Nonce(filled(32, 0x03)), // candidate
        new Nonce(filled(32, 0x04)), // lab
        new Nonce(filled(32, 0x05))); // lastEpochBlock
  }

  private static PeerHeaderValidator validator(
      StubCrypto crypto, long snapshotEpoch, Map<String, PoolDistribution.PoolStake> stake) {
    return new PeerHeaderValidator(
        seed(), 0L, new HashMap<>(), snapshotEpoch, stake, TEN_SLOT_EPOCHS, 2L, crypto, 100);
  }

  @Test
  void admitsValidHeaders() {
    PeerHeaderValidator v = validator(new StubCrypto(), -1L, Map.of());
    assertTrue(v.verify(header(5, ISSUER_A, 0, 0x20, 1)));
    assertTrue(v.verify(header(6, ISSUER_A, 0, 0x20, 2)));
    assertEquals(0L, v.currentEpoch());
  }

  @Test
  void rejectsWhenTheCryptoChainFailsAndLeavesStateUnchanged() {
    StubCrypto crypto = new StubCrypto();
    crypto.accept = false;
    PeerHeaderValidator v = validator(crypto, -1L, Map.of());
    byte[] nonceBefore = v.epochNonce();
    assertFalse(v.verify(header(5, ISSUER_A, 0, 0x20, 1)));
    assertEquals(0L, v.currentEpoch());
    assertArrayEquals(nonceBefore, v.epochNonce(), "a rejected header must not advance the nonce");
  }

  @Test
  void emitsAStructuredHeaderCryptoViolationAttributedToTheIssuerOnReject() {
    // The owner directive: a KES/VRF/op-cert failure on a peer's header is attributable — logged
    // with the issuing pool (the header-layer peer identity) and counted — even with DIAG off.
    StubCrypto crypto = new StubCrypto();
    crypto.accept = false;
    PeerHeaderValidator v = validator(crypto, -1L, Map.of());
    AtomicReference<ProtocolViolation> seen = new AtomicReference<>();
    ProtocolViolationLog log = ProtocolViolationLog.counting(seen::set);
    v.setViolationLog(log);

    assertFalse(v.verify(header(5, ISSUER_A, 0, 0x20, 1)));

    ProtocolViolation violation = seen.get();
    assertEquals(ProtocolViolationType.HEADER_CRYPTO, violation.type());
    assertEquals("issuer:" + HexFormat.of().formatHex(ISSUER_A), violation.peer());
    assertTrue(violation.detail().contains("slot 5"), "the detail names the offending slot");
    assertEquals(1, log.count(ProtocolViolationType.HEADER_CRYPTO));
  }

  @Test
  void rejectsAnOperationalCertCounterRegression() {
    PeerHeaderValidator v = validator(new StubCrypto(), -1L, Map.of());
    assertTrue(v.verify(header(5, ISSUER_A, 5, 0x20, 1))); // first counter: m=null, ok
    assertTrue(v.verify(header(6, ISSUER_A, 6, 0x20, 2))); // m=5, n=6 ok
    assertFalse(v.verify(header(7, ISSUER_A, 4, 0x20, 3)), "n < m is a replayed KES key");
    assertFalse(v.verify(header(7, ISSUER_A, 8, 0x20, 4)), "n > m+1 skips ahead");
  }

  @Test
  void hc11FirstSeenCounterAboveOneIsRefusedWhenTheSeedMapIsComplete() {
    // HC11: upstream reads an issuer with no counter as `Just 0` when staked and refuses it when
    // not (Protocol/Praos.hs:648-671 at ouroboros-consensus 0ce94ef21), so a first counter of 2 is
    // refused either way. A snapshot-seeded validator has upstream's complete map.
    PeerHeaderValidator v = validator(new StubCrypto(), -1L, Map.of());
    v.setOcertBaselineComplete(true);
    AtomicReference<ProtocolViolation> seen = new AtomicReference<>();
    v.setViolationLog(ProtocolViolationLog.counting(seen::set));
    assertFalse(v.verify(header(5, ISSUER_A, 2, 0x20, 1)), "first counter 2 skips baseline 0");
    assertTrue(seen.get().detail().contains("opcert-counter"), seen.get().detail());
    // The refusal left no counter behind: 0 and 1 are still the admissible first counters.
    assertTrue(v.verify(header(6, ISSUER_A, 1, 0x20, 2)), "first counter 1 = baseline 0 + 1");
    assertTrue(v.verify(header(7, ISSUER_B, 0, 0x20, 3)), "first counter 0 = baseline 0");
    assertFalse(v.verify(header(8, ISSUER_B, 2, 0x20, 4)), "the recorded 0 bounds the next to 1");
  }

  @Test
  void hc11FirstSeenCounterIsRecordedAsIsWhenTheSeedMapMayBeIncomplete() {
    // A from-genesis seed folds no TPraos/Babbage header, so an issuer last seen there has no
    // entry although upstream has its counter; its honest counter (here 5) must still be admitted.
    PeerHeaderValidator v = validator(new StubCrypto(), -1L, Map.of());
    assertFalse(v.ocertBaselineComplete(), "incomplete is the default");
    assertTrue(v.verify(header(5, ISSUER_A, 5, 0x20, 1)));
    assertFalse(v.verify(header(6, ISSUER_A, 7, 0x20, 2)), "then CONS-5 applies from 5");
  }

  @Test
  void hc11ACompleteSeedStillJudgesARecordedIssuerAgainstItsOwnCounter() {
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            seed(),
            0L,
            new HashMap<>(Map.of(HexFormat.of().formatHex(ISSUER_A), 7L)),
            -1L,
            Map.of(),
            TEN_SLOT_EPOCHS,
            2L,
            new StubCrypto(),
            100);
    v.setOcertBaselineComplete(true);
    assertFalse(v.verify(header(5, ISSUER_A, 1, 0x20, 1)), "1 < recorded 7: replay");
    assertTrue(v.verify(header(6, ISSUER_A, 8, 0x20, 2)), "8 = recorded 7 + 1");
  }

  @Test
  void hc11TheSnapshotFactoryWrapperDeclaresTheSeedComplete() {
    java.util.function.Supplier<PeerHeaderValidator> factory =
        () -> validator(new StubCrypto(), -1L, Map.of());
    assertFalse(factory.get().ocertBaselineComplete());
    assertTrue(
        MultiPeerFollowBoot.withCompleteOcertBaseline(factory).get().ocertBaselineComplete());
  }

  @Test
  void ticksTheEpochAndRollbackRestoresThePreTickState() {
    PeerHeaderValidator v = validator(new StubCrypto(), -1L, Map.of());
    assertTrue(v.verify(header(5, ISSUER_A, 0, 0x20, 1))); // epoch 0
    byte[] epoch0Nonce = v.epochNonce();
    assertTrue(v.verify(header(15, ISSUER_A, 0, 0x20, 2))); // slot 15 → epoch 1
    assertEquals(1L, v.currentEpoch());

    v.rollbackTo(5); // undo the slot-15 header
    assertEquals(0L, v.currentEpoch(), "the epoch tick was undone");
    assertArrayEquals(epoch0Nonce, v.epochNonce(), "the pre-tick epoch nonce is restored");
  }

  @Test
  void rollbackRestoresTheOpcertBaselineSoAnHonestForkIsNotFalselyRejected() {
    PeerHeaderValidator v = validator(new StubCrypto(), -1L, Map.of());
    v.verify(header(5, ISSUER_A, 5, 0x20, 1)); // baseline 5
    v.verify(header(6, ISSUER_A, 6, 0x20, 2)); // baseline 6
    v.rollbackTo(5); // undo the counter-6 header → baseline back to 5
    // A fork block at the same height with counter 5 is now valid again (5 ≤ 5 ≤ 6).
    assertTrue(v.verify(header(6, ISSUER_A, 5, 0x20, 9)));
  }

  @Test
  void fastForwardAdvancesStateWithoutValidating() {
    StubCrypto crypto = new StubCrypto();
    crypto.accept = false; // even though crypto would reject, fast-forward does not validate
    PeerHeaderValidator v = validator(crypto, -1L, Map.of());
    v.fastForwardThrough(
        List.of(header(5, ISSUER_A, 0, 0x20, 1), header(15, ISSUER_A, 0, 0x20, 2)));
    assertEquals(1L, v.currentEpoch(), "fast-forward evolved through the epoch boundary");
    assertTrue(crypto.noncesSeen.isEmpty(), "fast-forward never calls the crypto chain");
  }

  @Test
  void checksLeadershipWheneverADistributionIsInForce() {
    // A2 (2026-09-08 review): the gate is on the DISTRIBUTION being in force, not on the issuer
    // appearing in it. This test previously asserted `false` for the middle case — an issuer
    // absent from the in-force snapshot distribution — which is the conflation A2 identifies: an
    // absent issuer in an available, settled distribution has a definite sigma = 0, which is a
    // definite negative verdict rather than an absence of one. It is now checked (and rejected on
    // sigma = 0), while the epoch-1 case still skips because no distribution is in force there.
    StubCrypto crypto = new StubCrypto();
    Map<String, PoolDistribution.PoolStake> stake =
        Map.of(
            HexFormat.of().formatHex(ISSUER_A),
            new PoolDistribution.PoolStake(ISSUER_A, new byte[32], 1, 100, 1));
    PeerHeaderValidator v = validator(crypto, 0L, stake); // snapshot epoch = 0

    v.verify(header(5, ISSUER_A, 0, 0x20, 1)); // epoch 0, included issuer  → leadership checked
    v.verify(header(6, ISSUER_B, 0, 0x20, 2)); // epoch 0, absent issuer    → checked, sigma = 0
    v.verify(header(15, ISSUER_A, 0, 0x20, 3)); // epoch 1, no distribution → not checked

    assertEquals(List.of(true, true, false), crypto.leadershipSeen);
  }

  @Test
  void checksLeadershipPastTheSnapshotEpochViaTheLiveDistribution() {
    // G1b: with the live per-epoch distribution wired (the shared ledger-state tracker), leadership
    // (σ) is checked past the snapshot epoch on the multi-peer path too — contrast the third
    // verify above, which gets no leadership without a live source.
    StubCrypto crypto = new StubCrypto();
    PeerHeaderValidator v = validator(crypto, 0L, Map.of()); // snapshot epoch 0, empty static stake
    PoolDistribution livePd =
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(ISSUER_A, new byte[32], 1, 100, 1)), 100);
    v.setLiveDistribution(epoch -> epoch == 1L ? Optional.of(livePd) : Optional.empty());

    v.verify(header(15, ISSUER_A, 0, 0x20, 1)); // slot 15 → epoch 1, past the snapshot epoch 0
    assertEquals(
        List.of(true),
        crypto.leadershipSeen,
        "leadership checked past the snapshot epoch via the live distribution (G1b)");
  }

  /** A live source serving {@code pd} for every epoch, with a fixed σ-settled frontier (#149). */
  private static PoolDistributionSource source(PoolDistribution pd, long settledFrontier) {
    return new PoolDistributionSource() {
      @Override
      public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
        return Optional.of(pd);
      }

      @Override
      public long currentEpoch() {
        return settledFrontier;
      }

      @Override
      public long leadershipSettledEpoch() {
        return settledFrontier;
      }
    };
  }

  @Test
  void skipsLeadershipForAnEpochBeyondTheSettledFrontier() {
    // #149: the header-first follow reaches an epoch whose σ is NOT yet settled (frontier = 0 < the
    // header's epoch 1). The leader-stake threshold must be SKIPPED (crypto verified with
    // checkLeadership=false) — asserting it on the not-yet-settled `mark` is what false-rejected a
    // canonical block and wedged the follow.
    StubCrypto crypto = new StubCrypto();
    PeerHeaderValidator v = validator(crypto, 0L, Map.of());
    PoolDistribution livePd =
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(ISSUER_A, new byte[32], 1, 100, 1)), 100);
    v.setLiveDistribution(source(livePd, /* settledFrontier */ 0L));
    v.verify(header(15, ISSUER_A, 0, 0x20, 1)); // slot 15 → epoch 1 > frontier 0
    assertEquals(
        List.of(false),
        crypto.leadershipSeen,
        "leadership skipped for an epoch beyond the settled frontier (no catch-up false-reject)");
  }

  @Test
  void assertsLeadershipForAnEpochWithinTheSettledFrontier() {
    // At/near the live tip the frontier covers the header's epoch ⇒ σ is immutable ⇒ leadership IS
    // asserted (the security check is preserved exactly where it matters).
    StubCrypto crypto = new StubCrypto();
    PeerHeaderValidator v = validator(crypto, 0L, Map.of());
    PoolDistribution livePd =
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(ISSUER_A, new byte[32], 1, 100, 1)), 100);
    v.setLiveDistribution(source(livePd, /* settledFrontier */ 1L));
    v.verify(header(15, ISSUER_A, 0, 0x20, 1)); // slot 15 → epoch 1 <= frontier 1
    assertEquals(
        List.of(true), crypto.leadershipSeen, "leadership asserted within the settled frontier");
  }

  @Test
  void regression149_canonicalBlockNotFalseRejectedWhileItsEpochIsUnsettled() {
    // The #149 wedge: during catch-up the per-peer validator reaches an epoch whose σ (the fresh
    // `mark`) under-counts the issuer, so the leader-stake threshold FAILS for a CANONICAL block →
    // every peer banned → hard wedge. A crypto that fails iff leadership is asserted reproduces it.
    // With the settled-frontier gate the block is admitted on its ocert/KES/VRF chain while the
    // epoch is unsettled (no false-reject); once settled, leadership is enforced again.
    PeerHeaderValidator.HeaderCrypto leadershipFails =
        (raw, nonce, sigma, checkLeadership, registeredVrfKeyHash) -> !checkLeadership;
    PoolDistribution livePd =
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(ISSUER_A, new byte[32], 1, 100, 1)), 100);

    PeerHeaderValidator unsettled =
        new PeerHeaderValidator(
            seed(), 0L, new HashMap<>(), 0L, Map.of(), TEN_SLOT_EPOCHS, 2L, leadershipFails, 100);
    unsettled.setLiveDistribution(source(livePd, /* frontier */ 0L)); // epoch 1 unsettled
    assertTrue(
        unsettled.verify(header(15, ISSUER_A, 0, 0x20, 1)),
        "a canonical block is admitted while its epoch is unsettled — no false-reject, no wedge");

    PeerHeaderValidator settled =
        new PeerHeaderValidator(
            seed(), 0L, new HashMap<>(), 0L, Map.of(), TEN_SLOT_EPOCHS, 2L, leadershipFails, 100);
    settled.setLiveDistribution(source(livePd, /* frontier */ 1L)); // epoch 1 settled
    assertFalse(
        settled.verify(header(15, ISSUER_A, 0, 0x20, 1)),
        "leadership is still enforced once the epoch is settled (a genuinely non-leading header"
            + " is rejected)");
  }

  @Test
  void passesTheEvolvedEpochNonceToTheCryptoChain() {
    StubCrypto crypto = new StubCrypto();
    PeerHeaderValidator v = validator(crypto, -1L, Map.of());
    v.verify(header(5, ISSUER_A, 0, 0x20, 1)); // epoch 0
    v.verify(header(15, ISSUER_A, 0, 0x20, 2)); // epoch 1 — a different epoch nonce
    assertEquals(2, crypto.noncesSeen.size());
    assertFalse(
        Arrays.equals(crypto.noncesSeen.get(0), crypto.noncesSeen.get(1)),
        "the epoch nonce handed to crypto changes across the boundary");
  }

  /**
   * Regression: {@code foldBlock} recorded each block's OWN hash as the lab nonce, but
   * ouroboros-consensus {@code reupdateChainDepState} uses {@code prevHashToNonce(prevHash)} — the
   * PARENT's hash. The lab becomes the next tick's {@code lastEpochBlock}, which combines with the
   * candidate to form the epoch nonce — so the wrong lab corrupts every self-computed epoch nonce
   * from the SECOND boundary on (100% header divergence past the boundary on the live --peers
   * path). The other fixtures mask it with a constant own-hash + empty prev-hash; this one uses a
   * linked chain (each block's prev-hash = the previous block's own hash) across two boundaries.
   */
  @Test
  void boundaryEpochNonceUsesEachBlocksPrevHashNotItsOwnHash() {
    StubCrypto crypto = new StubCrypto();
    PeerHeaderValidator v = validator(crypto, -1L, Map.of());

    // Epoch length 10, freeze window 2 ⇒ the candidate tracks then freezes at slot ≥ 8 each epoch.
    // Two self-computed boundaries (0→1→2) so the lab recorded in epoch 0 reaches the epoch nonce.
    List<BlockHeader> chain = new ArrayList<>();
    byte[] prev = filled(32, 0x66); // a non-empty prev for the first block (distinct from own hash)
    int[][] plan = {
      {5, 0x20}, {7, 0x21}, {8, 0x22}, {15, 0x23}, {17, 0x24}, {18, 0x25}, {25, 0x26}
    };
    for (int[] p : plan) {
      BlockHeader h = headerWithPrev(p[0], ISSUER_A, 0, p[1], p[0], prev);
      chain.add(h);
      prev = h.headerHash(); // link: the next block's prev-hash is this block's own hash
    }
    for (BlockHeader h : chain) {
      assertTrue(
          v.verify(h), "the stub crypto accepts; we are exercising the nonce evolution only");
    }
    byte[] etaAtSecondBoundary =
        crypto.noncesSeen.get(crypto.noncesSeen.size() - 1); // η at slot 25

    byte[] correct = referenceEtaAt(chain, 25L, true); // evolved with the PREV-hash lab (reference)
    byte[] buggy = referenceEtaAt(chain, 25L, false); // evolved with the OWN-hash lab (the old bug)
    assertArrayEquals(
        correct,
        etaAtSecondBoundary,
        "η at the second self-computed boundary must use the prev-hash lab"
            + " (reupdateChainDepState)");
    assertFalse(
        Arrays.equals(buggy, etaAtSecondBoundary),
        "and must differ from the own-hash value the bug produced (else the test can't catch it)");
  }

  private static BlockHeader headerWithPrev(
      long slot, byte[] issuer, long opcert, int vrf, int rawSeed, byte[] prevHash) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot, // blockNo (irrelevant to the validator)
        slot,
        prevHash,
        issuer,
        filled(64, vrf),
        1L,
        filled(32, 0x44),
        opcert,
        9L,
        0L,
        new byte[] {(byte) rawSeed, (byte) slot});
  }

  /**
   * Evolve the seed nonces over {@code chain} exactly as the validator does (tick at each boundary,
   * then {@code applyBlock}), returning the epoch nonce in force AT {@code targetSlot} (after that
   * block's tick, before its fold). {@code usePrevHash} selects the correct prev-hash lab vs the
   * buggy own-hash lab.
   */
  private static byte[] referenceEtaAt(
      List<BlockHeader> chain, long targetSlot, boolean usePrevHash) {
    PraosNonces n = seed();
    long epoch = 0;
    for (BlockHeader h : chain) {
      while (epoch < TEN_SLOT_EPOCHS.epochOf(h.slot())) {
        n = n.tickEpoch();
        epoch++;
      }
      if (h.slot() == targetSlot) {
        return n.epoch().value();
      }
      byte[] lab = usePrevHash ? h.prevHash() : h.headerHash();
      Nonce labNonce = (lab == null || lab.length == 0) ? Nonce.NEUTRAL : new Nonce(lab);
      n =
          n.applyBlock(
              h.vrfOutput(), labNonce, h.slot(), TEN_SLOT_EPOCHS.firstSlotOf(epoch + 1), 2L);
    }
    throw new IllegalStateException("targetSlot not in chain");
  }
}
