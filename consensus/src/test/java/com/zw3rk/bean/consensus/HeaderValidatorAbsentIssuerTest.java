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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Defect C26, first half: an issuer that has no entry in the stake distribution is refused by a
 * check of its own, not by the leader value.
 *
 * <p><b>The rule.</b> The ledger looks the issuer up in the pool distribution before it looks at
 * anything the VRF says, and refuses a header whose issuer is not there ({@code VRFKeyUnknown}):
 *
 * <ul>
 *   <li>cardano-ledger {@code a8202cd7f3} (the revision bean follows), {@code
 *       libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-206}, {@code
 *       praosVrfChecks}: {@code case Map.lookup hk pd of Nothing -> throwError $ VRFKeyUnknown hk};
 *       the registered VRF key ({@code :208-210}), the proofs ({@code :211}) and the leader value
 *       ({@code :212-214}) come after it, in the {@code Just} branch only;
 *   <li>cardano-ledger-conway-1.22.1.0 (what the relays run), the same file, {@code :196-199}, the
 *       same text;
 *   <li>the Praos form, used from Babbage on: ouroboros-consensus 3.0.1.0, {@code
 *       ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:579-581}
 *       ({@code doValidateVRFSignature}), after the KES check ({@code :484}, {@code :487}).
 * </ul>
 *
 * <p>The leader value is a different rule ({@code checkLeaderNatValue}, cardano-ledger {@code
 * a8202cd7f3} {@code libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:380-402}),
 * and at an active-slot coefficient of one it succeeds without reading the stake ({@code
 * :381-388}). A validator that expresses "not in the distribution" as "a stake of zero" therefore
 * has no refusal left there.
 *
 * <p>Every header here is built with real keys: a valid operational certificate, a valid KES
 * signature, a valid VRF proof, and a leader value that wins the slot for a pool holding the whole
 * stake at {@code f = 1/20}. What the stake distribution says about the issuer is the only thing
 * that differs between a refused header and an accepted one.
 */
final class HeaderValidatorAbsentIssuerTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview
  private static final long SLOT = 5000;
  private static final byte[] NONCE = bytes(4, 32);
  private static final Ratio MAINNET_F = Ratio.of(1, 20);
  private static final Ratio WHOLE_STAKE = Ratio.of(1, 1);

  private static final Sum6Kes.SignKey KES = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
  private static final byte[] COLD_SECRET = bytes(2, Ed25519.SECRET_KEY_SIZE);

  /** A VRF key whose output wins {@link #SLOT} for the whole stake at {@code f = 1/20}. */
  private static final Vrf.KeyPair VRF = leaderKey();

  private static final byte[] VRF_KEY_HASH = Blake2b.hash256(VRF.verificationKey());
  private static final byte[] HEADER = forge();

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static Vrf.KeyPair leaderKey() {
    for (int seed = 100; seed < 2100; seed++) {
      Vrf.KeyPair k = Vrf.keypairFromSeed(bytes(seed, Vrf.SEED_SIZE));
      BlockForge.VrfCert cert = BlockForge.evaluateVrf(SLOT, NONCE, k.secretKey());
      if (LeaderElection.isLeader(
          LeaderElection.leaderValue(cert.output()), WHOLE_STAKE, MAINNET_F)) {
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
            null,
            Ed25519.derivePublicKey(COLD_SECRET),
            VRF.verificationKey(),
            cert,
            4,
            bytes(0, 32),
            opcert,
            10,
            0);
    return BlockForge.forgeHeader(body, KES, 0);
  }

  /** The widest {@code verify}: what the caller's lookup found is its last argument. */
  private static boolean verify(
      Ratio sigma,
      Ratio f,
      boolean checkLeadership,
      byte[] registeredVrfKeyHash,
      boolean issuerAbsent) {
    return HeaderValidator.verify(
        HEADER,
        NONCE,
        sigma,
        f,
        SLOTS_PER_KES_PERIOD,
        Sum6Kes.PERIODS,
        checkLeadership,
        registeredVrfKeyHash,
        null,
        issuerAbsent);
  }

  /**
   * The defect: the refusal of an absent issuer must not be the leader value's to give. Here the
   * leader value passes (it wins the slot for the stake handed in, at both coefficients), and the
   * header is refused all the same, because the lookup found no entry ({@code Overlay.hs:203-206}:
   * {@code Nothing -> throwError $ VRFKeyUnknown hk}, before {@code checkLeaderValue} at {@code
   * :212-214}).
   */
  @Test
  void anAbsentIssuerIsRefusedThoughItsLeaderValuePasses() {
    for (Ratio f : List.of(MAINNET_F, Ratio.ONE)) {
      assertFalse(
          verify(WHOLE_STAKE, f, true, null, true),
          "an issuer absent from the stake distribution is refused at f = " + f);
    }
  }

  /**
   * The refusal is the lookup's, so it holds for a caller that does not assert the leader
   * threshold: the flag says the issuer is not in the distribution, and that alone refuses ({@code
   * Overlay.hs:203-206}).
   */
  @Test
  void theRefusalDoesNotDependOnTheLeaderThresholdBeingAsked() {
    assertFalse(verify(WHOLE_STAKE, MAINNET_F, false, null, true));
    assertFalse(verify(WHOLE_STAKE, Ratio.ONE, false, null, true));
  }

  /**
   * At an active-slot coefficient of one, with the stake of zero that callers used to hand in for
   * an absent issuer: refused. {@code checkLeaderNatValue} is {@code True} there without reading
   * the stake ({@code BlockHeader.hs:381-388}), so only the lookup ({@code Overlay.hs:203-206}) can
   * refuse this header; the test fails as soon as the leader value is given the ledger's order
   * without the membership check in place.
   */
  @Test
  void anAbsentIssuerIsRefusedAtACoefficientOfOneWithAStakeOfZero() {
    assertFalse(verify(Ratio.ZERO, Ratio.ONE, true, null, true));
  }

  /**
   * The valid neighbour: the same header from an issuer that is in the distribution, with the VRF
   * key it registered, is accepted at both coefficients ({@code Overlay.hs:207-214}, the {@code
   * Just} branch).
   */
  @Test
  void theSameHeaderFromAMemberOfTheDistributionIsAccepted() {
    for (Ratio f : List.of(MAINNET_F, Ratio.ONE)) {
      assertTrue(
          verify(WHOLE_STAKE, f, true, VRF_KEY_HASH, false),
          "a member whose leader value wins is accepted at f = " + f);
    }
  }

  /**
   * At the coefficient the public networks run, {@code f = 1/20}, no verdict moves: the header of
   * an absent issuer was refused when it was handed in as a stake of zero and still is, with the
   * flag or without it ({@code x = 0} gives {@code ABOVE} for every leader value, {@code
   * BlockHeader.hs:389-392}, {@code :400}); and a member with a stake of zero does not lead there
   * either.
   */
  @Test
  void atTheMainnetCoefficientTheSameHeadersAreRefusedAsBefore() {
    assertFalse(verify(Ratio.ZERO, MAINNET_F, true, null, false), "as callers passed it before");
    assertFalse(verify(Ratio.ZERO, MAINNET_F, true, null, true), "and through the lookup's flag");
    assertFalse(
        verify(Ratio.ZERO, MAINNET_F, true, VRF_KEY_HASH, false),
        "a member with a stake of zero does not lead below f = 1");
  }
}
