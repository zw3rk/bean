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
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.PeerHeaderValidator.LeadershipMode;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Defect C26, first half, on the multi-peer path: {@link PeerHeaderValidator} refuses a header
 * whose issuer has no entry in the stake distribution in force by a check of its own.
 *
 * <p><b>The rule.</b> The issuer is looked up in the pool distribution, and a header whose issuer
 * is not there is refused ({@code VRFKeyUnknown}) before the registered VRF key, the proofs and the
 * leader value are looked at:
 *
 * <ul>
 *   <li>cardano-ledger {@code a8202cd7f3} (the revision bean follows), {@code
 *       libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-206} ({@code
 *       praosVrfChecks});
 *   <li>cardano-ledger-conway-1.22.1.0 (what the relays run), the same file, {@code :196-199}, the
 *       same text;
 *   <li>the Praos form: ouroboros-consensus 3.0.1.0, {@code
 *       ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:579-581}
 *       ({@code doValidateVRFSignature}).
 * </ul>
 *
 * <p><b>What was wrong.</b> The validator had no such check. Since finding A2 it handed an absent
 * issuer to the leader check with a stake of zero and relied on "a stake of zero never leads". The
 * ledger's leader check does not say that at an active-slot coefficient of one: {@code
 * checkLeaderNatValue} is {@code True} there without reading the stake (cardano-ledger {@code
 * a8202cd7f3}, {@code libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388}).
 * The first two tests put a leader check that answers as the ledger's does at {@code f = 1} behind
 * the validator, and the header of an absent issuer must still be refused.
 *
 * <p><b>What does not change.</b> Whether the refusal is asserted stays with the leadership switch
 * ({@code enforce} refuses, {@code monitor} reports and admits, {@code off} does neither) and with
 * the #149 posture (no verdict without a distribution in force and settled). With the production
 * chain and real headers, the headers refused at {@code f = 1/20} are the headers refused before.
 */
final class Regression_c26_absent_issuer_is_refused_by_its_own_check {

  private static final long SLOT = 5000;
  private static final byte[] NONCE = fill(32, 4);
  private static final byte[] PREV = fill(32, 0x20);
  private static final Ratio MAINNET_F = Ratio.of(1, 20);
  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(21_600L);

  private static final Sum6Kes.SignKey KES = Sum6Kes.genKey(fill(Sum6Kes.SEED_SIZE, 1));
  private static final byte[] COLD_SECRET = fill(Ed25519.SECRET_KEY_SIZE, 2);
  private static final byte[] COLD_VKEY = Ed25519.derivePublicKey(COLD_SECRET);

  /** The issuer of every header here. */
  private static final byte[] ISSUER_POOL = Blake2b.hash224(COLD_VKEY);

  /** Some other pool: the only member of a distribution the issuer is absent from. */
  private static final byte[] OTHER_POOL = Blake2b.hash224(fill(32, 0x70));

  /** A VRF key whose output wins {@link #SLOT} for the whole stake at {@code f = 1/20}. */
  private static final Vrf.KeyPair VRF = leaderKey();

  private static final byte[] VRF_KEY_HASH = Blake2b.hash256(VRF.verificationKey());

  /** A complete, validly signed Conway header of {@link #ISSUER_POOL} at {@link #SLOT}. */
  private static final BlockHeader HEADER = BlockHeader.decodeConway(forge());

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static Vrf.KeyPair leaderKey() {
    for (int seed = 100; seed < 2100; seed++) {
      Vrf.KeyPair k = Vrf.keypairFromSeed(fill(Vrf.SEED_SIZE, seed));
      BlockForge.VrfCert cert = BlockForge.evaluateVrf(SLOT, NONCE, k.secretKey());
      if (LeaderElection.isLeader(
          LeaderElection.leaderValue(cert.output()), Ratio.of(1, 1), MAINNET_F)) {
        return k;
      }
    }
    throw new IllegalStateException("no leader key found");
  }

  private static byte[] forge() {
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(KES), 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(SLOT, NONCE, VRF.secretKey());
    byte[] body =
        BlockForge.headerBody(
            1,
            SLOT,
            PREV,
            COLD_VKEY,
            VRF.verificationKey(),
            cert,
            4,
            fill(32, 0x40),
            opcert,
            10,
            0);
    return BlockForge.forgeHeader(body, KES, 0);
  }

  private static PraosNonces nonces() {
    return new PraosNonces(
        new Nonce(NONCE), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
  }

  /** The issuer with {@code numerator/1} of the stake, under the VRF key it signs with. */
  private static PoolDistribution.PoolStake issuerWith(long numerator) {
    return new PoolDistribution.PoolStake(ISSUER_POOL, VRF_KEY_HASH, numerator, 1, numerator);
  }

  private static PoolDistribution.PoolStake otherPool() {
    return new PoolDistribution.PoolStake(OTHER_POOL, new byte[32], 1, 1, 1);
  }

  /** A distribution that is in force and does not hold the issuer. */
  private static PoolDistribution withoutTheIssuer() {
    return new PoolDistribution(List.of(otherPool()), 1L);
  }

  private static Map<String, PoolDistribution.PoolStake> byPool(PoolDistribution pd) {
    Map<String, PoolDistribution.PoolStake> m = new HashMap<>();
    for (PoolDistribution.PoolStake p : pd.pools()) {
      m.put(java.util.HexFormat.of().formatHex(p.poolId()), p);
    }
    return m;
  }

  // ── A chain double that answers as the ledger's checks do at f = 1 ───────────────────────────

  /**
   * Sound proofs, and a leader value that passes whatever the stake: what {@code
   * checkLeaderNatValue} answers at {@code activeSlotVal f == maxBound} ({@code
   * BlockHeader.hs:381-388}). Records the stake-dependent flag of every call.
   */
  private static final class EveryLeaderValuePasses implements PeerHeaderValidator.HeaderCrypto {
    final List<Boolean> leadershipSeen = new ArrayList<>();

    @Override
    public boolean verify(
        byte[] raw,
        byte[] nonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      leadershipSeen.add(checkLeadership);
      return true;
    }
  }

  private static PeerHeaderValidator overTheDouble(
      PeerHeaderValidator.HeaderCrypto crypto, PoolDistribution snapshot, LeadershipMode mode) {
    return new PeerHeaderValidator(
        nonces(),
        0L,
        new HashMap<>(),
        0L, // snapshot epoch 0: the header's epoch, so the snapshot distribution is in force
        byPool(snapshot),
        EPOCHS,
        2L,
        crypto,
        100,
        mode,
        Ratio.ONE);
  }

  private static String captureErr(Runnable body) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      body.run();
    } finally {
      System.setErr(saved);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  /**
   * The defect. A distribution is in force and the issuer is not in it; the leader value passes, as
   * the ledger's does at {@code f = 1} for every stake. The header is refused by the lookup ({@code
   * Overlay.hs:203-206}), the refusal names the absent issuer, and the validator's nonce is left
   * where it was.
   */
  @Test
  void enforceRefusesAnAbsentIssuerWhoseLeaderValuePasses() {
    PeerHeaderValidator v =
        overTheDouble(new EveryLeaderValuePasses(), withoutTheIssuer(), LeadershipMode.ENFORCE);
    AtomicReference<ProtocolViolation> seen = new AtomicReference<>();
    v.setViolationLog(ProtocolViolationLog.counting(seen::set));
    byte[] nonceBefore = v.epochNonce();

    assertFalse(v.verify(HEADER), "an issuer absent from the distribution in force is refused");

    assertTrue(
        seen.get() != null && seen.get().detail().contains("VRFKeyUnknown"),
        "the refusal names the absent issuer, not a failed proof: " + seen.get());
    assertArrayEquals(nonceBefore, v.epochNonce(), "a refused header does not advance the nonce");
  }

  /**
   * Monitor reports what enforce refuses: the same header is admitted, counted and logged as a
   * would-be reject, with the absent issuer as its reason ({@code Overlay.hs:203-206}).
   */
  @Test
  void monitorReportsAnAbsentIssuerWhoseLeaderValuePasses() {
    PeerHeaderValidator.forgetMonitorReports();
    PeerHeaderValidator v =
        overTheDouble(new EveryLeaderValuePasses(), withoutTheIssuer(), LeadershipMode.MONITOR);

    String err = captureErr(() -> assertTrue(v.verify(HEADER), "monitor admits"));

    assertEquals(1L, v.monitorWouldRejectCount(), "the would-be reject is counted");
    assertTrue(err.contains("[peer-leadership monitor] WOULD-REJECT"), err);
    assertTrue(err.contains("VRFKeyUnknown"), "the line says why: " + err);
  }

  /** The valid neighbours: the switch and the #149 posture decide as they did. */
  @Test
  void theSwitchAndTheSettledFrontierDecideAsBefore() {
    // off: no stake-dependent rule is asserted, an absent issuer is admitted on its proofs.
    EveryLeaderValuePasses off = new EveryLeaderValuePasses();
    PeerHeaderValidator offValidator = overTheDouble(off, withoutTheIssuer(), LeadershipMode.OFF);
    assertTrue(offValidator.verify(HEADER), "off admits");
    assertEquals(List.of(false), off.leadershipSeen);
    assertEquals(0L, offValidator.monitorWouldRejectCount());

    // CON3-3: an explicitly supplied EMPTY snapshot distribution is settled and in force — it is
    // not "unavailable". Every issuer is absent from it, so ENFORCE refuses (VRFKeyUnknown).
    // Only a genuinely unanswered source (no live distribution and a header past the snapshot
    // epoch) still skips as "no distribution in force" (#149).
    PeerHeaderValidator none =
        overTheDouble(
            new EveryLeaderValuePasses(),
            new PoolDistribution(List.of(), 0L),
            LeadershipMode.ENFORCE);
    assertFalse(none.verify(HEADER), "a settled empty distribution refuses the absent issuer");

    // A live distribution that is not settled for the header's epoch: not judged either (#149).
    PeerHeaderValidator unsettled =
        overTheDouble(
            new EveryLeaderValuePasses(),
            new PoolDistribution(List.of(), 0L),
            LeadershipMode.ENFORCE);
    unsettled.setLiveDistribution(
        new PoolDistributionSource() {
          @Override
          public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
            return Optional.of(withoutTheIssuer());
          }

          @Override
          public long leadershipSettledEpoch() {
            return -1L; // epoch 0 is beyond the settled frontier
          }
        });
    assertTrue(unsettled.verify(HEADER), "beyond the settled frontier: not judged");

    // A member is not refused by the lookup: it is judged on its leader value.
    PeerHeaderValidator member =
        overTheDouble(
            new EveryLeaderValuePasses(),
            new PoolDistribution(List.of(issuerWith(1)), 1L),
            LeadershipMode.ENFORCE);
    assertTrue(member.verify(HEADER), "a member whose leader value passes is admitted");
  }

  // ── The production chain, real headers ───────────────────────────────────────────────────────

  private static boolean admitted(PoolDistribution pd, Ratio f) {
    assertEquals(
        LeadershipMode.ENFORCE,
        PeerHeaderValidator.defaultLeadershipMode(),
        "this JVM runs the compiled default");
    PeerHeaderValidator v =
        PeerHeaderValidator.forSnapshot(
            nonces(), 0L, Map.of(), 0L, pd, EPOCHS, new PraosParams(108, f, 129_600L, 62));
    return v.verify(HEADER);
  }

  /**
   * At the coefficient the public networks run nothing moves: an absent issuer is refused, a member
   * with a stake of zero is refused ({@code x = 0} gives {@code ABOVE} for every leader value,
   * {@code BlockHeader.hs:389-392}, {@code :400}), and a member whose leader value wins is
   * admitted. These are the verdicts of the validator before this check existed.
   */
  @Test
  void atTheMainnetCoefficientTheSameHeadersAreRefusedAsBefore() {
    assertFalse(admitted(withoutTheIssuer(), MAINNET_F), "absent issuer");
    assertFalse(
        admitted(new PoolDistribution(List.of(issuerWith(0), otherPool()), 1L), MAINNET_F),
        "member with a stake of zero");
    assertTrue(
        admitted(new PoolDistribution(List.of(issuerWith(1)), 1L), MAINNET_F),
        "member whose leader value wins");
  }

  /**
   * At an active-slot coefficient of one the lookup is the only rule that can refuse an absent
   * issuer ({@code Overlay.hs:203-206}): the leader value passes there for every stake ({@code
   * BlockHeader.hs:381-388}). This fails as soon as the leader check is given the ledger's order
   * without the membership check in place. The member with the whole stake stays admitted.
   */
  @Test
  void atACoefficientOfOneAnAbsentIssuerIsRefusedByTheProductionChain() {
    assertFalse(admitted(withoutTheIssuer(), Ratio.ONE), "absent issuer");
    assertTrue(
        admitted(new PoolDistribution(List.of(issuerWith(1)), 1L), Ratio.ONE),
        "member with the whole stake");
  }
}
