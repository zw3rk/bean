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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.consensus.peras.AnchoredFragmentView;
import com.zw3rk.bean.consensus.peras.FragmentPoint;
import com.zw3rk.bean.consensus.peras.PerasBoostedBlock;
import com.zw3rk.bean.consensus.peras.PerasCert;
import com.zw3rk.bean.consensus.peras.PerasCertStore;
import com.zw3rk.bean.consensus.peras.PerasCertVerifier;
import com.zw3rk.bean.consensus.peras.PerasChainOrder;
import com.zw3rk.bean.consensus.peras.PerasCommittee;
import com.zw3rk.bean.consensus.peras.PerasParams;
import com.zw3rk.bean.consensus.peras.PerasRational;
import com.zw3rk.bean.consensus.peras.PerasRoundNo;
import com.zw3rk.bean.consensus.peras.PerasVote;
import com.zw3rk.bean.consensus.peras.PerasVoteVerifier;
import com.zw3rk.bean.consensus.peras.PerasWeight;
import com.zw3rk.bean.consensus.peras.PerasWfa;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave P5 combined Leios+Peras adversarial soak gates not covered by the voting-loop/aggregator
 * and forge-budget suites: (6) a Peras weight boost on an unacquired Leios {@code CertRB} NEVER
 * overrides EB-withholding — with the boost OBSERVED mid-drive via the live {@code
 * PerasWeightSnapshot} supplier (and outweighing at {@code WeightedSelectView} level), the
 * {@link EbFoldingBlockSink} fold path still parks the CertRB body-only (never a certified
 * fold), identically to the EMPTY-snapshot control; and an unadopted boosted {@code CertRB}
 * does not vacuously satisfy VR-1B; and the CON-22 tail of (3) — a boosted fork diverging deeper
 * than length-{@code k} is still refused ({@link PerasChainOrder.FragmentDecision#ROLLBACK_TOO_DEEP}),
 * while the same boost within {@code k} wins.
 */
class PerasMultiNodeLeiosSoakTest {

  private static final PerasParams PARAMS =
      new PerasParams(
          2, 3, 90, 487, 30, new PerasWeight(15), PerasRational.of(3, 4), PerasRational.of(2, 100), 5);
  private static final long[] STAKES = {400, 350, 150, 60, 40};

  /** Records which {@link BlockSink} overload the decorator invoked. */
  private static final class Recording implements BlockSink {
    int calls2;
    int calls3;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      calls2++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      calls3++;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(new LedgerPoint(42, filled32(9)));
    }
  }

  private static byte[] filled32(int fill) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static byte[] poolId(int i) {
    byte[] id = new byte[28];
    Arrays.fill(id, (byte) (i + 1));
    return id;
  }

  private static BigInteger secretKey(int i) {
    return BlsVote.secretKeyFromSeed(("peras-p5-key-" + i).getBytes(StandardCharsets.US_ASCII));
  }

  private static PerasCommittee committee() {
    Nonce nonce = new Nonce(filled32(0x5A));
    List<PerasWfa.Entry> entries = new ArrayList<>();
    for (int i = 0; i < STAKES.length; i++) {
      entries.add(
          new PerasWfa.Entry(poolId(i), BigInteger.valueOf(STAKES[i]), BlsVote.publicKey(secretKey(i))));
    }
    return PerasCommittee.of(0, nonce, entries, 5);
  }

  /** A real round-{@code round} cert boosting {@code boosted} (seats 0,1,2 = 90% >= 77% quorum). */
  private static PerasCert certBoosting(PerasCommittee committee, long round, PerasBoostedBlock boosted) {
    List<PerasVote> votes = new ArrayList<>();
    for (int pool : new int[] {0, 1, 2}) {
      votes.add(
          PerasVoteVerifier.forgeVoteIfEligible(
                  committee, pool, secretKey(pool), new PerasRoundNo(round), boosted)
              .orElseThrow());
    }
    PerasCert cert = PerasCertVerifier.forgeCert(votes);
    assertTrue(new PerasCertVerifier(PARAMS).verify(committee, cert).valid());
    return cert;
  }

  /**
   * Drive announcer -> CertRB through a withholding sink, consulting {@code snapshots} for the
   * CertRB point's boost BETWEEN the two applies (H-7: the boost input is genuinely wired into
   * this drive, unlike the vacuous zero-arg helper it replaces). Returns {bodyOnlyCalls,
   * certifiedFolds, boostObservedForCertRb} where the third element is the snapshot weight
   * actually read at drive time — 15 with the boost armed, 0 for the EMPTY control.
   */
  private static int[] driveWithheldCertRb(
      java.util.function.Supplier<com.zw3rk.bean.consensus.peras.PerasWeightSnapshot> snapshots) {
    Recording rec = new Recording();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, ebHash) -> Optional.empty(),
            null,
            0,
            (announceSlot, ebHash) -> false);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1, 100, filled32(1), SyntheticLeiosBlocks.announcement(filled32(0x0E), 1082), false, null,
            List.of());
    sink.applyBlock(new LedgerPoint(100, announcer.headerHash()), announcer.block());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 111, announcer.headerHash(), null, true, SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    int boostObserved =
        (int) snapshots.get().weightOf(PerasBoostedBlock.ofPoint(111, certRb.headerHash()));
    sink.applyBlock(new LedgerPoint(111, certRb.headerHash()), certRb.block());
    return new int[] {rec.calls2, rec.calls3, boostObserved};
  }

  @Test
  void perasBoostNeverOverridesEbWithholdingAndUnadoptedCertRbFailsVr1b(@TempDir Path tmp)
      throws Exception {
    // The CertRB the adversary withholds the EB for: slot 111, its real header hash.
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1, 100, filled32(1), SyntheticLeiosBlocks.announcement(filled32(0x0E), 1082), false, null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 111, announcer.headerHash(), null, true, SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    PerasBoostedBlock boostedCertRb = PerasBoostedBlock.ofPoint(111, certRb.headerHash());

    try (PerasCertStore certs = PerasCertStore.open(tmp.resolve("peras"), PARAMS)) {
      certs.addCert(certBoosting(committee(), 1, boostedCertRb), 1L);
      assertEquals(15L, certs.weightSnapshot().weightOf(boostedCertRb), "the CertRB point is boosted");

      // Selection-level wiring (H-7): the boosted CertRB point genuinely outweighs the same
      // tip unboosted in a WeightedSelectView — the boost the sink drive below must ignore.
      var certRbFragment =
          AnchoredFragmentView.genesisAnchored(
              List.of(new FragmentPoint(111, certRb.headerHash(), 2)),
              new SelectView(2, 111, certRb.headerHash(), 0, filled32(4)));
      var boostedView =
          com.zw3rk.bean.consensus.peras.WeightedSelectView.of(certs.weightSnapshot(), certRbFragment);
      var plainView =
          com.zw3rk.bean.consensus.peras.WeightedSelectView.of(
              com.zw3rk.bean.consensus.peras.PerasWeightSnapshot.EMPTY, certRbFragment);
      assertTrue(boostedView.isPresent() && plainView.isPresent());
      assertTrue(
          boostedView.get().compareTotalWeightTo(plainView.get()) > 0,
          "boosted view outweighs plain view at selection level");

      // WITH the boost armed and OBSERVED mid-drive (15), the withheld CertRB still never
      // certified-folds: the sink applies announcer + body-only CertRB (2 body-only calls),
      // zero 3-arg certified folds. EB-parking is not bypassed by a Peras boost.
      int[] withBoost = driveWithheldCertRb(certs::weightSnapshot);
      assertEquals(15, withBoost[2], "drive observed the armed boost for the CertRB point");
      assertEquals(0, withBoost[1], "boosted CertRB must not fold its withheld EB");
      assertEquals(2, withBoost[0], "announcer + body-only CertRB");
      // Control: identical drive consulting an EMPTY snapshot (observed boost 0) — parking
      // posture identical; only the observed boost differs. Non-vacuous by construction.
      int[] withoutBoost =
          driveWithheldCertRb(() -> com.zw3rk.bean.consensus.peras.PerasWeightSnapshot.EMPTY);
      assertEquals(0, withoutBoost[2], "control drive observed no boost");
      assertEquals(withoutBoost[0], withBoost[0], "body-only posture identical without the boost");
      assertEquals(withoutBoost[1], withBoost[1], "certified-fold posture identical without the boost");

      // VR-1B: the boosted-but-unacquired CertRB satisfies nothing until it is actually on a
      // chain (volatile or immutable); once adopted onto the volatile chain it counts.
      assertFalse(
          certs.hasCertOnChain(new PerasRoundNo(1), (s, h) -> false, (s, h) -> false),
          "unacquired CertRB does not vacuously satisfy VR-1B");
      assertTrue(
          certs.hasCertOnChain(
              new PerasRoundNo(1),
              (s, h) -> s == 111 && Arrays.equals(h, certRb.headerHash()),
              (s, h) -> false),
          "adopted CertRB on the volatile chain satisfies VR-1B");
    }
  }

  @Test
  void boostedForkDeeperThanLengthKIsRefusedButWithinKHeals(@TempDir Path tmp) throws Exception {
    PerasBoostedBlock boosted = PerasBoostedBlock.ofPoint(90, filled32(7));
    try (PerasCertStore certs = PerasCertStore.open(tmp.resolve("peras"), PARAMS)) {
      certs.addCert(certBoosting(committee(), 1, boosted), 1L);
      var snapshot = certs.weightSnapshot();
      assertEquals(15L, snapshot.weightOf(boosted));
      var order = new PerasChainOrder(ChainOrder.conway());

      FragmentPoint anchor = new FragmentPoint(80, filled32(1), 10);
      AnchoredFragmentView candidate =
          AnchoredFragmentView.genesisAnchored(
              List.of(anchor, new FragmentPoint(90, filled32(7), 11)),
              new SelectView(11, 90, filled32(3), 0, filled32(4)));

      // Ours diverges 4 blocks deep (11..14) with k=3: adopting the boosted candidate would
      // roll back more than k — refused on LENGTH alone, boost notwithstanding (CON-22).
      AnchoredFragmentView oursDeep =
          AnchoredFragmentView.genesisAnchored(
              List.of(
                  anchor,
                  new FragmentPoint(81, filled32(21), 11),
                  new FragmentPoint(84, filled32(22), 12),
                  new FragmentPoint(87, filled32(23), 13),
                  new FragmentPoint(89, filled32(24), 14)),
              new SelectView(14, 89, filled32(3), 0, filled32(4)));
      assertEquals(
          PerasChainOrder.FragmentDecision.ROLLBACK_TOO_DEEP,
          order.evaluate(snapshot, oursDeep, candidate, 3),
          "boosted fork deeper than k is refused");

      // Same boost, ours only 2 deep (within k): the boosted candidate heals the fork.
      AnchoredFragmentView oursShallow =
          AnchoredFragmentView.genesisAnchored(
              List.of(
                  anchor,
                  new FragmentPoint(81, filled32(21), 11),
                  new FragmentPoint(84, filled32(22), 12)),
              new SelectView(12, 84, filled32(3), 0, filled32(4)));
      assertEquals(
          PerasChainOrder.FragmentDecision.PREFER_CANDIDATE,
          order.evaluate(snapshot, oursShallow, candidate, 3),
          "within k, the boosted shorter fork outweighs the longer unboosted one");
    }
  }
}
