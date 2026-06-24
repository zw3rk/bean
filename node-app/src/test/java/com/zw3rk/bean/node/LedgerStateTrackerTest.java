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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Plan 1b ({@code lode/plan/block-producer-readiness.md}): the {@link LedgerStateTracker} folds
 * each valid transaction body's stake-side certificates into the live {@code LedgerState}.
 * Exercises the per-transaction fold ({@code applyTxBody}); the block decode + valid-only +
 * idempotency guards in {@code applyBlock} are thin wrappers over the already-tested {@code
 * BlockView}/{@code ConwayBlockBody} decoders (cf. {@code GovernanceTrackerTest}).
 */
final class LedgerStateTrackerTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** transaction_body { 0: inputs, 4: certificates [ (2, [0, staker], poolId) ] }. */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2) // stake_delegation
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker) // stake_credential = [0, key-hash]
        .writeBytes(poolId)
        .toByteArray();
  }

  /** A body with no certificates (just inputs). */
  private static byte[] plainBody() {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(0).toByteArray();
  }

  /** A CIP-19 base address (testnet): header 0x00 ‖ 28 payment ‖ 28 stake. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /** transaction_body { 0: inputs, 1: [ {0: addr, 1: coin} ], 2: fee } — one ada-only output. */
  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs (empty)
        .writeUInt(1)
        .writeArrayHeader(1) // outputs
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L) // fee
        .toByteArray();
  }

  @Test
  void foldsPoolDelegationFromTransactions() {
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] poolId = filled(28, 0xAA);
    t.applyTxBody(delegationBody(staker, poolId));
    assertEquals(
        Optional.of(HexFormat.of().formatHex(poolId)),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)));
  }

  @Test
  void tracksUtxoStakeFromOutputs() {
    LedgerStateTracker t = new LedgerStateTracker();
    t.applyTxBody(bodyWithOutput(baseAddress(0x55), 100L));
    assertEquals(100L, t.ledgerState().utxoStakeOf(Credential.keyHash(filled(28, 0x55))));
  }

  @Test
  void ignoresTransactionsWithoutCertificates() {
    LedgerStateTracker t = new LedgerStateTracker();
    t.applyTxBody(plainBody());
    assertEquals(0, t.ledgerState().delegationCount());
  }

  @Test
  void malformedBodyIsSkippedNotThrown() {
    // A body that is not a valid tx-body map must be skipped (never propagate out and stall the
    // follow loop), and must not accumulate anything.
    LedgerStateTracker t = new LedgerStateTracker();
    t.applyTxBody(new byte[] {0x01}); // a bare uint, not a map → fromTxBody throws → caught
    assertEquals(0, t.ledgerState().delegationCount());
  }

  @Test
  void poolDistributionEmptyWhenUnseeded() {
    assertTrue(new LedgerStateTracker().poolDistributionForEpoch(300L).isEmpty());
  }

  @Test
  void advancesEpochAtBoundaries() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    LedgerStateTracker t = new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
    t.advanceEpochTo(2 * 86_400L); // preview: 86400-slot epochs from genesis → epoch 2
    assertEquals(2L, t.ledgerState().currentEpoch());
  }

  @Test
  void appliesRewardUpdateAtBoundaryWithRewardConstants() {
    // With the reward constants set, advanceEpochTo computes + applies the epoch reward update at
    // the boundary (the compute-then-tick path), not just a bare rotation.
    byte[] poolA = filled(28, 0xAA);
    String poolAHex = HexFormat.of().formatHex(poolA);
    Credential delegator = Credential.keyHash(filled(28, 0x11));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    StakeSnapshot go =
        new StakeSnapshot(Map.of(delegator, 1_000_000_000_000L), Map.of(delegator, poolA));
    LedgerState ls = new LedgerState();
    ls.seedSnapshots(empty, empty, go, 0L);
    ls.seedPots(new Pots(0L, 10_000_000_000_000L, 1_000_000L));
    ls.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500));
    ls.seedPoolParams(
        Map.of(
            poolAHex,
            new PoolParameters(
                0L,
                340_000_000L,
                Ratio.of(0, 1),
                Credential.keyHash(filled(28, 0x99)),
                List.of())));
    ls.seedBlocksPrevEpoch(Map.of(poolAHex, 10L));

    LedgerStateTracker t =
        new LedgerStateTracker(
            ls, EpochSchedule.forNetwork("preview"), 20L, 86_400L, 45_000_000_000_000_000L);
    t.advanceEpochTo(86_400L); // cross into epoch 1

    assertEquals(1L, ls.currentEpoch());
    assertEquals(0L, ls.pots().orElseThrow().fees()); // fees consumed by the applied reward update
  }

  @Test
  void doesNotTickBeforeSnapshotsSeeded() {
    // A schedule is present but the snapshots are unseeded (currentEpoch -1): advancing must be a
    // safe no-op, never throwing tickEpoch's "not seeded" error on the follow path.
    LedgerStateTracker t =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    t.advanceEpochTo(5 * 86_400L);
    assertEquals(-1L, t.ledgerState().currentEpoch());
  }

  @Test
  void settledFrontierAdvancesToNextEpochOnceTheMarkIsStabilityWindowDeep() {
    // #149 data-flow frontier (pure). Preview epoch = 86400 slots ⇒ the 3k/f window = 25920.
    long epoch = 1337, first = 5_000_000L, len = 86_400L;
    // Unseeded ⇒ nothing settled (the consumer then skips leadership).
    assertEquals(Long.MIN_VALUE, LedgerStateTracker.settledEpoch(-1, first + 50_000, first, len));
    // No fold position / before the epoch start ⇒ only the always-deep `set` (== current).
    assertEquals(epoch, LedgerStateTracker.settledEpoch(epoch, first - 1, first, len));
    assertEquals(epoch, LedgerStateTracker.settledEpoch(epoch, first, first, len)); // depth 0
    // Just below the window ⇒ still `current` (the `mark` for current+1 is not yet immutable).
    assertEquals(epoch, LedgerStateTracker.settledEpoch(epoch, first + 25_919, first, len));
    // At/past the window ⇒ advance to current+1 (the `mark` is now beyond the rollback horizon).
    assertEquals(epoch + 1, LedgerStateTracker.settledEpoch(epoch, first + 25_920, first, len));
    // Deep into the epoch (the live tip) ⇒ current+1 ⇒ epoch-boundary headers ARE
    // leadership-checked.
    assertEquals(epoch + 1, LedgerStateTracker.settledEpoch(epoch, first + 86_399, first, len));
    // No epoch length ⇒ degrade to `current` (only the `set` is assertable).
    assertEquals(epoch, LedgerStateTracker.settledEpoch(epoch, first + 50_000, first, 0));
  }
}
