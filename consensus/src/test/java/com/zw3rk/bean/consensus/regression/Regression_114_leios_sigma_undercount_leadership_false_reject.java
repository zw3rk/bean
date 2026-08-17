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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression for the Leios σ under-count → {@code HEADER_CRYPTO} leadership false-reject (#114 /
 * #158; RCA: {@code lode/research/leios/sigma-undercount-header-false-reject.md}).
 *
 * <p>Live (2026-07-05, magic-164 testnet, Dijkstra / pv-12): the leios producer 100 %-orphaned and
 * <b>froze</b> because {@link HeaderValidator#verify} <b>false-rejected the canonical block 130853 @
 * slot 3043010</b> (pool {@code 6f33bff1…}, a registered third-party testnet SPO with pledge)
 * ~20,280×, logging {@code type=HEADER_CRYPTO detail=… KES/VRF/op-cert crypto chain}.
 * The {@code -Dcardano.bean.header.diag=true} trace pinned the failing sub-check as {@code [hdr-diag]
 * REJECT slot 3043010 LEADERSHIP} — the leader-σ threshold (step 4), <b>not</b> VRF/η, KES, or the
 * op-cert. bean's stake distribution σ <b>under-counts</b> that pool, so the threshold {@code 1 −
 * (1 − f)^σ} is too small and the pool's <em>valid</em> VRF leader value is rejected. Because bean
 * could never follow past 3043010, as a {@code --producer} it forged its own continuation on the
 * last block it held (slot 3043001) → 204 orphaned blocks, stranded on its own fork. The mitigation
 * ({@code -Dcardano.bean.peer.leadership.off=true}, which the Preview producer already runs) disables
 * <em>only</em> the leader-σ threshold on followed headers; the real fix (correct the σ under-count,
 * #158/#114) is deferred.
 *
 * <p>This pins the <b>σ → leadership-verdict coupling</b> with <b>synthetic ground truth</b> and no
 * external oracle — every expected value is derived inside the test, never read from a live
 * service: forge a <em>real</em> header (valid VRF/KES/op-cert)
 * whose VRF leader value lands, <b>by construction</b>, in the band between the under-counted and the
 * true σ thresholds, then assert the full triple. {@code f} and σ are synthetic — chosen wide so the
 * leader-value band is generous and the VRF search is cheap; the <em>mechanism</em>, not the
 * magnitudes, mirrors the live 3043010 reject (the threshold math itself is bit-exact vs
 * cardano-ledger and never a cause).
 */
final class Regression_114_leios_sigma_undercount_leadership_false_reject {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview/testnet; slots stay in period 0

  /**
   * A synthetic active-slot coefficient (0.9) — deliberately far from the real 1/20 so the leader
   * thresholds are wide and a VRF output lands in the under-count band within a few slots.
   */
  private static final Ratio F = Ratio.of(9, 10);

  /**
   * The pool's <em>true</em> relative stake (0.6) → threshold {@code 1 − 0.1^0.6 ≈ 0.749}: a
   * genuine leader for a leader value below ~0.749.
   */
  private static final Ratio SIGMA_TRUE = Ratio.of(6, 10);

  /**
   * bean's <em>under-counted</em> σ for the same pool (0.1) → threshold {@code 1 − 0.1^0.1 ≈ 0.206}:
   * the same leader value no longer clears it. The [0.206, 0.749) gap is where the false-reject lives.
   */
  private static final Ratio SIGMA_UNDER = Ratio.of(1, 10);

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** Everything needed to replay the reject: a real forged header + the slot it was forged at. */
  private record Fixture(byte[] header, long slot) {}

  /**
   * Forge a real Conway/Praos header (valid op-cert + KES signature + VRF certificate) at a slot
   * whose VRF leader value falls, by construction, strictly between the under-counted and the true σ
   * thresholds — i.e. a genuine leader under {@link #SIGMA_TRUE} but not under {@link #SIGMA_UNDER}.
   * Deterministic: fixed keys + nonce ⇒ the same witness slot every run.
   */
  private static Fixture forgeInBand() {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    byte[] nonce = bytes(4, 32);

    // Search for a slot whose real VRF leader value clears SIGMA_TRUE's threshold but not
    // SIGMA_UNDER's — the exact predicate HeaderValidator.verify step 4 evaluates, so the three
    // assertions below hold by construction. ~half of slots qualify (the band is ~0.54 wide).
    for (long slot = 1000; slot < 1000 + 4096; slot++) {
      BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, vrf.secretKey());
      BigInteger leaderValue = LeaderElection.leaderValue(cert.output());
      boolean leadsTrue = LeaderElection.isLeader(leaderValue, SIGMA_TRUE, F);
      boolean leadsUnder = LeaderElection.isLeader(leaderValue, SIGMA_UNDER, F);
      if (leadsTrue && !leadsUnder) {
        byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
        OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
        byte[] headerBody =
            BlockForge.headerBody(
                1, slot, null, coldVkey, vrf.verificationKey(), cert, 4, bytes(0, 32), opcert, 12, 0);
        return new Fixture(BlockForge.forgeHeader(headerBody, kes, 0), slot);
      }
    }
    throw new IllegalStateException("no slot in the σ under-count band (band should be ~0.54 wide)");
  }

  /**
   * NEGATIVE (the bug): with leadership enforcement ON and the <b>under-counted</b> σ, a genuine
   * leader's canonical header is <b>false-rejected</b> — the 3043010 reject reproduced. The
   * ocert/KES/VRF chain is sound (see the positive tests); only the leader-σ threshold rejects it.
   */
  @Test
  void underCountedSigmaFalseRejectsAGenuineLeader() {
    Fixture f = forgeInBand();
    byte[] nonce = bytes(4, 32);
    assertFalse(
        HeaderValidator.verify(f.header(), nonce, SIGMA_UNDER, F, SLOTS_PER_KES_PERIOD),
        "under-counted σ false-rejects a genuine leader (HEADER_CRYPTO = LEADERSHIP), as at slot"
            + " 3043010");
  }

  /**
   * POSITIVE (the mitigation): the <b>same</b> header with leadership OFF ({@code
   * checkLeadership=false} — the {@code -Dcardano.bean.peer.leadership.off} path) is <b>accepted</b>.
   * This is exactly what unblocked the leios follow: the σ-independent op-cert/KES/VRF chain still
   * verifies, so forgery resistance is unchanged while the broken-σ threshold is skipped.
   */
  @Test
  void leadershipOffAcceptsTheSameHeaderBecauseVrfAndKesAreSound() {
    Fixture f = forgeInBand();
    byte[] nonce = bytes(4, 32);
    assertTrue(
        HeaderValidator.verify(
            f.header(), nonce, SIGMA_UNDER, F, SLOTS_PER_KES_PERIOD, Sum6Kes.PERIODS, false),
        "leadership off (peer.leadership.off) accepts — op-cert/KES/VRF are sound");
  }

  /**
   * POSITIVE (the correct case): the <b>same</b> header with the <b>true</b> σ and leadership ON is
   * <b>accepted</b>. Since only σ changed between this and the negative test, the reject there was
   * <b>purely the under-count</b>, not a crypto failure — the real fix (#158/#114) is to correct σ so
   * enforcement can stay ON.
   */
  @Test
  void correctSigmaAcceptsTheSameHeaderProvingTheRejectIsPurelyTheUnderCount() {
    Fixture f = forgeInBand();
    byte[] nonce = bytes(4, 32);
    assertTrue(
        HeaderValidator.verify(f.header(), nonce, SIGMA_TRUE, F, SLOTS_PER_KES_PERIOD),
        "the true σ accepts the same header — the reject was the σ under-count alone");
  }
}
