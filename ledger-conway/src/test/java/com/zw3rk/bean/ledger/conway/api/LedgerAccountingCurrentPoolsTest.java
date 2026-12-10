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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Per-pool accounting without the {@link LedgerState#snapshot()} bulk copy: {@link
 * LedgerAccountingProvider#currentPool} and {@link LedgerAccountingProvider#currentPools} read the
 * live {@link LedgerState} in place, agree with each other exactly, and refuse once halted.
 */
final class LedgerAccountingCurrentPoolsTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final HexFormat HEX = HexFormat.of();

  // Pool ids: registered with owners (A), registered without owners (B), retiring (C), retired
  // (D, reaped: no params anywhere), frozen-only legacy fallback (E), never registered (X).
  private static final byte[] POOL_A = bytes(28, 0xA1);
  private static final byte[] POOL_B = bytes(28, 0xB2);
  private static final byte[] POOL_C = bytes(28, 0xC3);
  private static final byte[] POOL_D = bytes(28, 0xD4);
  private static final byte[] POOL_E = bytes(28, 0xE5);
  private static final byte[] POOL_X = bytes(28, 0xFF);

  private static final Credential OWNER = Credential.keyHash(hashBytes(0x01));
  private static final Credential MEMBER_A2 = Credential.keyHash(hashBytes(0x02));
  private static final Credential MEMBER_A3 = Credential.keyHash(hashBytes(0x03));
  private static final Credential MEMBER_B = Credential.keyHash(hashBytes(0x04));
  private static final Credential MEMBER_C = Credential.keyHash(hashBytes(0x05));
  private static final Credential DANGLING = Credential.keyHash(hashBytes(0x06));
  private static final Credential MEMBER_E = Credential.keyHash(hashBytes(0x07));

  @Test
  void currentPoolMatchesCurrentPoolsForRegisteredRetiringRetiredAndAbsent() {
    LedgerAccountingProvider provider = poolProvider(smallCheckpoint(), smallUtxo());

    // Every pool with params answers identically through both paths, field for field.
    Map<String, LedgerAccountingProvider.CurrentPoolView> batch = provider.currentPools();
    assertEquals(
        Set.of(hex(POOL_A), hex(POOL_B), hex(POOL_C), hex(POOL_E)),
        batch.keySet(),
        "batch covers exactly the pools with params: retiring still registered, retired dropped");
    for (byte[] poolId : List.of(POOL_A, POOL_B, POOL_C, POOL_E)) {
      assertSingleEqualsBatch(provider, poolId, batch);
    }

    // Absolute spot checks pin the semantics, not just self-consistency.
    LedgerAccountingProvider.CurrentPoolView a = batch.get(hex(POOL_A));
    Assertions.assertNotNull(a);
    long ownerStake = 1_000_000L + 10_000L;
    long a2Stake = 2_000_000L + 20_000L;
    long a3Stake = 3_000_000L + 30_000L;
    assertEquals(ownerStake + a2Stake + a3Stake, a.delegatedStake());
    assertEquals(ownerStake, a.ownerDelegatedStake(), "only the owner's stake counts as owner stake");
    assertEquals(OptionalLong.of(111L + 222L), a.setSnapshotStake());
    assertEquals(OptionalLong.of(8L), a.optimalPoolCount());

    LedgerAccountingProvider.CurrentPoolView b = batch.get(hex(POOL_B));
    Assertions.assertNotNull(b);
    assertEquals(4_000_000L + 40_000L, b.delegatedStake());
    assertEquals(0L, b.ownerDelegatedStake(), "a pool without owners has no owner stake");
    assertEquals(OptionalLong.of(333L), b.setSnapshotStake());

    // Retiring is still registered; retired and absent answer empty on both paths.
    assertTrue(provider.currentPool(POOL_C).isPresent(), "a retiring pool is still registered");
    assertEquals(OptionalLong.of(0L), provider.currentPool(POOL_C).orElseThrow().setSnapshotStake());
    assertEquals(Optional.empty(), provider.currentPool(POOL_D));
    assertEquals(Optional.empty(), provider.currentPool(POOL_X));

    // The batch map is immutable.
    assertThrows(
        UnsupportedOperationException.class,
        () -> batch.put(hex(POOL_X), a),
        "currentPools() must be immutable");

    // Argument validation is unchanged.
    assertThrows(NullPointerException.class, () -> provider.currentPool(null));
    assertThrows(IllegalArgumentException.class, () -> provider.currentPool(new byte[27]));
  }

  @Test
  void currentPoolMatchesCurrentPoolsAcrossBlocksEpochBoundaryAndRollback() {
    LedgerAccountingProvider provider = poolProvider(smallCheckpoint(), smallUtxo());
    assertSingleEqualsBatch(provider, POOL_A, provider.currentPools());

    LedgerAccountingProvider.Point p0 = point(140_000L, 0x70);
    provider.apply(block(0L, null, p0, 43L, 0xA1));
    LedgerAccountingProvider.Point p1 = point(140_001L, 0x71);
    provider.apply(block(1L, p0, p1, 43L, 0xA1));
    assertSingleEqualsBatch(provider, POOL_A, provider.currentPools());
    assertSingleEqualsBatch(provider, POOL_C, provider.currentPools());
    // Baseline for the rollback: the first epoch-43 block already crossed the 42→43 boundary
    // (rotating the stake snapshots), so capture it here, not at origin.
    Map<String, LedgerAccountingProvider.CurrentPoolView> before = provider.currentPools();
    LedgerAccountingProvider.Frontier preBoundary = provider.state().frontier();

    LedgerAccountingProvider.Point p2 = point(140_002L, 0x72);
    LedgerAccountingProvider.ApplyResult crossed = provider.apply(block(2L, p1, p2, 44L, 0xA1));
    assertEquals(1, crossed.boundaries().size(), "epoch 44 opens exactly one boundary");
    Map<String, LedgerAccountingProvider.CurrentPoolView> afterBoundary = provider.currentPools();
    for (byte[] poolId : List.of(POOL_A, POOL_B, POOL_E)) {
      assertSingleEqualsBatch(provider, poolId, afterBoundary);
    }

    // The boundary reaps the retiring pool on both paths.
    assertEquals(Optional.empty(), provider.currentPool(POOL_C), "POOLREAP drops the retiring pool");
    assertTrue(
        !afterBoundary.containsKey(hex(POOL_C)), "the batch drops the reaped pool too");

    // A rollback restores the pre-boundary agreement and values exactly.
    provider.rollbackTo(preBoundary);
    Map<String, LedgerAccountingProvider.CurrentPoolView> rolledBack = provider.currentPools();
    // CurrentPoolView carries a byte[] field, so record equality is reference equality:
    // compare key sets and every field instead.
    assertBatchEquals(before, rolledBack, "rollback restores the pre-boundary batch exactly");
    assertSingleEqualsBatch(provider, POOL_A, rolledBack);
    assertSingleEqualsBatch(provider, POOL_C, rolledBack);
    assertTrue(provider.currentPool(POOL_C).isPresent(), "rollback un-reaps the retiring pool");
  }

  @Test
  void haltedProviderRefusesCurrentPoolAndCurrentPools() {
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "CONWAY",
            new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, 432_000L, 8),
            LedgerAccountingProviderTest.rewardLedgerCheckpoint(),
            LedgerAccountingProviderTest.bootstrapProtocol(),
            true,
            LedgerAccountingProvider.Frontier.origin(),
            List.of(),
            0L);
    LedgerAccountingProvider.Point p0 = point(10_000L, 0x35);
    provider.applySettled(block(0L, null, p0, 42L, 0x7A, List.of()), List.of(), null);

    LedgerAccountingProvider.Block bad =
        block(
            1L, p0, point(10_001L, 0x36), 42L, 0x7A,
            List.of(donationTx(Long.MAX_VALUE), donationTx(1L)));
    assertThrows(RuntimeException.class, () -> provider.applySettled(bad, List.of(), null));
    assertTrue(provider.isHalted(), "the failed settled fold latches the halt");

    assertThrows(
        IllegalStateException.class,
        () -> provider.currentPool(POOL_A),
        "currentPool on a halted provider refuses");
    assertThrows(
        IllegalStateException.class,
        provider::currentPools,
        "currentPools on a halted provider refuses");
  }

  @Test
  void unseededSnapshotsYieldEmptySetStakeOnBothPaths() {
    LedgerState ledger = new LedgerState();
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    String poolHex = hex(POOL_A);
    ledger.seedCurrentPoolParams(
        Map.of(poolHex, new PoolParameters(0L, 340_000_000L, Ratio.ZERO, OWNER, List.of())));
    ledger.seedPoolParams(
        Map.of(poolHex, new PoolParameters(0L, 340_000_000L, Ratio.ZERO, OWNER, List.of())));
    // No seedSnapshots call: the set snapshot is absent, not merely empty.
    LedgerAccountingProvider provider =
        poolProvider(LedgerStateCheckpointCodec.encode(ledger.snapshot()), List.of());

    Optional<LedgerAccountingProvider.CurrentPoolView> single = provider.currentPool(POOL_A);
    assertTrue(single.isPresent());
    assertEquals(OptionalLong.empty(), single.orElseThrow().setSnapshotStake());
    Map<String, LedgerAccountingProvider.CurrentPoolView> batch = provider.currentPools();
    assertSingleEqualsBatch(provider, POOL_A, batch);
    assertEquals(
        OptionalLong.empty(),
        batch.get(poolHex).setSnapshotStake(),
        "batch set stake is empty without snapshots");
  }

  @Test
  void currentPoolPerformsNoSnapshotCopy() {
    int pools = 8;
    int delegators = 200_000;
    LedgerAccountingProvider provider = scaleProvider(pools, delegators);
    byte[] poolId = poolBytes(0);
    for (int i = 0; i < 20; i++) {
      provider.currentPool(poolId);
    }

    long allocated = allocatedBytes(() -> provider.currentPool(poolId));
    System.out.println("currentPool over " + delegators + " delegations allocated " + allocated);
    assertTrue(
        allocated < 4_000_000L,
        "one currentPool call allocated "
            + allocated
            + " bytes: a single LedgerState.snapshot() copy of "
            + delegators
            + " delegations alone needs tens of megabytes");
  }

  @Test
  void currentPoolsScalesWithoutPerPoolCopies() {
    int pools = 50;
    int delegators = 200_000;
    LedgerAccountingProvider provider = scaleProvider(pools, delegators);

    long allocated = allocatedBytes(provider::currentPools);
    Map<String, LedgerAccountingProvider.CurrentPoolView> batch = provider.currentPools();
    System.out.println(
        "currentPools over " + pools + " pools x " + delegators + " allocated " + allocated);
    assertEquals(pools, batch.size());
    for (int p = 0; p < pools; p++) {
      assertSingleEqualsBatch(provider, poolBytes(p), batch);
    }
    assertTrue(
        allocated < 128_000_000L,
        "currentPools allocated "
            + allocated
            + " bytes: one snapshot() copy per pool would need gigabytes here");
  }

  // ---- equivalence helper ---------------------------------------------------------------

  private static void assertSingleEqualsBatch(
      LedgerAccountingProvider provider,
      byte[] poolId,
      Map<String, LedgerAccountingProvider.CurrentPoolView> batch) {
    String poolHex = hex(poolId);
    Optional<LedgerAccountingProvider.CurrentPoolView> single = provider.currentPool(poolId);
    assertTrue(single.isPresent(), "currentPool(" + poolHex + ") must be present");
    LedgerAccountingProvider.CurrentPoolView fromBatch = batch.get(poolHex);
    Assertions.assertNotNull(fromBatch, "currentPools() must contain " + poolHex);
    LedgerAccountingProvider.CurrentPoolView fromSingle = single.orElseThrow();
    assertArrayEquals(fromSingle.poolId(), fromBatch.poolId());
    assertEquals(fromSingle.delegatedStake(), fromBatch.delegatedStake(), "delegated " + poolHex);
    assertEquals(
        fromSingle.ownerDelegatedStake(), fromBatch.ownerDelegatedStake(), "owner " + poolHex);
    assertEquals(fromSingle.setSnapshotStake(), fromBatch.setSnapshotStake(), "set " + poolHex);
    assertEquals(
        fromSingle.optimalPoolCount(), fromBatch.optimalPoolCount(), "optimal " + poolHex);
  }

  private static void assertBatchEquals(
      Map<String, LedgerAccountingProvider.CurrentPoolView> expected,
      Map<String, LedgerAccountingProvider.CurrentPoolView> actual,
      String message) {
    assertEquals(expected.keySet(), actual.keySet(), message + ": pool sets differ");
    for (String poolHex : expected.keySet()) {
      LedgerAccountingProvider.CurrentPoolView want = expected.get(poolHex);
      LedgerAccountingProvider.CurrentPoolView got = actual.get(poolHex);
      assertArrayEquals(want.poolId(), got.poolId(), message + ": poolId " + poolHex);
      assertEquals(want.delegatedStake(), got.delegatedStake(), message + ": delegated " + poolHex);
      assertEquals(
          want.ownerDelegatedStake(), got.ownerDelegatedStake(), message + ": owner " + poolHex);
      assertEquals(want.setSnapshotStake(), got.setSnapshotStake(), message + ": set " + poolHex);
      assertEquals(
          want.optimalPoolCount(), got.optimalPoolCount(), message + ": optimal " + poolHex);
    }
  }

  // ---- fixtures --------------------------------------------------------------------------

  private static LedgerAccountingProvider poolProvider(
      byte[] checkpoint, List<LedgerAccountingProvider.UtxoSeed> liveUtxo) {
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        identity(),
        "CONWAY",
        new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, 432_000L, 8),
        checkpoint,
        LedgerAccountingProviderTest.bootstrapProtocol(),
        true,
        LedgerAccountingProvider.Frontier.origin(),
        liveUtxo,
        0L);
  }

  /** Small fixture: six pool states, seven delegators, seeded set/mark snapshots. */
  private static byte[] smallCheckpoint() {
    String hexA = hex(POOL_A);
    String hexB = hex(POOL_B);
    String hexC = hex(POOL_C);
    String hexE = hex(POOL_E);
    PoolParameters paramsA =
        new PoolParameters(500_000_000L, 340_000_000L, Ratio.ZERO, OWNER, List.of(OWNER));
    PoolParameters paramsB =
        new PoolParameters(500_000_000L, 340_000_000L, Ratio.ZERO, MEMBER_B, List.of());
    PoolParameters paramsC =
        new PoolParameters(500_000_000L, 340_000_000L, Ratio.ZERO, MEMBER_C, List.of());
    PoolParameters paramsE =
        new PoolParameters(500_000_000L, 340_000_000L, Ratio.ZERO, MEMBER_E, List.of());

    Map<Credential, byte[]> delegations = new HashMap<>();
    delegations.put(OWNER, POOL_A);
    delegations.put(MEMBER_A2, POOL_A);
    delegations.put(MEMBER_A3, POOL_A);
    delegations.put(MEMBER_B, POOL_B);
    delegations.put(MEMBER_C, POOL_C);
    delegations.put(DANGLING, POOL_D);
    delegations.put(MEMBER_E, POOL_E);

    Map<Credential, Long> setStake =
        Map.of(OWNER, 111L, MEMBER_A2, 222L, MEMBER_B, 333L);
    Map<Credential, byte[]> setDelegations =
        Map.of(OWNER, POOL_A, MEMBER_A2, POOL_A, MEMBER_B, POOL_B);
    Map<Credential, Long> markStake = Map.of(OWNER, 1_111L, MEMBER_A2, 2_222L);
    Map<Credential, byte[]> markDelegations = Map.of(OWNER, POOL_A, MEMBER_A2, POOL_A);

    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(
        new StakeSnapshot(markStake, markDelegations),
        new StakeSnapshot(setStake, setDelegations),
        new StakeSnapshot(Map.of(), Map.of()),
        42L);
    ledger.seedPots(new Pots(0L, 10_000_000_000_000L, 1_000_000L));
    ledger.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500L));
    ledger.seedPoolVrf(
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(POOL_A, bytes(32, 0xAA), 1L, 1L, 1L),
                new PoolDistribution.PoolStake(POOL_B, bytes(32, 0xBB), 1L, 1L, 1L),
                new PoolDistribution.PoolStake(POOL_C, bytes(32, 0xCC), 1L, 1L, 1L),
                new PoolDistribution.PoolStake(POOL_E, bytes(32, 0xEE), 1L, 1L, 1L)),
            1L));
    ledger.seedPoolParams(
        Map.of(hexA, paramsA, hexB, paramsB, hexC, paramsC, hexE, paramsE));
    // A, B and C are current; E survives only in the frozen params (older snapshot seed).
    ledger.seedCurrentPoolParams(Map.of(hexA, paramsA, hexB, paramsB, hexC, paramsC));
    // Retiring at 44: the epoch-43 blocks enter 43 (no reap), the epoch-44 block reaps.
    ledger.seedPendingRetirements(Map.of(hexC, 44L));
    ledger.seedDelegations(delegations);
    ledger.seedRewards(
        Map.of(
            OWNER, 10_000L,
            MEMBER_A2, 20_000L,
            MEMBER_A3, 30_000L,
            MEMBER_B, 40_000L,
            MEMBER_C, 50_000L,
            MEMBER_E, 60_000L));
    return LedgerStateCheckpointCodec.encode(ledger.snapshot());
  }

  private static List<LedgerAccountingProvider.UtxoSeed> smallUtxo() {
    List<LedgerAccountingProvider.UtxoSeed> out = new ArrayList<>();
    out.add(utxoSeed(0x10, OWNER, 1_000_000L));
    out.add(utxoSeed(0x11, MEMBER_A2, 2_000_000L));
    out.add(utxoSeed(0x12, MEMBER_A3, 3_000_000L));
    out.add(utxoSeed(0x13, MEMBER_B, 4_000_000L));
    out.add(utxoSeed(0x14, MEMBER_C, 5_000_000L));
    out.add(utxoSeed(0x15, MEMBER_E, 6_000_000L));
    return out;
  }

  private static LedgerAccountingProvider.UtxoSeed utxoSeed(
      int txByte, Credential credential, long coin) {
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    System.arraycopy(credential.hash(), 0, address, 29, 28);
    return new LedgerAccountingProvider.UtxoSeed(
        new LedgerDryRun.InputRef(bytes(32, txByte), 0L),
        new LedgerTransactionProjection.Output(
            address, new LedgerTransactionProjection.Value(coin, List.of())));
  }

  /** Scale fixture: many pools and delegations for the no-copy allocation bounds. */
  private static LedgerAccountingProvider scaleProvider(int pools, int delegators) {
    Map<String, PoolParameters> current = new HashMap<>();
    Map<String, PoolParameters> frozen = new HashMap<>();
    List<byte[]> poolIds = new ArrayList<>(pools);
    for (int p = 0; p < pools; p++) {
      byte[] poolId = poolBytes(p);
      poolIds.add(poolId);
      PoolParameters params =
          new PoolParameters(0L, 340_000_000L, Ratio.ZERO, OWNER, List.of());
      current.put(hex(poolId), params);
      frozen.put(hex(poolId), params);
    }
    Map<Credential, byte[]> delegations = HashMap.newHashMap(delegators);
    Map<Credential, Long> rewards = HashMap.newHashMap(delegators);
    for (int i = 0; i < delegators; i++) {
      Credential credential = Credential.keyHash(distinctHash(i));
      delegations.put(credential, poolIds.get(i % pools));
      rewards.put(credential, (long) i);
    }
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 42L);
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    ledger.seedPoolParams(frozen);
    ledger.seedCurrentPoolParams(current);
    ledger.seedDelegations(delegations);
    ledger.seedRewards(rewards);
    return poolProvider(LedgerStateCheckpointCodec.encode(ledger.snapshot()), List.of());
  }

  private static long allocatedBytes(Runnable measured) {
    Assertions.assertInstanceOf(
        com.sun.management.ThreadMXBean.class,
        ManagementFactory.getThreadMXBean(),
        "allocation accounting needs the HotSpot thread MXBean");
    com.sun.management.ThreadMXBean mx =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    if (!mx.isThreadAllocatedMemorySupported()) {
      Assertions.fail("thread allocated memory is not supported on this JVM");
    }
    try {
      if (!mx.isThreadAllocatedMemoryEnabled()) {
        mx.setThreadAllocatedMemoryEnabled(true);
      }
    } catch (SecurityException denied) {
      Assertions.fail("cannot enable thread allocation accounting: " + denied);
    }
    long before = mx.getThreadAllocatedBytes(Thread.currentThread().getId());
    measured.run();
    return mx.getThreadAllocatedBytes(Thread.currentThread().getId()) - before;
  }

  // ---- small helpers ------------------------------------------------------------------------

  private static LedgerAccountingProvider.ChainIdentity identity() {
    return new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11));
  }

  private static LedgerAccountingProvider.Point point(long slot, int hashByte) {
    return new LedgerAccountingProvider.Point(slot, bytes(32, hashByte));
  }

  private static LedgerAccountingProvider.Block block(
      long blockNo,
      LedgerAccountingProvider.Point parent,
      LedgerAccountingProvider.Point point,
      long epoch,
      int issuerByte) {
    return new LedgerAccountingProvider.Block(
        identity(),
        blockNo,
        parent == null ? Optional.empty() : Optional.of(parent),
        point,
        epoch,
        9,
        0,
        bytes(28, issuerByte),
        List.of());
  }

  private static LedgerAccountingProvider.Block block(
      long blockNo,
      LedgerAccountingProvider.Point parent,
      LedgerAccountingProvider.Point point,
      long epoch,
      int issuerByte,
      List<byte[]> standaloneTransactions) {
    return new LedgerAccountingProvider.Block(
        identity(),
        blockNo,
        parent == null ? Optional.empty() : Optional.of(parent),
        point,
        epoch,
        9,
        0,
        bytes(28, issuerByte),
        standaloneTransactions.stream().map(LedgerAccountingCurrentPoolsTest::toBody).toList());
  }

  private static LedgerAccountingProvider.BlockTransaction toBody(byte[] standalone) {
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(standalone);
    return new LedgerAccountingProvider.BodyTransaction(
        decoded.rawBody(), decoded.valid(), LedgerStateEventProjection.BodyFormat.CONWAY);
  }

  private static byte[] donationTx(long donation) {
    CborWriter body = new CborWriter().writeMapHeader(4);
    body.writeUInt(0).writeArrayHeader(0);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(0);
    body.writeUInt(22).writeUInt(donation);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static String hex(byte[] poolId) {
    return HEX.formatHex(poolId);
  }

  private static byte[] bytes(int count, int value) {
    byte[] out = new byte[count];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static byte[] poolBytes(int index) {
    byte[] out = new byte[28];
    out[0] = (byte) 0xA0;
    out[1] = (byte) ((index >>> 24) & 0xFF);
    out[2] = (byte) ((index >>> 16) & 0xFF);
    out[3] = (byte) ((index >>> 8) & 0xFF);
    out[4] = (byte) (index & 0xFF);
    out[5] = (byte) 0x5A;
    return out;
  }

  private static byte[] hashBytes(int value) {
    byte[] out = new byte[28];
    Arrays.fill(out, (byte) 0x33);
    out[0] = (byte) value;
    return out;
  }

  private static byte[] distinctHash(int index) {
    byte[] out = new byte[28];
    out[0] = (byte) (index & 0xFF);
    out[1] = (byte) ((index >>> 8) & 0xFF);
    out[2] = (byte) ((index >>> 16) & 0xFF);
    out[3] = (byte) ((index >>> 24) & 0xFF);
    Arrays.fill(out, 4, 28, (byte) 0x77);
    return out;
  }
}
