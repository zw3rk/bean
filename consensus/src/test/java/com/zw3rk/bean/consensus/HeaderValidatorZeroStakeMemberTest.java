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
 * Defect C26 at the header: a pool that <em>is</em> in the stake distribution with a stake of zero
 * is a different case from an issuer that is not in it, and the two have different verdicts at an
 * active-slot coefficient of one.
 *
 * <p><b>In the distribution, stake zero.</b> A registered pool with a delegator is in the
 * distribution whatever its delegators hold (cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:471-482}, {@code
 * calculatePoolDistr'}: the only filter is {@code spssNumDelegators spss > 0}; the relays' tag
 * cardano-ledger-conway-1.22.1.0 has it at {@code :449-459}). The lookup succeeds, so the header is
 * judged on its leader value ({@code
 * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:207-214}):
 *
 * <ul>
 *   <li>at {@code f = 1} the leader value passes without the stake being read ({@code
 *       libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388}; relays {@code
 *       libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/BHeader.hs:376-383}): the header
 *       is <b>accepted</b>;
 *   <li>below one, {@code x = 0} and the comparison is {@code ABOVE} for every leader value ({@code
 *       BlockHeader.hs:389-392}, {@code :400}): the header is <b>refused</b>.
 * </ul>
 *
 * <p><b>Not in the distribution.</b> Refused by the lookup at every coefficient ({@code
 * Overlay.hs:203-206}, {@code VRFKeyUnknown}).
 *
 * <p>The header is built with real keys and its leader value wins the slot for the whole stake at
 * {@code f = 1/20}.
 */
final class HeaderValidatorZeroStakeMemberTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview
  private static final long SLOT = 5000;
  private static final byte[] NONCE = bytes(4, 32);
  private static final Ratio MAINNET_F = Ratio.of(1, 20);

  private static final Sum6Kes.SignKey KES = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
  private static final byte[] COLD_SECRET = bytes(2, Ed25519.SECRET_KEY_SIZE);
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

  /**
   * A VRF key whose leader value at {@link #SLOT} wins for the whole stake at {@code f = 1/20}. It
   * is chosen by the comparison of {@code checkLeaderNatValue} below one, which this defect does
   * not touch.
   */
  private static Vrf.KeyPair leaderKey() {
    for (int seed = 100; seed < 2100; seed++) {
      Vrf.KeyPair k = Vrf.keypairFromSeed(bytes(seed, Vrf.SEED_SIZE));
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

  private static boolean verify(
      Ratio sigma, Ratio f, byte[] registeredVrfKeyHash, boolean issuerAbsent) {
    return HeaderValidator.verify(
        HEADER,
        NONCE,
        sigma,
        f,
        SLOTS_PER_KES_PERIOD,
        Sum6Kes.PERIODS,
        true,
        registeredVrfKeyHash,
        null,
        issuerAbsent);
  }

  /**
   * The defect: the header of a member with a stake of zero is accepted at {@code f = 1} ({@code
   * BlockHeader.hs:381-388}: {@code True} before {@code σ} is read; reached through {@code
   * Overlay.hs:207-214} because the lookup found the pool).
   */
  @Test
  void aMemberWithAStakeOfZeroIsAcceptedAtACoefficientOfOne() {
    assertTrue(verify(Ratio.ZERO, Ratio.ONE, VRF_KEY_HASH, false));
  }

  /**
   * The valid neighbour below one: the same member, the same header, refused at every coefficient
   * under one ({@code BlockHeader.hs:389-392}, {@code :400}: {@code x = 0}, {@code ABOVE}).
   */
  @Test
  void aMemberWithAStakeOfZeroIsRefusedBelowACoefficientOfOne() {
    for (Ratio f : List.of(MAINNET_F, Ratio.of(1, 2), Ratio.of(19, 20))) {
      assertFalse(verify(Ratio.ZERO, f, VRF_KEY_HASH, false), "refused at f = " + f);
    }
  }

  /**
   * The other case, which the leader value must not decide: an issuer that is not in the
   * distribution is refused at {@code f = 1} too, whatever stake is handed in with it ({@code
   * Overlay.hs:203-206}).
   */
  @Test
  void anAbsentIssuerIsRefusedAtACoefficientOfOne() {
    assertFalse(verify(Ratio.ZERO, Ratio.ONE, null, true));
    assertFalse(verify(Ratio.of(1, 1), Ratio.ONE, null, true));
  }
}
