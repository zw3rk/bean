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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Defect <b>C6</b>: the single-peer {@link HeaderMonitor} judged a header whose issuer is
 * <em>absent</em> from the stake distribution in force on the operational-certificate, KES and VRF
 * proofs alone. Those prove the header was made by the keys it carries, never that the cold key was
 * entitled to the slot, so a header no registered pool was elected to produce passed, and enforce
 * mode did not refuse it.
 *
 * <p><b>The rule.</b> An issuer that is not in the pool distribution is refused before any proof is
 * looked at ({@code VRFKeyUnknown}):
 *
 * <ul>
 *   <li>cardano-ledger {@code a8202cd7f3} (the revision bean follows), {@code
 *       libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-206}, {@code
 *       praosVrfChecks}: {@code case Map.lookup hk pd of Nothing -> throwError $ VRFKeyUnknown hk};
 *   <li>cardano-ledger-conway-1.22.1.0 (what the relays run), the same file, {@code :196-199}, the
 *       same text;
 *   <li>the Praos form of it, used from Babbage on: ouroboros-consensus 3.0.1.0 (the release
 *       cardano-node 11.0.1 links), {@code
 *       ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:579-581},
 *       {@code doValidateVRFSignature}, and for an issuer with no counter yet {@code :643-645} with
 *       {@code :659-666} ({@code NoCounterForKeyHashOCERT}).
 * </ul>
 *
 * <p>bean has no separate membership check: an absent issuer is given {@code σ = 0} and the leader
 * threshold refuses it ({@code LeaderElection.isLeader} is false for {@code σ ≤ 0} at every {@code
 * f}). {@link PeerHeaderValidator} has done this since finding A2 ({@code
 * Regression_a2_absent_issuer_skips_enforce}); this is the same rule on the single-peer path.
 *
 * <p>Every header here is built with real keys and passes the production {@code HeaderValidator}:
 * valid operational certificate, valid KES signature, valid VRF proof, and a leader value that wins
 * the slot for a pool holding all the stake. Membership in the distribution is the only thing that
 * differs between a refused header and an accepted one.
 */
final class Regression_c6_header_monitor_absent_issuer_is_no_leader {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final Ratio F = Ratio.of(1, 20);

  /** A slot in the snapshot epoch (0) and one in the epoch after it. */
  private static final long SLOT_EPOCH_0 = 5000;

  private static final long SLOT_EPOCH_1 = PREVIEW.firstSlotOf(1) + 10;

  private static final Sum6Kes.SignKey KES = Sum6Kes.genKey(fill(Sum6Kes.SEED_SIZE, 1));
  private static final byte[] COLD_SECRET = fill(Ed25519.SECRET_KEY_SIZE, 2);
  private static final byte[] COLD_VKEY = Ed25519.derivePublicKey(COLD_SECRET);

  /** The issuer of every header here. */
  private static final byte[] ISSUER_POOL = Blake2b.hash224(COLD_VKEY);

  /** Some other pool: the only member of a distribution the issuer is absent from. */
  private static final byte[] OTHER_POOL = Blake2b.hash224(fill(32, 0x70));

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** The monitor's seed: the epoch-0 nonce, and what the tick into epoch 1 is computed from. */
  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(fill(32, 4)),
        Nonce.NEUTRAL,
        new Nonce(fill(32, 0x0C)),
        Nonce.NEUTRAL,
        new Nonce(fill(32, 0x0B)));
  }

  private static byte[] nonceOfEpoch(long epoch) {
    return (epoch == 0 ? seed() : seed().tickEpoch()).epoch().value();
  }

  /** The first key from {@code from} whose VRF output wins {@code slot} with σ = 1. */
  private static Vrf.KeyPair leaderKey(long slot, byte[] nonce, int from) {
    for (int s = from; s < from + 2000; s++) {
      Vrf.KeyPair k = Vrf.keypairFromSeed(fill(Vrf.SEED_SIZE, s));
      BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, k.secretKey());
      if (LeaderElection.isLeader(LeaderElection.leaderValue(cert.output()), Ratio.of(1, 1), F)) {
        return k;
      }
    }
    throw new IllegalStateException("no leader key found");
  }

  /** A complete, validly signed Conway header of {@link #ISSUER_POOL} at {@code slot}. */
  private record Forged(byte[] header, byte[] vrfKeyHash) {}

  private static Forged forge(long slot, long epoch) {
    byte[] nonce = nonceOfEpoch(epoch);
    Vrf.KeyPair vrf = leaderKey(slot, nonce, 100);
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(KES), 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, vrf.secretKey());
    byte[] body =
        BlockForge.headerBody(
            1,
            slot,
            fill(32, 0x20),
            COLD_VKEY,
            vrf.verificationKey(),
            cert,
            4,
            fill(32, 0x40),
            opcert,
            10,
            0);
    return new Forged(BlockForge.forgeHeader(body, KES, 0), Blake2b.hash256(vrf.verificationKey()));
  }

  private static final Forged IN_EPOCH_0 = forge(SLOT_EPOCH_0, 0);
  private static final Forged IN_EPOCH_1 = forge(SLOT_EPOCH_1, 1);

  /** A distribution in which the issuer holds all the stake, with the VRF key it signs with. */
  private static PoolDistribution withTheIssuer(Forged forged) {
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(ISSUER_POOL, forged.vrfKeyHash(), 1, 1, 1)), 1L);
  }

  /** A distribution that is in force and does not contain the issuer. */
  private static PoolDistribution withoutTheIssuer() {
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(OTHER_POOL, fill(32, 0x01), 1, 1, 1)), 1L);
  }

  private static PoolDistribution noPools() {
    return new PoolDistribution(List.of(), 0L);
  }

  /** The production monitor (real {@code HeaderValidator}), snapshot epoch 0. */
  private static HeaderMonitor monitor(PoolDistribution snapshotDistribution) {
    return new HeaderMonitor(
        seed(),
        0L,
        PREVIEW,
        snapshotDistribution,
        Map.of(),
        F,
        HeaderMonitor.randomnessStabilisationWindow(432),
        129_600,
        62);
  }

  /** A live source that answers for one epoch and reports {@code settledEpoch} as its frontier. */
  private static PoolDistributionSource live(
      long epoch, PoolDistribution distribution, long settledEpoch) {
    return new PoolDistributionSource() {
      @Override
      public Optional<PoolDistribution> poolDistributionForEpoch(long asked) {
        return asked == epoch ? Optional.of(distribution) : Optional.empty();
      }

      @Override
      public long leadershipSettledEpoch() {
        return settledEpoch;
      }
    };
  }

  // ── The defect ─────────────────────────────────────────────────────────────────────────────────

  @Test
  void enforceRefusesAnIssuerAbsentFromTheLiveDistribution() {
    // The wired production shape: past the snapshot epoch, σ comes from the live per-epoch
    // distribution, which is in force, settled, and does not contain this issuer.
    HeaderMonitor m = monitor(noPools());
    m.setLiveDistribution(live(1, withoutTheIssuer(), 1));
    m.setEnforce(true);

    HeaderValidationException refused =
        assertThrows(
            HeaderValidationException.class,
            () -> m.check(IN_EPOCH_1.header()),
            "an issuer that is not in the distribution in force was not elected (VRFKeyUnknown)");
    assertEquals(SLOT_EPOCH_1, refused.slot());
    assertTrue(
        refused.getMessage().contains("issuer absent"),
        "the refusal names the reason, so it is not read as a failed proof: "
            + refused.getMessage());
    assertEquals(1, m.divergenceCount());
    assertEquals(1, m.leadershipCheckedCount(), "σ = 0 is a leadership verdict, not a deferral");
    assertTrue(m.headerDiverged(Blake2b.hash256(IN_EPOCH_1.header())));
    // The refused header is never folded, and its epoch tick is undone (BEAN-AR-20260818-09).
    assertEquals(0, m.currentEpoch());
    assertEquals(seed(), m.nonces());
  }

  @Test
  void enforceRefusesAnIssuerAbsentFromTheSnapshotDistribution() {
    // In the snapshot epoch the node's own stored distribution is in force.
    HeaderMonitor m = monitor(withoutTheIssuer());
    m.setEnforce(true);

    HeaderValidationException refused =
        assertThrows(HeaderValidationException.class, () -> m.check(IN_EPOCH_0.header()));
    assertEquals(SLOT_EPOCH_0, refused.slot());
    assertEquals(seed(), m.nonces(), "the refused header is never folded");
  }

  @Test
  void monitorModeReportsTheAbsentIssuerAndDoesNotThrow() {
    // Monitor mode must report what enforce would refuse, or a soak proves nothing about enforce.
    HeaderMonitor m = monitor(noPools());
    m.setLiveDistribution(live(1, withoutTheIssuer(), 1));

    assertFalse(m.check(IN_EPOCH_1.header()), "reported as a failed header, never thrown");
    assertEquals(1, m.divergenceCount());
    assertTrue(m.headerDiverged(Blake2b.hash256(IN_EPOCH_1.header())));
    // The follow adopts the block in monitor mode, so the nonce state follows the chain.
    assertEquals(1, m.currentEpoch());
    assertNotEquals(seed().tickEpoch(), m.nonces(), "the adopted header is folded");
  }

  // ── The valid neighbours ───────────────────────────────────────────────────────────────────────

  @Test
  void anElectedRegisteredIssuerPassesUnderEnforce() {
    // The same bytes as the refused headers. With the issuer in the distribution they pass, which
    // also shows that nothing but membership refused them above.
    HeaderMonitor live = monitor(noPools());
    live.setLiveDistribution(live(1, withTheIssuer(IN_EPOCH_1), 1));
    live.setEnforce(true);
    assertTrue(live.check(IN_EPOCH_1.header()));
    assertEquals(0, live.divergenceCount());
    assertEquals(1, live.leadershipCheckedCount());

    HeaderMonitor snapshot = monitor(withTheIssuer(IN_EPOCH_0));
    snapshot.setEnforce(true);
    assertTrue(snapshot.check(IN_EPOCH_0.header()));
    assertEquals(0, snapshot.divergenceCount());
    assertEquals(1, snapshot.leadershipCheckedCount());
  }

  @Test
  void aDistributionThatIsNotSettledYetStillDefersTheAbsentIssuer() {
    // #149, as in PeerHeaderValidator: beyond the source's settled frontier a reorg can still
    // re-freeze the distribution it serves, so absence from it is not a verdict. The header is
    // judged on its proofs alone, as before.
    HeaderMonitor m = monitor(noPools());
    m.setLiveDistribution(live(1, withoutTheIssuer(), 0)); // settled up to epoch 0 only
    m.setEnforce(true);

    assertTrue(m.check(IN_EPOCH_1.header()));
    assertEquals(0, m.divergenceCount());
    assertEquals(0, m.leadershipCheckedCount());
  }

  @Test
  void anEpochTheSourceCannotAnswerStaysOnTheProofsAlone() {
    // A wired source with no distribution for the header's epoch is "cannot judge", never "no
    // pools" (PoolDistributionSource). The enforce soaks run this way on purpose.
    HeaderMonitor m = monitor(withoutTheIssuer());
    m.setLiveDistribution(epoch -> Optional.empty());
    m.setEnforce(true);

    assertTrue(m.check(IN_EPOCH_1.header()));
    assertEquals(0, m.divergenceCount());
    assertEquals(0, m.leadershipCheckedCount());
  }

  @Test
  void aDistributionWithNoPoolsIsNotADistributionInForce() {
    // An empty distribution is what an unseeded tracker serves. Nobody can be absent from it in a
    // way that means anything, so it does not turn every header into a refusal.
    HeaderMonitor live = monitor(noPools());
    live.setLiveDistribution(live(1, noPools(), 1));
    live.setEnforce(true);
    assertTrue(live.check(IN_EPOCH_1.header()));
    assertEquals(0, live.leadershipCheckedCount());

    HeaderMonitor snapshot = monitor(noPools());
    snapshot.setEnforce(true);
    assertTrue(snapshot.check(IN_EPOCH_0.header()));
    assertEquals(0, snapshot.leadershipCheckedCount());
  }
}
