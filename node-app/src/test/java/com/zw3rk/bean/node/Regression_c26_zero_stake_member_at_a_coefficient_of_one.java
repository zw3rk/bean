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
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.PeerHeaderValidator.LeadershipMode;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.replay.GenesisLeadership;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Defect C26 through the node's own paths: the production per-peer validator and the from-genesis
 * leadership decision. A pool that is in the stake distribution with a stake of zero leads at an
 * active-slot coefficient of one and does not lead below it; an issuer that is not in the
 * distribution does not lead at any coefficient.
 *
 * <p><b>The rules</b>, cardano-ledger {@code a8202cd7f3} (the revision bean follows):
 *
 * <ul>
 *   <li>{@code checkLeaderNatValue}, {@code
 *       libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:380-402}: {@code if
 *       activeSlotVal f == maxBound then True} ({@code :381-388}), before the stake is read; below
 *       one, a stake of zero gives {@code x = 0} and {@code ABOVE} ({@code :389-392}, {@code
 *       :400}). The relays' tag cardano-ledger-conway-1.22.1.0 has the same function at {@code
 *       libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/BHeader.hs:375-397};
 *   <li>a pool with a delegator is in the distribution whatever its delegators hold: {@code
 *       calculatePoolDistr'}, {@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:471-482} (relays {@code
 *       :449-459});
 *   <li>an issuer that is not in the distribution is refused before the leader value is read:
 *       {@code libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-206}
 *       (relays {@code :196-199}).
 * </ul>
 *
 * <p>The header is built with real keys; its leader value wins the slot for the whole stake at
 * {@code f = 1/20}.
 */
final class Regression_c26_zero_stake_member_at_a_coefficient_of_one {

  private static final long SLOT = 5000;
  private static final byte[] NONCE = fill(32, 4);
  private static final Ratio MAINNET_F = Ratio.of(1, 20);
  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(21_600L);

  private static final Sum6Kes.SignKey KES = Sum6Kes.genKey(fill(Sum6Kes.SEED_SIZE, 1));
  private static final byte[] COLD_SECRET = fill(Ed25519.SECRET_KEY_SIZE, 2);
  private static final byte[] COLD_VKEY = Ed25519.derivePublicKey(COLD_SECRET);
  private static final byte[] ISSUER_POOL = Blake2b.hash224(COLD_VKEY);
  private static final byte[] OTHER_POOL = Blake2b.hash224(fill(32, 0x70));
  private static final Vrf.KeyPair VRF = leaderKey();
  private static final byte[] VRF_KEY_HASH = Blake2b.hash256(VRF.verificationKey());
  private static final BlockHeader HEADER = BlockHeader.decodeConway(forge());

  private static byte[] fill(int n, int b) {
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
            fill(32, 0x20),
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

  private static PoolDistribution.PoolStake otherPool() {
    return new PoolDistribution.PoolStake(OTHER_POOL, new byte[32], 1, 1, 1);
  }

  /** The issuer in the distribution with a stake of zero, beside a pool that holds it all. */
  private static PoolDistribution withTheIssuerAtZeroStake() {
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(ISSUER_POOL, VRF_KEY_HASH, 0, 1, 0), otherPool()),
        1L);
  }

  /** A distribution that does not hold the issuer. */
  private static PoolDistribution withoutTheIssuer() {
    return new PoolDistribution(List.of(otherPool()), 1L);
  }

  /** The production per-peer validator (enforce, the compiled default) over real headers. */
  private static boolean admitted(PoolDistribution pd, Ratio f) {
    assertEquals(
        LeadershipMode.ENFORCE,
        PeerHeaderValidator.defaultLeadershipMode(),
        "this JVM runs the compiled default");
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(NONCE), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
    return PeerHeaderValidator.forSnapshot(
            nonces, 0L, Map.of(), 0L, pd, EPOCHS, new PraosParams(108, f, 129_600L, 62))
        .verify(HEADER);
  }

  /**
   * The defect: a member with a stake of zero is admitted at {@code f = 1} ({@code
   * BlockHeader.hs:381-388}).
   */
  @Test
  void theProductionChainAdmitsAMemberWithAStakeOfZeroAtACoefficientOfOne() {
    assertTrue(admitted(withTheIssuerAtZeroStake(), Ratio.ONE));
  }

  /**
   * The valid neighbours: the same member is refused below one ({@code BlockHeader.hs:389-392},
   * {@code :400}), and an issuer that is not in the distribution is refused at one and below it
   * ({@code Overlay.hs:203-206}).
   */
  @Test
  void theProductionChainRefusesItBelowOneAndRefusesAnAbsentIssuerEverywhere() {
    for (Ratio f : List.of(MAINNET_F, Ratio.of(1, 2))) {
      assertFalse(admitted(withTheIssuerAtZeroStake(), f), "member, stake zero, f = " + f);
    }
    for (Ratio f : List.of(MAINNET_F, Ratio.of(1, 2), Ratio.ONE)) {
      assertFalse(admitted(withoutTheIssuer(), f), "absent issuer, f = " + f);
    }
  }

  /**
   * The same three verdicts in the from-genesis leadership decision, on a stake slot ({@code d = 0}
   * in force): a member with a stake of zero leads at {@code f = 1} for every leader value and at
   * no coefficient below it; an absent issuer never leads.
   */
  @Test
  void theGenesisLeadershipDecisionHasTheSameThreeVerdicts() throws Exception {
    ShelleyGenesis g;
    try (var in = getClass().getResourceAsStream("/genesis/preview-shelley-genesis.json")) {
      assertNotNull(in, "vendored preview shelley-genesis resource present");
      g = ShelleyGenesis.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
    String pool = "ab".repeat(28);
    List<BigInteger> leaderValues =
        List.of(BigInteger.ZERO, LeaderElection.CERT_NAT_MAX.subtract(BigInteger.ONE));
    for (BigInteger value : leaderValues) {
      assertTrue(
          GenesisLeadership.leads(7, pool, value, Ratio.ZERO, Ratio.ONE, 0.0, g, false),
          "member, stake zero, f = 1, leader value " + value);
      assertFalse(
          GenesisLeadership.leads(7, pool, value, Ratio.ZERO, MAINNET_F, 0.0, g, false),
          "member, stake zero, f = 1/20, leader value " + value);
      assertFalse(
          GenesisLeadership.leads(7, pool, value, Ratio.ZERO, Ratio.ONE, 0.0, g, true),
          "absent issuer, f = 1, leader value " + value);
    }
  }
}
