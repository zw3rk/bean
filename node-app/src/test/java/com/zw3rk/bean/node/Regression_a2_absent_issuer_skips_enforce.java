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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.PeerHeaderValidator.LeadershipMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for finding <b>A2</b> of the 2026-09-08 full-codebase adversarial review: an issuer
 * that is <em>absent</em> from an available, settled stake distribution skipped the ENFORCE
 * leadership gate entirely.
 *
 * <p><b>The defect.</b> {@code PeerHeaderValidator} computed
 *
 * <pre>{@code leadershipApplicable = stake != null && currentEpoch <= settledFrontier}</pre>
 *
 * which conflates two different situations into one "cannot judge" verdict:
 *
 * <ul>
 *   <li><b>The distribution is unavailable or not settled.</b> Nothing to judge against — skipping
 *       is correct, and is the deliberate #149 posture: the header-first follow can outrun the
 *       ledger's stake snapshot, and asserting leadership against a σ a reorg could still re-freeze
 *       false-rejects canonical blocks and wedges the follow.
 *   <li><b>The distribution is available and settled, and the issuer is not in it.</b> That is a
 *       <em>definite</em> σ = 0 — a definite negative leadership verdict, not an absence of one.
 *       Skipping here admits a header that in-force zero stake should exclude.
 * </ul>
 *
 * <p>The self-consistent operational-certificate / KES / VRF chain does not substitute for
 * eligibility: those prove the header was produced by the key it claims, not that the key was
 * entitled to that slot.
 *
 * <p><b>What is pinned.</b> Availability and membership are now represented separately, so the #149
 * unsettled-frontier posture survives untouched while a known zero-stake issuer is rejected in
 * ENFORCE and reported by MONITOR. The four distribution states are covered: included winner,
 * included loser, absent issuer, genuinely unavailable distribution.
 */
final class Regression_a2_absent_issuer_skips_enforce {

  private static final byte[] ISSUER_KNOWN = filled(28, 0xA1);
  private static final byte[] ISSUER_ABSENT = filled(28, 0xB2);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final Ratio F = Ratio.of(1, 20);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long slot, byte[] issuer, int vrf) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        issuer,
        filled(64, vrf),
        1L,
        filled(32, 0x44),
        0L,
        9L,
        0L,
        new byte[] {(byte) vrf, (byte) slot});
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  /** A settled snapshot distribution that contains exactly one pool: {@link #ISSUER_KNOWN}. */
  private static Map<String, PoolDistribution.PoolStake> distributionWithOnlyTheKnownIssuer() {
    return Map.of(
        HexFormat.of().formatHex(ISSUER_KNOWN),
        new PoolDistribution.PoolStake(ISSUER_KNOWN, new byte[32], 1, 100, 1));
  }

  /** Separates the σ-independent ocert/KES/VRF chain from the leader-stake threshold. */
  private static final class RecordingCrypto implements PeerHeaderValidator.HeaderCrypto {
    final List<Boolean> leadershipSeen = new ArrayList<>();
    final List<Ratio> sigmaSeen = new ArrayList<>();
    boolean stepsOneToThreeOk = true;
    boolean leadershipPasses = false;

    @Override
    public boolean verify(
        byte[] raw,
        byte[] nonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      leadershipSeen.add(checkLeadership);
      sigmaSeen.add(sigma);
      if (!stepsOneToThreeOk) {
        return false;
      }
      // A real σ = 0 can never win a slot; model that, so an absent issuer cannot pass by
      // accident even when the stub is told the threshold "passes".
      if (checkLeadership && sigma.numerator().signum() == 0) {
        return false;
      }
      return !checkLeadership || leadershipPasses;
    }
  }

  private static PeerHeaderValidator validator(
      RecordingCrypto crypto, Map<String, PoolDistribution.PoolStake> distribution) {
    return new PeerHeaderValidator(
        seed(),
        0L,
        new HashMap<>(),
        0L, // snapshot epoch 0 — the header below is in it, so the distribution is in force
        distribution,
        TEN_SLOT_EPOCHS,
        2L,
        crypto,
        100,
        LeadershipMode.ENFORCE,
        F);
  }

  // ── The defect: a definite zero-stake issuer must not bypass the gate ────────────────────────

  @Test
  void enforceRejectsAnIssuerAbsentFromAnAvailableSettledDistribution() {
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = true; // the threshold would pass for anyone who HAS stake
    PeerHeaderValidator v = validator(crypto, distributionWithOnlyTheKnownIssuer());

    assertFalse(
        v.verify(header(5, ISSUER_ABSENT, 0x20)),
        "an issuer absent from an in-force settled distribution has a definite sigma = 0 and "
            + "must be rejected in ENFORCE, not waved through as 'cannot judge'");
    assertEquals(
        List.of(true),
        crypto.leadershipSeen,
        "the leadership threshold must actually be asserted for the absent issuer");
    assertEquals(
        0,
        crypto.sigmaSeen.get(0).numerator().intValue(),
        "and it must be asserted with sigma = 0, the definite negative verdict");
  }

  // ── Controls: the three other distribution states are unchanged ──────────────────────────────

  @Test
  void enforceStillAdmitsAnIncludedIssuerThatClearsTheThreshold() {
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = true;
    PeerHeaderValidator v = validator(crypto, distributionWithOnlyTheKnownIssuer());
    assertTrue(v.verify(header(5, ISSUER_KNOWN, 0x20)), "a winning included issuer is admitted");
    assertEquals(List.of(true), crypto.leadershipSeen);
  }

  @Test
  void enforceStillRejectsAnIncludedIssuerThatFailsTheThreshold() {
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = false;
    PeerHeaderValidator v = validator(crypto, distributionWithOnlyTheKnownIssuer());
    assertFalse(v.verify(header(5, ISSUER_KNOWN, 0x20)), "a losing included issuer is rejected");
  }

  @Test
  void anUnavailableDistributionStillSkipsTheGateEntirely() {
    // The #149 posture, preserved: with NO distribution in force there is genuinely nothing to
    // judge against, so the sigma-independent chain alone decides admission. This is the case the
    // original condition was written for, and it must not become a rejection.
    //
    // CON3-3: an explicitly supplied EMPTY snapshot map is settled and in force, so the header
    // under test is verified one epoch PAST the snapshot epoch with no live source answering —
    // the genuinely unavailable shape (the validator wiring is untouched).
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = false; // would fail if ever asked — it must not be asked
    PeerHeaderValidator v = validator(crypto, Map.of());
    assertTrue(
        v.verify(header(15, ISSUER_ABSENT, 0x20)),
        "no distribution in force past the snapshot epoch ⇒ leadership is not judged");
    assertEquals(
        List.of(false),
        crypto.leadershipSeen,
        "and the threshold is never asserted when there is nothing to assert it against");
  }

  @Test
  void aForgedHeaderStillFailsOnTheSigmaIndependentChainAlone() {
    // Guard against the fix turning every rejection into a "leadership" rejection: steps 1-3
    // failing is a forgery, and stays decided before leadership is ever consulted.
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.stepsOneToThreeOk = false;
    PeerHeaderValidator v = validator(crypto, distributionWithOnlyTheKnownIssuer());
    assertFalse(v.verify(header(5, ISSUER_KNOWN, 0x20)));
  }
}
