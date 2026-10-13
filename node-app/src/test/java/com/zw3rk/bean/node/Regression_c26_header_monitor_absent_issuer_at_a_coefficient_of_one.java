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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Defect <b>C26</b> on the single-peer path: {@link HeaderMonitor} refused a header whose issuer is
 * not in the stake distribution in force by handing it to the leader check with a stake of zero.
 * That is a refusal only while the leader value refuses a stake of zero. At an active-slot
 * coefficient of one the ledger's leader value succeeds without reading the stake, and bean's
 * follows it, so the monitor admitted such a header there: a membership check that rested on the
 * verdict of another rule.
 *
 * <p><b>The rules</b>, cardano-ledger {@code a8202cd7f3} (the revision bean follows):
 *
 * <ul>
 *   <li>an issuer that is not in the pool distribution is refused by the lookup, before the
 *       registered VRF key, the VRF proof and the leader value are looked at: {@code case
 *       Map.lookup hk pd of Nothing -> throwError $ VRFKeyUnknown hk}, {@code
 *       libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-206} ({@code
 *       praosVrfChecks}); the leader value follows at {@code :212-214}, in the {@code Just} branch
 *       only. The tag the relays run, cardano-ledger-conway-1.22.1.0, has the same text at {@code
 *       :196-199} and {@code :205-207};
 *   <li>the leader value at a coefficient of one: {@code if activeSlotVal f == maxBound then True},
 *       before the stake is read, {@code
 *       libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388} ({@code
 *       checkLeaderNatValue}); below one a stake of zero gives {@code x = 0} and {@code ABOVE} for
 *       every leader value ({@code :389-392}, {@code :400}). The relays' tag has the same function
 *       at {@code libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/BHeader.hs:375-397}
 *       ({@code :376-383} for a coefficient of one).
 * </ul>
 *
 * <p>So an issuer that is absent is refused at every coefficient, and a pool that is in the
 * distribution with a stake of zero leads at a coefficient of one and at none below it.
 *
 * <p>Every header here is built with real keys and has a sound operational certificate, KES
 * signature and VRF proof; its leader value wins the slot for the whole stake at {@code f = 1/20}.
 * Both entry points that reach the monitor's verdict are driven: the follow's {@link
 * HeaderMonitor#check(BlockHeader)} and {@link HeaderMonitor#validateCandidate}, which judges a
 * branch the single-peer follow is about to switch to.
 */
final class Regression_c26_header_monitor_absent_issuer_at_a_coefficient_of_one {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final Ratio MAINNET_F = Ratio.of(1, 20);
  private static final int K = 432;

  /** Both headers sit in the snapshot epoch (0), so one epoch nonce covers them. */
  private static final long ANCHOR_SLOT = 4000;

  private static final long SLOT = 5000;

  private static final Sum6Kes.SignKey KES = Sum6Kes.genKey(fill(Sum6Kes.SEED_SIZE, 1));

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** The monitor's seed; its epoch nonce is the nonce of both headers. */
  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(fill(32, 4)),
        Nonce.NEUTRAL,
        new Nonce(fill(32, 0x0C)),
        Nonce.NEUTRAL,
        new Nonce(fill(32, 0x0B)));
  }

  /**
   * The first key from {@code from} whose leader value wins {@code slot} for the whole stake at
   * {@code f = 1/20}. It is chosen by the comparison of {@code checkLeaderNatValue} below one,
   * which this defect does not touch.
   */
  private static Vrf.KeyPair leaderKey(long slot, byte[] nonce, int from) {
    for (int s = from; s < from + 2000; s++) {
      Vrf.KeyPair k = Vrf.keypairFromSeed(fill(Vrf.SEED_SIZE, s));
      BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, k.secretKey());
      if (LeaderElection.isLeader(
          LeaderElection.leaderValue(cert.output()), Ratio.ONE, MAINNET_F)) {
        return k;
      }
    }
    throw new IllegalStateException("no leader key found");
  }

  /** A complete, validly signed Conway header, with its issuer's pool id and VRF key hash. */
  private record Forged(BlockHeader header, byte[] poolId, byte[] vrfKeyHash) {
    LedgerPoint point() {
      return new LedgerPoint(header.slot(), header.headerHash());
    }
  }

  private static Forged forge(byte[] coldSecret, long blockNo, long slot, byte[] prevHash) {
    byte[] nonce = seed().epoch().value();
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = leaderKey(slot, nonce, 100);
    OperationalCert opcert = OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(KES), 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, vrf.secretKey());
    byte[] body =
        BlockForge.headerBody(
            blockNo,
            slot,
            prevHash,
            coldVkey,
            vrf.verificationKey(),
            cert,
            4,
            fill(32, 0x40),
            opcert,
            10,
            0);
    return new Forged(
        BlockHeader.decodeConway(BlockForge.forgeHeader(body, KES, 0)),
        Blake2b.hash224(coldVkey),
        Blake2b.hash256(vrf.verificationKey()));
  }

  /** A header of a pool that holds all the stake: the point a candidate branch is anchored on. */
  private static final Forged ANCHOR =
      forge(fill(Ed25519.SECRET_KEY_SIZE, 2), 1, ANCHOR_SLOT, fill(32, 0x20));

  /** The header under test, of another cold key, extending the anchor. */
  private static final Forged SUBJECT =
      forge(fill(Ed25519.SECRET_KEY_SIZE, 0x52), 2, SLOT, ANCHOR.header().headerHash());

  private static PoolDistribution.PoolStake theAnchorsPool() {
    return new PoolDistribution.PoolStake(ANCHOR.poolId(), ANCHOR.vrfKeyHash(), 1, 1, 1);
  }

  /** A distribution in force that does not hold the issuer of {@link #SUBJECT}. */
  private static PoolDistribution withoutTheIssuer() {
    return new PoolDistribution(List.of(theAnchorsPool()), 1L);
  }

  /**
   * The issuer in the distribution with a stake of zero (a registered pool whose delegators hold
   * nothing), with the VRF key it signs with.
   */
  private static PoolDistribution withTheIssuerAtZeroStake() {
    return new PoolDistribution(
        List.of(
            theAnchorsPool(),
            new PoolDistribution.PoolStake(SUBJECT.poolId(), SUBJECT.vrfKeyHash(), 0, 1, 0)),
        1L);
  }

  private static PoolDistribution noPools() {
    return new PoolDistribution(List.of(), 0L);
  }

  /** A live source that answers for epoch 0 and reports {@code settledEpoch} as its frontier. */
  private static PoolDistributionSource live(PoolDistribution distribution, long settledEpoch) {
    return new PoolDistributionSource() {
      @Override
      public Optional<PoolDistribution> poolDistributionForEpoch(long asked) {
        return asked == 0 ? Optional.of(distribution) : Optional.empty();
      }

      @Override
      public long leadershipSettledEpoch() {
        return settledEpoch;
      }
    };
  }

  /** The two ways a distribution is in force for a header's epoch. */
  private enum Source {
    /** The node's own stored distribution, in the snapshot epoch. */
    SNAPSHOT,
    /** The live per-epoch distribution of the ledger-state tracker, settled for the epoch. */
    LIVE
  }

  /**
   * The production monitor (the real {@code HeaderValidator}) at coefficient {@code f}, wired as
   * the boot wires it: f, the randomness-stabilisation window and the KES bounds from one {@link
   * PraosParams}.
   */
  private static HeaderMonitor monitor(Ratio f, PoolDistribution snapshotDistribution) {
    PraosParams praos = new PraosParams(K, f, 129_600L, 62);
    return new HeaderMonitor(
        seed(),
        0L,
        PREVIEW,
        snapshotDistribution,
        Map.of(),
        praos.activeSlotCoeff(),
        praos.randomnessStabilisationWindow(),
        praos.slotsPerKesPeriod(),
        praos.maxKesEvolutions());
  }

  private static HeaderMonitor monitor(Ratio f, Source source, PoolDistribution inForce) {
    if (source == Source.SNAPSHOT) {
      return monitor(f, inForce);
    }
    HeaderMonitor m = monitor(f, noPools());
    m.setLiveDistribution(live(inForce, 0));
    return m;
  }

  /**
   * Whether the branch {@code [SUBJECT]} is admitted on top of the anchor. The anchor is followed
   * first: a candidate is judged from the state the monitor held at its anchor. Under enforce the
   * isolated copy refuses the way the live follow does, by throwing.
   */
  private static boolean candidateAdmitted(HeaderMonitor m) {
    assertTrue(m.check(ANCHOR.header()), "the anchor is followed");
    try {
      return m.validateCandidate(ANCHOR.point(), List.of(SUBJECT.header())).isPresent();
    } catch (HeaderValidationException refused) {
      return false;
    }
  }

  // ── The defect ─────────────────────────────────────────────────────────────────────────────────

  /**
   * {@code VRFKeyUnknown}, {@code TPraos/Rules/Overlay.hs:203-206}: the lookup refuses, and the
   * leader value ({@code BlockHeader.hs:381-388}, true at a coefficient of one) is never asked.
   */
  @Test
  void theFollowCheckRefusesAnAbsentIssuerAtACoefficientOfOne() {
    for (Source source : Source.values()) {
      HeaderMonitor enforcing = monitor(Ratio.ONE, source, withoutTheIssuer());
      enforcing.setEnforce(true);
      HeaderValidationException refused =
          assertThrows(
              HeaderValidationException.class,
              () -> enforcing.check(SUBJECT.header()),
              source + ": an issuer that is not in the distribution in force is refused at f = 1");
      assertEquals(SLOT, refused.slot());
      assertTrue(
          refused.getMessage().contains("issuer absent"),
          "the refusal names the reason, so it is not read as a failed proof: "
              + refused.getMessage());
      assertEquals(1, enforcing.divergenceCount(), source.toString());
      assertEquals(1, enforcing.leadershipCheckedCount(), "absence is a verdict, not a deferral");
      assertTrue(enforcing.headerDiverged(SUBJECT.header().headerHash()), source.toString());
      // The refused header is never folded (BEAN-AR-20260818-09).
      assertEquals(seed(), enforcing.nonces(), source.toString());

      // Monitor posture reports what enforce refuses, and does not throw.
      HeaderMonitor monitoring = monitor(Ratio.ONE, source, withoutTheIssuer());
      assertFalse(
          monitoring.check(SUBJECT.header()),
          source + ": reported as a failed header in monitor posture");
      assertEquals(1, monitoring.divergenceCount(), source.toString());
      assertEquals(1, monitoring.leadershipCheckedCount(), source.toString());
      assertTrue(monitoring.headerDiverged(SUBJECT.header().headerHash()), source.toString());
    }
  }

  /** The same rule where the single-peer follow judges a branch before it switches to it. */
  @Test
  void aCandidateBranchOfAnAbsentIssuerIsRefusedAtACoefficientOfOne() {
    for (Source source : Source.values()) {
      for (boolean enforce : new boolean[] {false, true}) {
        HeaderMonitor m = monitor(Ratio.ONE, source, withoutTheIssuer());
        m.setEnforce(enforce);
        assertFalse(
            candidateAdmitted(m),
            source + ", enforce=" + enforce + ": the branch of an absent issuer is not adopted");
      }
    }
  }

  /**
   * The refusal is the lookup's and does not rest on what the leader check answers. The check
   * injected here answers as the ledger's does at a coefficient of one for a header with sound
   * proofs: every leader value clears, whatever the stake ({@code BlockHeader.hs:381-388}).
   */
  @Test
  void theRefusalDoesNotRestOnWhatTheLeaderCheckAnswers() {
    for (boolean memberIsTheIssuer : new boolean[] {false, true}) {
      PraosParams praos = new PraosParams(K, Ratio.ONE, 129_600L, 62);
      HeaderMonitor m =
          new HeaderMonitor(
              seed(),
              0L,
              PREVIEW,
              memberIsTheIssuer ? withTheIssuerAtZeroStake() : withoutTheIssuer(),
              Map.of(),
              praos.activeSlotCoeff(),
              praos.randomnessStabilisationWindow(),
              praos.slotsPerKesPeriod(),
              praos.maxKesEvolutions(),
              (raw, nonce, sigma, f, kesPeriod, maxKes, leadership, vrfHash) -> true);
      if (memberIsTheIssuer) {
        // The valid neighbour: the same check, the same header, the issuer in the distribution.
        assertTrue(m.check(SUBJECT.header()), "a member is judged by the check");
        assertEquals(0, m.divergenceCount());
      } else {
        assertFalse(m.check(SUBJECT.header()), "an absent issuer is refused whatever it answers");
        assertEquals(1, m.divergenceCount());
        assertEquals(1, m.leadershipCheckedCount());
      }
    }
  }

  // ── The valid neighbours ───────────────────────────────────────────────────────────────────────

  /**
   * No change on a public network: at {@code f = 1/20} the same header is refused through both
   * entry points, before this fix (a stake of zero clears no leader value below one, {@code
   * BlockHeader.hs:389-392}) and after it (the lookup, {@code Overlay.hs:203-206}).
   */
  @Test
  void atTheMainnetCoefficientTheSameHeaderIsRefusedAsBefore() {
    for (Source source : Source.values()) {
      HeaderMonitor enforcing = monitor(MAINNET_F, source, withoutTheIssuer());
      enforcing.setEnforce(true);
      HeaderValidationException refused =
          assertThrows(
              HeaderValidationException.class,
              () -> enforcing.check(SUBJECT.header()),
              source.toString());
      assertTrue(refused.getMessage().contains("issuer absent"), refused.getMessage());
      assertEquals(1, enforcing.divergenceCount(), source.toString());
      assertEquals(1, enforcing.leadershipCheckedCount(), source.toString());
      assertEquals(seed(), enforcing.nonces(), source.toString());

      HeaderMonitor monitoring = monitor(MAINNET_F, source, withoutTheIssuer());
      assertFalse(monitoring.check(SUBJECT.header()), source.toString());
      assertEquals(1, monitoring.divergenceCount(), source.toString());

      for (boolean enforce : new boolean[] {false, true}) {
        HeaderMonitor m = monitor(MAINNET_F, source, withoutTheIssuer());
        m.setEnforce(enforce);
        assertFalse(candidateAdmitted(m), source + ", enforce=" + enforce);
      }
    }
  }

  /**
   * A pool that IS in the distribution with a stake of zero is judged on its leader value: it leads
   * at a coefficient of one ({@code BlockHeader.hs:381-388}) and at none below it ({@code
   * :389-392}, {@code :400}). Membership is the only thing that differs from the refused header.
   */
  @Test
  void aMemberWithAStakeOfZeroLeadsAtACoefficientOfOneAndNotBelowIt() {
    for (Source source : Source.values()) {
      HeaderMonitor atOne = monitor(Ratio.ONE, source, withTheIssuerAtZeroStake());
      atOne.setEnforce(true);
      assertTrue(atOne.check(SUBJECT.header()), source + ": a member with no stake leads at f = 1");
      assertEquals(0, atOne.divergenceCount(), source.toString());
      assertEquals(1, atOne.leadershipCheckedCount(), source.toString());

      HeaderMonitor branchAtOne = monitor(Ratio.ONE, source, withTheIssuerAtZeroStake());
      branchAtOne.setEnforce(true);
      assertTrue(candidateAdmitted(branchAtOne), source + ": its branch is adopted at f = 1");

      HeaderMonitor below = monitor(MAINNET_F, source, withTheIssuerAtZeroStake());
      below.setEnforce(true);
      HeaderValidationException refused =
          assertThrows(
              HeaderValidationException.class,
              () -> below.check(SUBJECT.header()),
              source + ": a stake of zero clears no leader value at f = 1/20");
      assertTrue(refused.getMessage().contains("leadership checked"), refused.getMessage());

      HeaderMonitor branchBelow = monitor(MAINNET_F, source, withTheIssuerAtZeroStake());
      assertFalse(candidateAdmitted(branchBelow), source + ": nor is its branch adopted there");
    }
  }

  /**
   * With no distribution to judge against the leader threshold stays deferred and the proofs alone
   * decide, as C6 left it: absence is a verdict only against a distribution that is in force (it
   * has pools) and settled for the header's epoch (#149).
   */
  @Test
  void withNoDistributionInForceTheProofsAloneStillDecide() {
    for (Ratio f : List.of(Ratio.ONE, MAINNET_F)) {
      // The snapshot distribution has no pools, and no live source is wired.
      HeaderMonitor unseeded = monitor(f, noPools());
      // A wired source that cannot answer for the epoch.
      HeaderMonitor unanswered = monitor(f, noPools());
      unanswered.setLiveDistribution(epoch -> Optional.empty());
      // A live distribution with no pools: what an unseeded tracker serves.
      HeaderMonitor empty = monitor(f, noPools());
      empty.setLiveDistribution(live(noPools(), 0));
      // A live distribution the source does not report settled for epoch 0 yet.
      HeaderMonitor unsettled = monitor(f, noPools());
      unsettled.setLiveDistribution(live(withoutTheIssuer(), -1));

      for (HeaderMonitor m : List.of(unseeded, unanswered, empty, unsettled)) {
        m.setEnforce(true);
        assertTrue(candidateAdmitted(m), "f = " + f + ": the branch is judged on its proofs");
        // The anchor's pool is in the unsettled distribution and was judged on its leader value;
        // what is asserted is that the absent issuer gets no leadership verdict on top of that.
        long verdictsBefore = m.leadershipCheckedCount();
        assertTrue(m.check(SUBJECT.header()), "f = " + f + ": the header is judged on its proofs");
        assertEquals(0, m.divergenceCount(), "f = " + f);
        assertEquals(
            verdictsBefore, m.leadershipCheckedCount(), "f = " + f + ": no leadership verdict");
      }
    }
  }
}
