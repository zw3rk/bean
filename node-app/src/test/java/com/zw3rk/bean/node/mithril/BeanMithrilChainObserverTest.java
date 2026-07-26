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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link BeanMithrilChainObserver} — beacon/epoch/immutable-number plumbing, mark/set
 * epoch-boundary selection, and the pre-genesis / unknown-epoch failure modes (design phase S3,
 * {@code lode/plan/bean-native-mithril.md} §S3). The σ-equivalence gate itself (stake distribution
 * equals bean's internal leader-election σ source) lives in {@link
 * BeanMithrilChainObserverSigmaEquivalenceTest} — kept separate so this file stays focused on the
 * observer's own plumbing/error-handling contract.
 */
final class BeanMithrilChainObserverTest {

  @TempDir Path tempDir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerStateTracker trackerAtEpoch(long epoch) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, epoch);
    return new LedgerStateTracker(ledger);
  }

  private ImmutableDb emptyStore() {
    return new ImmutableDb(tempDir.resolve("immutable"));
  }

  private static void appendOneBlock(ImmutableDb db, long slot) {
    db.append(0, slot, filled(32, 0x01), filled(90, 0x02), filled(10, 0x03));
  }

  // ---- (+) beacon/epoch/immutable-number, mainnet fixture -----------------------------------

  @Test
  void beaconForMainnetMagicMatchesTheFixture() {
    LedgerStateTracker tracker = trackerAtEpoch(200L);
    try (ImmutableDb db = emptyStore()) {
      // 216_005 / 21_600 (mainnet's Byron-prefix chunk size, applied whole-chain per
      // ouroboros-consensus HFC "chunk info from the first era" — BeanMithrilChainObserver's class
      // Javadoc) floors to chunk 10; deliberately not chunk-boundary-aligned to pin the floor, not
      // just an exact multiple.
      appendOneBlock(db, 216_005L);
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L /* mainnet */, () -> Era.CONWAY, Optional::empty);

      assertEquals(200L, observer.currentEpoch());
      MithrilBeacon beacon = observer.beacon();
      assertEquals(
          "mainnet", beacon.network(), "764824073 -> \"mainnet\" (EpochSchedule.networkName)");
      assertEquals(200L, beacon.epoch());
      assertEquals(10L, beacon.immutableFileNumber(), "216005 / 21600 floors to chunk 10");
      assertEquals(Era.CONWAY, observer.currentEra());
    }
  }

  @Test
  void beaconForPreprodMagicUsesTheByronChunkSize() {
    LedgerStateTracker tracker = trackerAtEpoch(50L);
    try (ImmutableDb db = emptyStore()) {
      appendOneBlock(db, 43_200L);
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 1L /* preprod */, () -> Era.CONWAY, Optional::empty);
      assertEquals("preprod", observer.beacon().network());
      assertEquals(2L, observer.beacon().immutableFileNumber(), "43200 / 21600 = 2 exactly");
    }
  }

  @Test
  void beaconForPreviewMagicUsesTheChunkSizeNotTheEpochLength() {
    // #12: preview is Byron-less, so its ImmutableDB chunk size (4320) differs from its epoch
    // length
    // (86400). The beacon must divide by the chunk size — 117508327 / 4320 = 27201 (a real preview
    // file number, S2's vendored trio), NOT 117508327 / 86400 = 1360.
    LedgerStateTracker tracker = trackerAtEpoch(340L);
    try (ImmutableDb db = emptyStore()) {
      appendOneBlock(db, 117_508_327L);
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 2L /* preview */, () -> Era.CONWAY, Optional::empty);
      assertEquals("preview", observer.beacon().network());
      assertEquals(
          27_201L,
          observer.beacon().immutableFileNumber(),
          "117508327 / 4320 (chunk size) = 27201");
    }
  }

  // ---- (+) epoch-boundary snapshot selection (set vs mark) -----------------------------------

  /** A pool registration with a known VRF key, so the pool appears in the distribution. */
  private static PoolRegistration poolReg(byte[] poolId, int vrfByte, int rewardAcctByte) {
    return new PoolRegistration(
        poolId,
        filled(32, vrfByte),
        new PoolParameters(
            1_000L,
            340L,
            Ratio.of(1, 50),
            Credential.keyHash(filled(28, rewardAcctByte)),
            List.of()));
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  @Test
  void stakeDistributionSelectsSetForCurrentAndMarkForCurrentPlusOne() {
    // A pool + delegator only in the live state, then ONE boundary tick: the frozen mark answers
    // currentEpoch+1, while the (still-empty, pre-existing) set answers currentEpoch itself —
    // mirrors LedgerState#poolDistributionForEpoch's own documented contract, driven end to end
    // through the observer rather than asserted against LedgerState directly.
    LedgerState ledger = new LedgerState();
    byte[] pool = filled(28, 0xEE);
    Credential delegator = Credential.keyHash(filled(28, 0x10));
    ledger.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(delegator),
            List.of(),
            List.of(poolReg(pool, 0xEF, 0x99)),
            List.of()));
    ledger.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(delegator, pool)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    ledger.applyTransaction(
        new Transaction(
            filled(32, 0xF1),
            List.of(),
            List.of(new Transaction.Output(baseAddress(0x10), Transaction.Value.ada(700L))),
            0L));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 900L);
    ledger.tickEpoch(); // 900 -> 901; live state freezes into the mark, which answers epoch 902

    LedgerStateTracker tracker = new LedgerStateTracker(ledger);
    try (ImmutableDb db = emptyStore()) {
      appendOneBlock(db, 1L);
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, 2L, () -> Era.CONWAY, Optional::empty);

      Map<String, Long> setDistribution = observer.stakeDistribution(901L); // still-empty `set`
      assertTrue(setDistribution.isEmpty(), "epoch 901 (set) has not rotated in the new stake yet");

      Map<String, Long> markDistribution = observer.stakeDistribution(902L); // frozen `mark`
      assertEquals(1, markDistribution.size());
      assertEquals(
          700L,
          markDistribution.get(HexFormat.of().formatHex(pool)),
          "epoch 902 (mark) carries the just-frozen 700 ADA delegation");
    }
  }

  // ---- (-) pre-genesis / unknown epoch --------------------------------------------------------

  @Test
  void beaconThrowsClearlyWhenNoEpochIsSeededYet() {
    LedgerStateTracker tracker = new LedgerStateTracker(new LedgerState()); // never seeded
    try (ImmutableDb db = emptyStore()) {
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L, () -> Era.CONWAY, Optional::empty);
      assertEquals(
          -1L,
          observer.currentEpoch(),
          "unseeded LedgerState reports -1 (LedgerState's own contract)");
      MithrilChainObserverException ex =
          assertThrows(MithrilChainObserverException.class, observer::beacon);
      assertTrue(
          ex.getMessage().toLowerCase().contains("epoch"), "message names the missing epoch");
    }
  }

  @Test
  void beaconThrowsClearlyWhenTheImmutableStoreHoldsNoBlocksYet() {
    LedgerStateTracker tracker = trackerAtEpoch(10L); // epoch known...
    try (ImmutableDb db = emptyStore()) { // ...but store is empty
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L, () -> Era.CONWAY, Optional::empty);
      MithrilChainObserverException ex =
          assertThrows(MithrilChainObserverException.class, observer::beacon);
      assertTrue(
          ex.getMessage().toLowerCase().contains("immutable"),
          "message names the missing immutable frontier, distinct from the epoch failure above");
    }
  }

  @Test
  void stakeDistributionThrowsClearlyForAnEpochOutsideTheSetMarkWindow() {
    LedgerStateTracker tracker = trackerAtEpoch(200L); // answers only 200 (set) and 201 (mark)
    try (ImmutableDb db = emptyStore()) {
      appendOneBlock(db, 1L);
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L, () -> Era.CONWAY, Optional::empty);
      MithrilChainObserverException ex =
          assertThrows(MithrilChainObserverException.class, () -> observer.stakeDistribution(999L));
      assertTrue(ex.getMessage().contains("999"), "message names the offending epoch");
    }
  }
}
