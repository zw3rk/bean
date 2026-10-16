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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.node.PeerHeaderValidator;
import com.zw3rk.bean.node.PraosParams;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for {@code Z-LEADOFF} / {@code Z-NOSYNCRATE}:
 *
 * <ol>
 *   <li>{@link PoolDistribution} indexes pools by lowercase hex pool id for {@code O(1)} lookup via
 *       {@code poolForId(String)}, and {@link LedgerState#poolDistributionForEpoch(long)} caches
 *       the computed {@link PoolDistribution} for {@code currentEpoch} ({@code set}) and {@code
 *       currentEpoch + 1} ({@code mark}) across repeated header checks.
 *   <li>{@link PeerHeaderValidator#verify} and {@link HeaderMonitor#check} fall back to the pool's
 *       known {@code vrfKeyHash} in {@code stakeByPoolId} when {@code stake == null} (e.g. past the
 *       snapshot epoch when {@code liveDistribution} has no distribution for {@code currentEpoch}),
 *       so a known pool signing with the wrong VRF key is still refused ({@code VRFKeyWrongVRFKey},
 *       cardano-ledger {@code a8202cd7f3} {@code TPraos/Rules/Overlay.hs:209-211},
 *       ouroboros-consensus {@code Protocol/Praos.hs:582-586}).
 * </ol>
 */
final class Regression_z_leadoff_vrf_binding_and_pool_lookup_cache {

  private static final HexFormat HEX = HexFormat.of();
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final Ratio MAINNET_F = Ratio.of(1, 20);
  private static final int K = 108;

  /** Slot 25 sits in epoch 2 under {@link #TEN_SLOT_EPOCHS} (past snapshot epoch 0). */
  private static final long FUTURE_EPOCH_SLOT = 25L;

  private static final Sum6Kes.SignKey KES = Sum6Kes.genKey(fill(Sum6Kes.SEED_SIZE, 1));
  private static final byte[] COLD_SECRET = fill(Ed25519.SECRET_KEY_SIZE, 2);
  private static final byte[] COLD_VKEY = Ed25519.derivePublicKey(COLD_SECRET);
  private static final byte[] ISSUER_POOL = Blake2b.hash224(COLD_VKEY);
  private static final byte[] OTHER_POOL = Blake2b.hash224(fill(32, 0x70));

  private static final PraosNonces SEED_NONCES =
      new PraosNonces(
          new Nonce(fill(32, 4)),
          Nonce.NEUTRAL,
          new Nonce(fill(32, 0x0C)),
          Nonce.NEUTRAL,
          new Nonce(fill(32, 0x0B)));

  /** The evolved epoch nonce at epoch 2 (two epoch ticks from {@link #SEED_NONCES} at epoch 0). */
  private static final byte[] EPOCH_2_NONCE = SEED_NONCES.tickEpoch().tickEpoch().epoch().value();

  private static final Vrf.KeyPair REGISTERED_VRF =
      leaderKey(FUTURE_EPOCH_SLOT, EPOCH_2_NONCE, 100);
  private static final byte[] REGISTERED_VRF_HASH =
      Blake2b.hash256(REGISTERED_VRF.verificationKey());

  private static final Vrf.KeyPair WRONG_VRF = leaderKey(FUTURE_EPOCH_SLOT, EPOCH_2_NONCE, 500);

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static Vrf.KeyPair leaderKey(long slot, byte[] nonce, int from) {
    for (int s = from; s < from + 2000; s++) {
      Vrf.KeyPair k = Vrf.keypairFromSeed(fill(Vrf.SEED_SIZE, s));
      BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, k.secretKey());
      if (LeaderElection.isLeader(
          LeaderElection.leaderValue(cert.output()), Ratio.ONE, MAINNET_F)) {
        return k;
      }
    }
    throw new IllegalStateException("no leader key found from seed " + from);
  }

  private static BlockHeader forgeHeader(long slot, byte[] nonce, Vrf.KeyPair vrfKey) {
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(KES), 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, vrfKey.secretKey());
    byte[] body =
        BlockForge.headerBody(
            1,
            slot,
            fill(32, 0x20),
            COLD_VKEY,
            vrfKey.verificationKey(),
            cert,
            4,
            fill(32, 0x40),
            opcert,
            10,
            0);
    return BlockHeader.decodeConway(BlockForge.forgeHeader(body, KES, 0));
  }

  @Test
  void ledgerStateCachesEpochPoolDistributionAndPoolDistributionResolvesByHexId() throws Exception {
    Credential credA = Credential.keyHash(fill(28, 0x11));
    Credential credB = Credential.keyHash(fill(28, 0x22));
    String issuerHex = HEX.formatHex(ISSUER_POOL);
    String otherHex = HEX.formatHex(OTHER_POOL);
    byte[] otherVrfHash = fill(32, 0x99);

    StakeSnapshot setSnap =
        new StakeSnapshot(
            Map.of(credA, 600_000L, credB, 400_000L),
            Map.of(credA, ISSUER_POOL, credB, OTHER_POOL),
            Map.of(issuerHex, REGISTERED_VRF_HASH, otherHex, otherVrfHash));
    StakeSnapshot markSnap =
        new StakeSnapshot(
            Map.of(credA, 700_000L, credB, 300_000L),
            Map.of(credA, ISSUER_POOL, credB, OTHER_POOL),
            Map.of(issuerHex, REGISTERED_VRF_HASH, otherHex, otherVrfHash));
    StakeSnapshot goSnap =
        new StakeSnapshot(Map.of(), Map.of(), Map.of(issuerHex, REGISTERED_VRF_HASH));

    LedgerState ledgerState = new LedgerState();
    ledgerState.seedSnapshots(markSnap, setSnap, goSnap, 10L);
    ledgerState.seedPoolVrfKeys(Map.of(issuerHex, REGISTERED_VRF_HASH, otherHex, otherVrfHash));

    PoolDistribution setFirst = ledgerState.poolDistributionForEpoch(10L).orElseThrow();
    PoolDistribution setSecond = ledgerState.poolDistributionForEpoch(10L).orElseThrow();
    assertSame(
        setFirst,
        setSecond,
        "repeated poolDistributionForEpoch(currentEpoch) calls must return the cached instance");

    PoolDistribution markFirst = ledgerState.poolDistributionForEpoch(11L).orElseThrow();
    PoolDistribution markSecond = ledgerState.poolDistributionForEpoch(11L).orElseThrow();
    assertSame(
        markFirst,
        markSecond,
        "repeated poolDistributionForEpoch(currentEpoch + 1) calls must return the cached"
            + " instance");

    PoolDistribution.PoolStake resolvedIssuer = setFirst.poolForId(issuerHex);
    PoolDistribution.PoolStake resolvedOther = setFirst.poolForId(otherHex);
    assertEquals(600_000L, resolvedIssuer.totalStake());
    assertEquals(400_000L, resolvedOther.totalStake());
    assertNull(setFirst.poolForId(HEX.formatHex(fill(28, 0xEE))));
  }

  @Test
  void peerHeaderValidatorAndHeaderMonitorBindFallbackVrfKeyPastSnapshotEpoch() {
    PoolDistribution snapshotDistribution =
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(ISSUER_POOL, REGISTERED_VRF_HASH, 1, 1, 1_000_000L)),
            1_000_000L);
    PraosParams praos = new PraosParams(K, MAINNET_F, 129_600L, 62);

    BlockHeader wrongVrfHeader = forgeHeader(FUTURE_EPOCH_SLOT, EPOCH_2_NONCE, WRONG_VRF);
    BlockHeader matchingVrfHeader = forgeHeader(FUTURE_EPOCH_SLOT, EPOCH_2_NONCE, REGISTERED_VRF);

    // 1. PeerHeaderValidator: currentEpoch (2) > snapshotEpoch (0), liveDistribution returns empty
    // for epoch 2 (e.g. currentEpoch > ledgerEpoch + 1).
    PeerHeaderValidator validatorRejecting =
        PeerHeaderValidator.forSnapshot(
            SEED_NONCES, 0L, Map.of(), 0L, snapshotDistribution, TEN_SLOT_EPOCHS, praos);
    validatorRejecting.setLiveDistribution(epoch -> Optional.empty());
    assertFalse(
        validatorRejecting.verify(wrongVrfHeader),
        "PeerHeaderValidator must reject a known pool signing with the wrong VRF key even when"
            + " liveDistribution is empty for currentEpoch");

    PeerHeaderValidator validatorAccepting =
        PeerHeaderValidator.forSnapshot(
            SEED_NONCES, 0L, Map.of(), 0L, snapshotDistribution, TEN_SLOT_EPOCHS, praos);
    validatorAccepting.setLiveDistribution(epoch -> Optional.empty());
    assertTrue(
        validatorAccepting.verify(matchingVrfHeader),
        "PeerHeaderValidator must accept the known pool when signed with its registered VRF key");

    // 2. HeaderMonitor: currentEpoch (2) > snapshotEpoch (0), liveDistribution is empty for
    // epoch 2.
    HeaderMonitor monitorRejecting =
        new HeaderMonitor(
            SEED_NONCES,
            0L,
            TEN_SLOT_EPOCHS,
            snapshotDistribution,
            Map.of(),
            praos.activeSlotCoeff(),
            praos.randomnessStabilisationWindow(),
            praos.slotsPerKesPeriod(),
            praos.maxKesEvolutions());
    assertFalse(
        monitorRejecting.check(wrongVrfHeader),
        "HeaderMonitor must reject a known pool signing with the wrong VRF key even when"
            + " liveDistribution is empty for currentEpoch");

    HeaderMonitor monitorAccepting =
        new HeaderMonitor(
            SEED_NONCES,
            0L,
            TEN_SLOT_EPOCHS,
            snapshotDistribution,
            Map.of(),
            praos.activeSlotCoeff(),
            praos.randomnessStabilisationWindow(),
            praos.slotsPerKesPeriod(),
            praos.maxKesEvolutions());
    assertTrue(
        monitorAccepting.check(matchingVrfHeader),
        "HeaderMonitor must accept the known pool when signed with its registered VRF key");
  }
}
