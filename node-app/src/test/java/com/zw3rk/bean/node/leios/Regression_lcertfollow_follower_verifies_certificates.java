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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * L-CERTFOLLOW: a node that does not produce verifies Leios certificates against a committee built
 * from its own ledger state, with the upstream rule for which epoch's committee applies.
 *
 * <p>Before the fix a pure follower had no committee: every certificate was UNVERIFIABLE and every
 * certified EB was left out of its ledger. The committee is taken from the <b>parent's</b> epoch
 * (upstream {@code Forker.applyBlock} reads {@code getLeiosCommittee} of the pre-tick parent
 * state), and a certificate that fails against bean's committee is never a rejection, because
 * bean's committee is not proven equal to the network's.
 */
final class Regression_lcertfollow_follower_verifies_certificates {

  /** 100-slot epochs: slot 199 is epoch 1, slot 205 is epoch 2. */
  private static final long EPOCH_LENGTH = 100;

  private static final long TAU_NUM = 3;
  private static final long TAU_DEN = 4;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) 0xF0;
    b[27] = (byte) n;
    return b;
  }

  /**
   * Three keyed pools, stakes 100/200/300, seated by descending stake: seats {0, 1} hold 500 of 600
   * ≥ τ = 3/4.
   */
  private static final List<PoolStake> POOLS =
      List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300));

  /** The same pools but another key set: the committee of a different epoch. */
  private static final List<PoolStake> OTHER_POOLS =
      List.of(new PoolStake(pid(4), 100), new PoolStake(pid(5), 200), new PoolStake(pid(6), 300));

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, TAU_NUM, TAU_DEN);

  private static LeiosFollowerCertVerifier.EpochCommittee committeeOf(List<PoolStake> pools) {
    return LeiosFollowerCertVerifier.fromLedger(
            () -> 0, e -> Optional.of(LeiosTestStake.keyed(pools)), e -> PARAMS)
        .apply(0)
        .orElseThrow();
  }

  /** A respin certificate over {@code parentHash} signed by the pools at {@code signerSeats}. */
  private static byte[] certBy(
      LeiosFollowerCertVerifier.EpochCommittee c, List<Integer> signerSeats, byte[] parentHash) {
    byte[] preimage = LeiosVoteTally.preimage(parentHash);
    List<byte[]> sigs = new ArrayList<>();
    for (int seat : signerSeats) {
      BigInteger sk = LeiosTestStake.secretFor(c.committee().member(seat).orElseThrow().poolId());
      sigs.add(BlsVote.signDemoVote(sk, preimage));
    }
    return new LeiosCert(
            LeiosCert.bitfield(c.committee().size(), signerSeats),
            BlsVote.aggregateSignatures(sigs))
        .encode();
  }

  /** Epoch 1 has {@code POOLS}' committee, epoch 2 has {@code OTHER_POOLS}'; nothing else. */
  private static LongFunction<Optional<LeiosFollowerCertVerifier.EpochCommittee>> twoEpochs(
      AtomicInteger builds) {
    LeiosFollowerCertVerifier.EpochCommittee e1 = committeeOf(POOLS);
    LeiosFollowerCertVerifier.EpochCommittee e2 = committeeOf(OTHER_POOLS);
    return epoch -> {
      builds.incrementAndGet();
      return epoch == 1 ? Optional.of(e1) : epoch == 2 ? Optional.of(e2) : Optional.empty();
    };
  }

  private static LeiosFollowerCertVerifier verifier(AtomicInteger builds) {
    return new LeiosFollowerCertVerifier(slot -> slot / EPOCH_LENGTH, twoEpochs(builds));
  }

  private static final class RecordingSink implements BlockSink {
    final List<LedgerPoint> applied = new ArrayList<>();
    final List<List<byte[]>> closures = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      applied.add(point);
      closures.add(certifiedClosure);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(p -> p.slot() > point.slot());
    }
  }

  /**
   * Announcer at slot 199 (epoch 1), CertRB at slot 205 (epoch 2) carrying a certificate signed
   * under {@code signers}' committee. Returns the recording sink after both blocks.
   */
  private static RecordingSink followAcrossTheBoundary(
      EbFoldingBlockSink.CertVerifier verifier, List<PoolStake> signers) {
    RecordingSink rec = new RecordingSink();
    byte[] announcedEb = filled(32, 0x0E);
    List<byte[]> closure = List.of(new byte[] {0x11, 0x22});
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, eb) -> Arrays.equals(eb, announcedEb) ? Optional.of(closure) : Optional.empty(),
            verifier);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            199,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(199L, announcer.headerHash()), announcer.block());
    byte[] cert = certBy(committeeOf(signers), List.of(0, 1), announcer.headerHash());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(2, 205, announcer.headerHash(), null, true, cert, List.of());
    sink.applyBlock(new LedgerPoint(205L, certRb.headerHash()), certRb.block());
    return rec;
  }

  /**
   * (+) THE finding. A follower with a ledger-built committee folds the EB of a certificate that
   * verifies. Before the fix the sink never gave the verifier the parent's slot, so it could not
   * pick a committee and the certified EB was left out of the follower's ledger.
   */
  @Test
  void aFollowerFoldsTheClosureOfAVerifiedCertificate() {
    LeiosFollowerCertVerifier v = verifier(new AtomicInteger());
    RecordingSink rec = followAcrossTheBoundary(v, POOLS);

    assertEquals(2, rec.applied.size(), "both blocks apply");
    assertEquals(1, rec.closures.size(), "the certified EB's closure is folded");
    assertEquals(1, v.verifiedCount(), v.statusLine());
  }

  /**
   * (+/−) The committee is the PARENT's epoch. The CertRB is in epoch 2 but its announcing parent
   * is in epoch 1, and upstream checks against the parent's pre-tick state. A certificate signed by
   * epoch 1's committee verifies; the same RB certified by epoch 2's committee does not.
   */
  @Test
  void theCommitteeIsTheAnnouncingParentsEpochNotTheCertifyingBlocks() {
    byte[] parent = filled(32, 0x42);
    LeiosFollowerCertVerifier v = verifier(new AtomicInteger());

    assertEquals(
        CertVerdict.VALID,
        v.verify(certBy(committeeOf(POOLS), List.of(0, 1), parent), parent, 199),
        "epoch 1's committee signed it and the parent is in epoch 1");
    assertEquals(
        CertVerdict.UNVERIFIABLE,
        v.verify(certBy(committeeOf(OTHER_POOLS), List.of(0, 1), parent), parent, 199),
        "epoch 2's committee did not seat the parent's epoch");
  }

  /**
   * (−) A certificate that fails against bean's committee is NOT a rejection on a follower: the
   * block applies body-only and the failure is counted apart from "no committee".
   */
  @Test
  void aLocalFailureAppliesBodyOnlyAndIsCountedNotRejected() {
    LeiosFollowerCertVerifier v = verifier(new AtomicInteger());
    RecordingSink rec = followAcrossTheBoundary(v, OTHER_POOLS);

    assertEquals(2, rec.applied.size(), "no throw: MONITOR must not wedge a follower");
    assertTrue(rec.closures.isEmpty(), "no fold on a certificate bean could not verify");
    assertEquals(1, v.localInvalidCount(), v.statusLine());
    assertEquals(0, v.noCommitteeCount(), v.statusLine());
  }

  /** (−) No committee for the parent's epoch, or no parent slot: UNVERIFIABLE, counted. */
  @Test
  void noCommitteeOrNoParentSlotIsUnverifiable() {
    byte[] parent = filled(32, 0x42);
    byte[] cert = certBy(committeeOf(POOLS), List.of(0, 1), parent);
    LeiosFollowerCertVerifier v = verifier(new AtomicInteger());

    assertEquals(CertVerdict.UNVERIFIABLE, v.verify(cert, parent, 350), "epoch 3: none built");
    assertEquals(CertVerdict.UNVERIFIABLE, v.verify(cert, parent, -1), "parent slot unknown");
    assertEquals(CertVerdict.UNVERIFIABLE, v.verify(cert, parent), "two-argument form");
    assertEquals(3, v.noCommitteeCount(), v.statusLine());
    assertEquals(0, v.localInvalidCount(), v.statusLine());
  }

  /** A built committee is cached per epoch, so the PoP-checking build runs once, not per CertRB. */
  @Test
  void anEpochsCommitteeIsBuiltOnce() {
    AtomicInteger builds = new AtomicInteger();
    LeiosFollowerCertVerifier v = verifier(builds);
    byte[] parent = filled(32, 0x42);
    byte[] cert = certBy(committeeOf(POOLS), List.of(0, 1), parent);
    for (int i = 0; i < 5; i++) {
      assertEquals(CertVerdict.VALID, v.verify(cert, parent, 150 + i));
    }
    assertEquals(1, builds.get(), "one build for epoch 1");
  }

  /**
   * {@code fromLedger} builds only for the ledger's CURRENT epoch — the frozen {@code set} — and
   * never from the {@code mark} a reorg can still re-freeze; τ comes from that epoch's parameters.
   */
  @Test
  void fromLedgerBuildsOnlyTheCurrentEpochWithItsOwnThreshold() {
    LeiosBlsStakeDistribution dist = LeiosTestStake.keyed(POOLS);
    LeiosParams twoThirds = new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 2, 3);
    LongFunction<Optional<LeiosFollowerCertVerifier.EpochCommittee>> ledger =
        LeiosFollowerCertVerifier.fromLedger(() -> 5, e -> Optional.of(dist), e -> twoThirds);

    assertTrue(ledger.apply(4).isEmpty(), "a past epoch is not served");
    assertTrue(ledger.apply(6).isEmpty(), "the next epoch (the mark) is not served");
    LeiosFollowerCertVerifier.EpochCommittee c = ledger.apply(5).orElseThrow();
    assertEquals(3, c.committee().size());
    assertEquals(2, c.tauNum(), "τ from the parameters, not a constant 3/4");
    assertEquals(3, c.tauDen());
    assertTrue(
        LeiosFollowerCertVerifier.fromLedger(() -> 5, e -> Optional.empty(), e -> twoThirds)
            .apply(5)
            .isEmpty(),
        "a failed leios_key join builds nothing");
  }
}
