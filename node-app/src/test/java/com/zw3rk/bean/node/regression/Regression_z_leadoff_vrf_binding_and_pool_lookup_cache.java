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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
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
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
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
 * Regression for {@code Z-LEADOFF} ({@code LEADOFF-1..5}):
 *
 * <ol>
 *   <li>{@link PoolDistribution} indexes pools by lowercase hex pool id for {@code O(1)} lookup via
 *       {@code poolForId(String)}, and {@link LedgerState#poolDistributionForEpoch(long)} answers
 *       {@code currentEpoch - 1} ({@code go}), {@code currentEpoch} ({@code set}), and {@code
 *       currentEpoch + 1} ({@code mark}), caching each distribution atomically and skipping
 *       recomputation on mid-epoch pool mutations when the snapshot carries its own frozen {@code
 *       poolVrfs}.
 *   <li>{@link PeerHeaderValidator#verify} and {@link HeaderMonitor#check} bind a header's VRF key
 *       only to the distribution of the header's own epoch ({@code go}/{@code set}/{@code mark}),
 *       never falling back to the potentially stale boot snapshot {@code stakeByPoolId} map when a
 *       header is outside the known snapshot window (cardano-ledger {@code a8202cd7f3} {@code
 *       State/SnapShots.hs:467-487}, ouroboros-consensus {@code Protocol/Praos.hs:571,584-592}).
 * </ol>
 */
final class Regression_z_leadoff_vrf_binding_and_pool_lookup_cache {

  private static final HexFormat HEX = HexFormat.of();
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final Ratio MAINNET_F = Ratio.of(1, 20);
  private static final int K = 108;

  /** Slot 25 sits in epoch 2 (T-1 when liveEpoch = 3) under {@link #TEN_SLOT_EPOCHS}. */
  private static final long EPOCH_2_SLOT = 25L;

  /** Slot 55 sits in epoch 5 (T+2 when liveEpoch = 3) under {@link #TEN_SLOT_EPOCHS}. */
  private static final long EPOCH_5_SLOT = 55L;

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

  /** The evolved epoch nonce at epoch 5 (five epoch ticks from {@link #SEED_NONCES} at epoch 0). */
  private static final byte[] EPOCH_5_NONCE =
      SEED_NONCES.tickEpoch().tickEpoch().tickEpoch().tickEpoch().tickEpoch().epoch().value();

  private static final Vrf.KeyPair VRF_OLD = leaderKey(EPOCH_2_SLOT, EPOCH_2_NONCE, 100);
  private static final byte[] VRF_OLD_HASH = Blake2b.hash256(VRF_OLD.verificationKey());

  private static final Vrf.KeyPair VRF_NEW_EPOCH_2 = leaderKey(EPOCH_2_SLOT, EPOCH_2_NONCE, 500);
  private static final byte[] VRF_NEW_EPOCH_2_HASH =
      Blake2b.hash256(VRF_NEW_EPOCH_2.verificationKey());

  private static final Vrf.KeyPair VRF_NEW_EPOCH_5 = leaderKey(EPOCH_5_SLOT, EPOCH_5_NONCE, 900);
  private static final byte[] VRF_NEW_EPOCH_5_HASH =
      Blake2b.hash256(VRF_NEW_EPOCH_5.verificationKey());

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
  void
      ledgerStatePoolDistributionForEpochServesGoSetMarkAndInvalidatesOnLegacyPoolMutationRollbackAndRestore() {
    Credential credA = Credential.keyHash(fill(28, 0x11));
    Credential credB = Credential.keyHash(fill(28, 0x22));
    String issuerHex = HEX.formatHex(ISSUER_POOL);
    String otherHex = HEX.formatHex(OTHER_POOL);
    byte[] otherVrfHash = fill(32, 0x99);

    StakeSnapshot goSnap =
        new StakeSnapshot(
            Map.of(credA, 500_000L, credB, 500_000L),
            Map.of(credA, ISSUER_POOL, credB, OTHER_POOL),
            Map.of(issuerHex, VRF_OLD_HASH, otherHex, otherVrfHash));
    StakeSnapshot setSnap =
        new StakeSnapshot(
            Map.of(credA, 600_000L, credB, 400_000L),
            Map.of(credA, ISSUER_POOL, credB, OTHER_POOL),
            Map.of(issuerHex, VRF_OLD_HASH, otherHex, otherVrfHash));
    StakeSnapshot markSnap =
        new StakeSnapshot(
            Map.of(credA, 700_000L, credB, 300_000L),
            Map.of(credA, ISSUER_POOL, credB, OTHER_POOL),
            Map.of(issuerHex, VRF_OLD_HASH, otherHex, otherVrfHash));

    LedgerState ledgerState = new LedgerState();
    ledgerState.seedSnapshots(markSnap, setSnap, goSnap, 5L);
    ledgerState.seedPoolVrfKeys(Map.of(issuerHex, VRF_OLD_HASH, otherHex, otherVrfHash));

    assertTrue(
        ledgerState.poolDistributionForEpoch(3L).isEmpty(),
        "poolDistributionForEpoch(currentEpoch - 2) must return Optional.empty()");
    assertTrue(
        ledgerState.poolDistributionForEpoch(7L).isEmpty(),
        "poolDistributionForEpoch(currentEpoch + 2) must return Optional.empty()");

    PoolDistribution goFirst = ledgerState.poolDistributionForEpoch(4L).orElseThrow();
    PoolDistribution goSecond = ledgerState.poolDistributionForEpoch(4L).orElseThrow();
    assertSame(
        goFirst,
        goSecond,
        "repeated poolDistributionForEpoch(currentEpoch - 1) calls must return the cached go"
            + " instance");
    assertEquals(500_000L, goFirst.poolForId(issuerHex).totalStake());

    PoolDistribution setFirst = ledgerState.poolDistributionForEpoch(5L).orElseThrow();
    PoolDistribution setSecond = ledgerState.poolDistributionForEpoch(5L).orElseThrow();
    assertSame(
        setFirst,
        setSecond,
        "repeated poolDistributionForEpoch(currentEpoch) calls must return the cached set"
            + " instance");
    assertEquals(600_000L, setFirst.poolForId(issuerHex).totalStake());
    assertEquals(400_000L, setFirst.poolForId(otherHex).totalStake());
    assertNull(setFirst.poolForId(HEX.formatHex(fill(28, 0xEE))));

    PoolDistribution markFirst = ledgerState.poolDistributionForEpoch(6L).orElseThrow();
    PoolDistribution markSecond = ledgerState.poolDistributionForEpoch(6L).orElseThrow();
    assertSame(
        markFirst,
        markSecond,
        "repeated poolDistributionForEpoch(currentEpoch + 1) calls must return the cached mark"
            + " instance");
    assertEquals(700_000L, markFirst.poolForId(issuerHex).totalStake());

    // LEADOFF-5: when a snapshot carries its own frozen poolVrfs != null, mutating registeredPools
    // mid-epoch must NOT recompute the cached PoolDistribution.
    byte[] ThirdPool = Blake2b.hash224(fill(32, 0x88));
    PoolParameters dummyParams = new PoolParameters(0L, 0L, Ratio.ZERO, credA, List.of());
    ledgerState.enableJournal(10);
    LedgerPoint anchor = new LedgerPoint(10L, fill(32, 0x01));
    ledgerState.beginBlock(anchor);
    ledgerState.commitBlock();
    LedgerPoint block1 = new LedgerPoint(11L, fill(32, 0x02));
    ledgerState.beginBlock(block1);
    ledgerState.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new StakeDelegationCerts.PoolRegistration(ThirdPool, fill(32, 0xAA), dummyParams)),
            List.of(),
            Map.of(),
            List.of()));
    ledgerState.commitBlock();
    assertSame(
        setFirst,
        ledgerState.poolDistributionForEpoch(5L).orElseThrow(),
        "frozen snapshot (poolVrfs != null) must not recompute PoolDistribution when"
            + " registeredPools mutates mid-epoch (LEADOFF-5)");
    assertSame(
        goFirst,
        ledgerState.poolDistributionForEpoch(4L).orElseThrow(),
        "frozen go snapshot (poolVrfs != null) must not recompute when registeredPools mutates");
    assertSame(
        markFirst,
        ledgerState.poolDistributionForEpoch(6L).orElseThrow(),
        "frozen mark snapshot (poolVrfs != null) must not recompute when registeredPools mutates");

    // LEADOFF-4: when a legacy snapshot (poolVrfs == null) is active, mutating registeredPools via
    // a PoolRegistration certificate invalidates the cached PoolDistribution; rolling back restores
    // the prior distribution; and restore(Snapshot) invalidates the cached distributions.
    StakeSnapshot legacySet =
        new StakeSnapshot(
            Map.of(credA, 600_000L, credB, 400_000L),
            Map.of(credA, ISSUER_POOL, credB, OTHER_POOL));
    LedgerState legacyState = new LedgerState();
    legacyState.seedSnapshots(legacySet, legacySet, legacySet, 5L);
    legacyState.seedPoolVrfKeys(Map.of(issuerHex, VRF_OLD_HASH));
    legacyState.enableJournal(10);
    legacyState.beginBlock(anchor);
    legacyState.commitBlock();

    // W4-S302-2: when go.poolVrfs() == null (legacy snapshot without frozen poolVrfs),
    // poolDistributionForEpoch(currentEpoch - 1) must return Optional.empty() rather than binding
    // T - 1 headers to today's live registeredPools VRF keys.
    assertTrue(
        legacyState.poolDistributionForEpoch(4L).isEmpty(),
        "legacy go snapshot (poolVrfs == null) must return Optional.empty() for currentEpoch - 1"
            + " (W4-S302-2)");

    PoolDistribution legacyBefore = legacyState.poolDistributionForEpoch(5L).orElseThrow();
    assertArrayEquals(VRF_OLD_HASH, legacyBefore.poolForId(issuerHex).vrfKeyHash());
    assertNull(
        legacyBefore.poolForId(otherHex),
        "unregistered pool must be absent from legacy snapshot distribution before registration");
    LedgerState.Snapshot beforeCertSnapshot = legacyState.snapshot();

    legacyState.beginBlock(block1);
    legacyState.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new StakeDelegationCerts.PoolRegistration(OTHER_POOL, otherVrfHash, dummyParams)),
            List.of(),
            Map.of(),
            List.of()));
    legacyState.commitBlock();

    PoolDistribution legacyAfterReg = legacyState.poolDistributionForEpoch(5L).orElseThrow();
    assertNotSame(
        legacyBefore,
        legacyAfterReg,
        "PoolRegistration on legacy snapshot must invalidate cached PoolDistribution");
    assertNotNull(legacyAfterReg.poolForId(otherHex));
    assertArrayEquals(otherVrfHash, legacyAfterReg.poolForId(otherHex).vrfKeyHash());

    // Rollback restores the prior distribution.
    legacyState.rollbackTo(anchor);
    PoolDistribution legacyAfterRollback = legacyState.poolDistributionForEpoch(5L).orElseThrow();
    assertNotSame(legacyAfterReg, legacyAfterRollback);
    assertNull(
        legacyAfterRollback.poolForId(otherHex),
        "rollback must invalidate cache and remove the rolled-back pool registration");

    // Mutating VRF key hash and then restoring from Snapshot invalidates cache and restores old
    // VRF.
    legacyState.seedPoolVrfKeys(Map.of(issuerHex, VRF_NEW_EPOCH_2_HASH, otherHex, otherVrfHash));
    PoolDistribution legacyAfterVrfUpdate = legacyState.poolDistributionForEpoch(5L).orElseThrow();
    assertArrayEquals(VRF_NEW_EPOCH_2_HASH, legacyAfterVrfUpdate.poolForId(issuerHex).vrfKeyHash());

    legacyState.restore(beforeCertSnapshot);
    PoolDistribution legacyAfterRestore = legacyState.poolDistributionForEpoch(5L).orElseThrow();
    assertNotSame(
        legacyAfterVrfUpdate,
        legacyAfterRestore,
        "restore(Snapshot) must invalidate cached PoolDistribution");
    assertArrayEquals(VRF_OLD_HASH, legacyAfterRestore.poolForId(issuerHex).vrfKeyHash());
    assertNull(legacyAfterRestore.poolForId(otherHex));
  }

  @Test
  void
      peerHeaderValidatorAndHeaderMonitorVerifyTMinusOneViaGoAndDeferTPlusTwoWithoutStaleBootFallback() {
    // Boot snapshot maps ISSUER_POOL -> VRF_OLD_HASH.
    PoolDistribution bootDistribution =
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(ISSUER_POOL, VRF_OLD_HASH, 1, 1, 1_000_000L)),
            1_000_000L);
    // Live source is at epoch T = 3, answering epochs 2 (go), 3 (set), and 4 (mark) with
    // ISSUER_POOL -> VRF_NEW, and returning Optional.empty() outside {2, 3, 4} (e.g. epoch 5 =
    // T+2).
    PoolDistribution rotatedEpoch2Dist =
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(
                    ISSUER_POOL, VRF_NEW_EPOCH_2_HASH, 1, 1, 1_000_000L)),
            1_000_000L);
    PoolDistributionSource liveSourceAtEpoch3 =
        new PoolDistributionSource() {
          @Override
          public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
            if (epoch == 2L || epoch == 3L || epoch == 4L) {
              return Optional.of(rotatedEpoch2Dist);
            }
            return Optional.empty();
          }

          @Override
          public long currentEpoch() {
            return 3L;
          }

          @Override
          public long leadershipSettledEpoch() {
            return 3L;
          }
        };

    PraosParams praos = new PraosParams(K, MAINNET_F, 129_600L, 62);

    // Epoch 2 (T-1) headers: VRF_NEW must be accepted via go; VRF_OLD must be rejected.
    BlockHeader epoch2NewVrfHeader = forgeHeader(EPOCH_2_SLOT, EPOCH_2_NONCE, VRF_NEW_EPOCH_2);
    BlockHeader epoch2OldVrfHeader = forgeHeader(EPOCH_2_SLOT, EPOCH_2_NONCE, VRF_OLD);

    PeerHeaderValidator validatorEpoch2Accept =
        PeerHeaderValidator.forSnapshot(
            SEED_NONCES, 0L, Map.of(), 0L, bootDistribution, TEN_SLOT_EPOCHS, praos);
    validatorEpoch2Accept.setLiveDistribution(liveSourceAtEpoch3);
    assertTrue(
        validatorEpoch2Accept.verify(epoch2NewVrfHeader),
        "PeerHeaderValidator must accept header at epoch T-1 (2) signed with VRF_NEW from go");

    PeerHeaderValidator validatorEpoch2Reject =
        PeerHeaderValidator.forSnapshot(
            SEED_NONCES, 0L, Map.of(), 0L, bootDistribution, TEN_SLOT_EPOCHS, praos);
    validatorEpoch2Reject.setLiveDistribution(liveSourceAtEpoch3);
    assertFalse(
        validatorEpoch2Reject.verify(epoch2OldVrfHeader),
        "PeerHeaderValidator must reject header at epoch T-1 (2) signed with stale VRF_OLD");

    HeaderMonitor monitorEpoch2Accept =
        new HeaderMonitor(
            SEED_NONCES,
            0L,
            TEN_SLOT_EPOCHS,
            bootDistribution,
            Map.of(),
            praos.activeSlotCoeff(),
            praos.randomnessStabilisationWindow(),
            praos.slotsPerKesPeriod(),
            praos.maxKesEvolutions());
    setLiveDistribution(monitorEpoch2Accept, liveSourceAtEpoch3);
    assertTrue(
        monitorEpoch2Accept.check(epoch2NewVrfHeader),
        "HeaderMonitor must accept header at epoch T-1 (2) signed with VRF_NEW from go");

    HeaderMonitor monitorEpoch2Reject =
        new HeaderMonitor(
            SEED_NONCES,
            0L,
            TEN_SLOT_EPOCHS,
            bootDistribution,
            Map.of(),
            praos.activeSlotCoeff(),
            praos.randomnessStabilisationWindow(),
            praos.slotsPerKesPeriod(),
            praos.maxKesEvolutions());
    setLiveDistribution(monitorEpoch2Reject, liveSourceAtEpoch3);
    assertFalse(
        monitorEpoch2Reject.check(epoch2OldVrfHeader),
        "HeaderMonitor must reject header at epoch T-1 (2) signed with stale VRF_OLD");

    // Epoch 5 (T+2) header: liveSourceAtEpoch3 returns Optional.empty(); header signed with
    // rotated VRF_NEW must NOT be rejected against the stale boot VRF_OLD_HASH (LEADOFF-1).
    BlockHeader epoch5NewVrfHeader = forgeHeader(EPOCH_5_SLOT, EPOCH_5_NONCE, VRF_NEW_EPOCH_5);

    PeerHeaderValidator validatorEpoch5Defer =
        PeerHeaderValidator.forSnapshot(
            SEED_NONCES, 0L, Map.of(), 0L, bootDistribution, TEN_SLOT_EPOCHS, praos);
    validatorEpoch5Defer.setLiveDistribution(liveSourceAtEpoch3);
    assertTrue(
        validatorEpoch5Defer.verify(epoch5NewVrfHeader),
        "PeerHeaderValidator must defer VRF key binding at epoch T+2 (5) rather than binding to"
            + " stale boot VRF_OLD_HASH (LEADOFF-1)");

    HeaderMonitor monitorEpoch5Defer =
        new HeaderMonitor(
            SEED_NONCES,
            0L,
            TEN_SLOT_EPOCHS,
            bootDistribution,
            Map.of(),
            praos.activeSlotCoeff(),
            praos.randomnessStabilisationWindow(),
            praos.slotsPerKesPeriod(),
            praos.maxKesEvolutions());
    setLiveDistribution(monitorEpoch5Defer, liveSourceAtEpoch3);
    assertTrue(
        monitorEpoch5Defer.check(epoch5NewVrfHeader),
        "HeaderMonitor must defer VRF key binding at epoch T+2 (5) rather than binding to stale"
            + " boot VRF_OLD_HASH (LEADOFF-1)");
  }

  private static void setLiveDistribution(
      HeaderMonitor monitor, PoolDistributionSource liveSource) {
    try {
      var m =
          HeaderMonitor.class.getDeclaredMethod(
              "setLiveDistribution", PoolDistributionSource.class);
      m.setAccessible(true);
      m.invoke(monitor, liveSource);
    } catch (ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }
}
