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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Accounting hot-path equivalence and sanity coverage: cached {@link
 * LedgerAccountingProvider#state()} snapshots (hotspot 1), the allocation-free {@code
 * CREDENTIAL_ORDER} sort and the unsorted {@link LedgerAccountingProvider.RewardDeltaConsumer}
 * emission (hotspot 2).
 */
final class LedgerAccountingHotspotTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  /**
   * The pre-optimization comparator ({@code comparing(isScript).thenComparing(hash)} with its
   * per-comparison {@code hash()} clones): the oracle the optimized {@code CREDENTIAL_ORDER} must
   * agree with exactly.
   */
  private static final Comparator<Credential> LEGACY_ORDER =
      Comparator.comparing(Credential::isScript)
          .thenComparing(Credential::hash, Arrays::compareUnsigned);

  // ---- hotspot 1: cached StateView snapshots ----------------------------------------------

  @Test
  void stateViewSnapshotsAreImmutableAcrossBoundariesAndRollback() {
    LedgerAccountingProvider provider = provider();
    LedgerAccountingProvider.Point p0 = point(140_000L, 0x70);
    provider.apply(block(0L, null, p0, 43L, 0x41));
    LedgerAccountingProvider.Point p1 = point(140_001L, 0x71);
    provider.apply(block(1L, p0, p1, 43L, 0x42));
    LedgerAccountingProvider.Point p2 = point(140_002L, 0x72);
    provider.apply(block(2L, p1, p2, 43L, 0x43));
    LedgerAccountingProvider.StateView beforeBoundary = provider.state();

    LedgerAccountingProvider.Point p3 = point(140_003L, 0x73);
    LedgerAccountingProvider.ApplyResult crossed =
        provider.apply(block(3L, p2, p3, 44L, 0x44));
    assertEquals(1, crossed.boundaries().size(), "epoch 44 opens exactly one boundary");
    LedgerAccountingProvider.StateView afterBoundary = crossed.state();

    Map<String, Long> expectedLifetime = new HashMap<>(beforeBoundary.lifetimeBlocks());
    beforeBoundary
        .blocksThisEpoch()
        .forEach((pool, count) -> expectedLifetime.merge(pool, count, Long::sum));
    assertEquals(
        expectedLifetime,
        afterBoundary.lifetimeBlocks(),
        "the boundary merges exactly the completed epoch's block counts");

    // The cached snapshots are shared, not copied: repeated reads return the same instances.
    LedgerAccountingProvider.StateView reread = provider.state();
    assertEquals(afterBoundary, reread);
    assertSame(afterBoundary.lifetimeBlocks(), reread.lifetimeBlocks());
    assertSame(afterBoundary.lifetimePoolRewards(), reread.lifetimePoolRewards());
    assertSame(afterBoundary.blocksThisEpoch(), reread.blocksThisEpoch());

    Map<String, Long> frozenBlocks = Map.copyOf(afterBoundary.lifetimeBlocks());
    Map<String, Long> frozenRewards = Map.copyOf(afterBoundary.lifetimePoolRewards());

    LedgerAccountingProvider.Point p4 = point(140_004L, 0x74);
    provider.apply(block(4L, p3, p4, 44L, 0x45));
    LedgerAccountingProvider.Point p5 = point(140_005L, 0x75);
    provider.apply(block(5L, p4, p5, 44L, 0x46));
    LedgerAccountingProvider.StateView midEpoch = provider.state();
    LedgerAccountingProvider.Frontier midFrontier = midEpoch.frontier();

    LedgerAccountingProvider.Point p6 = point(140_006L, 0x76);
    LedgerAccountingProvider.StateView afterNext =
        provider.apply(block(6L, p5, p6, 45L, 0x47)).state();

    // The earlier view never observes the later mutations.
    assertEquals(frozenBlocks, afterBoundary.lifetimeBlocks());
    assertEquals(frozenRewards, afterBoundary.lifetimePoolRewards());

    // Lifetime merges only ever add: every prior pool stays with at least its prior count.
    frozenBlocks.forEach(
        (pool, count) ->
            assertTrue(
                afterNext.lifetimeBlocks().getOrDefault(pool, -1L) >= count,
                "lifetime block counts only grow, pool " + pool));
    frozenRewards.forEach(
        (pool, amount) ->
            assertTrue(
                afterNext.lifetimePoolRewards().getOrDefault(pool, -1L) >= amount,
                "lifetime pool rewards only grow, pool " + pool));

    // Rollback restores the exact mid-epoch view, including the cached maps.
    provider.rollbackTo(midFrontier);
    assertEquals(midEpoch, provider.state());
  }

  @Test
  void stateReadsReuseCachedSnapshotsAtScale() throws Exception {
    LedgerAccountingProvider provider = provider();
    seedLifetimeMaps(provider, 5_000);
    LedgerAccountingProvider.StateView first = provider.state();
    assertEquals(5_000, first.lifetimeBlocks().size());
    assertEquals(5_000, first.lifetimePoolRewards().size());

    int reads = 1_000;
    long start = System.nanoTime();
    for (int i = 0; i < reads; i++) {
      provider.state();
    }
    long cachedNanos = System.nanoTime() - start;

    // The old per-block cost: two fresh 5k-entry copies per read (what state() did per block).
    Map<String, Long> blocks = new HashMap<>(first.lifetimeBlocks());
    Map<String, Long> rewards = new HashMap<>(first.lifetimePoolRewards());
    long controlStart = System.nanoTime();
    for (int i = 0; i < reads; i++) {
      Map.copyOf(blocks);
      Map.copyOf(rewards);
    }
    long controlNanos = System.nanoTime() - controlStart;

    System.out.println(
        "state(): "
            + reads
            + " cached reads took "
            + cachedNanos / 1_000_000
            + "ms vs "
            + controlNanos / 1_000_000
            + "ms for the old two-copy-per-read cost");
    assertTrue(
        cachedNanos < controlNanos,
        "1,000 cached state() reads ("
            + cachedNanos / 1_000_000
            + "ms) must beat the old 2,000 fresh 5k copies ("
            + controlNanos / 1_000_000
            + "ms)");
  }

  // ---- hotspot 2: sorted emission ---------------------------------------------------------

  @Test
  void credentialOrderMatchesLegacyComparator() {
    Random random = new Random(0xC10C);
    List<Credential> credentials = new ArrayList<>();
    for (int i = 0; i < 20_000; i++) {
      credentials.add(randomCredential(random));
    }
    // Hand-picked edges: script/key ties broken by hash bytes, signed-byte extremes.
    credentials.add(new Credential(false, new byte[28]));
    credentials.add(new Credential(true, new byte[28]));
    byte[] allSet = new byte[28];
    Arrays.fill(allSet, (byte) 0xFF);
    credentials.add(new Credential(false, allSet));
    credentials.add(new Credential(true, allSet));
    credentials.add(new Credential(false, allSet.clone()));

    for (int i = 0; i < 2_000; i++) {
      Credential left = credentials.get(random.nextInt(credentials.size()));
      Credential right = credentials.get(random.nextInt(credentials.size()));
      assertEquals(
          Integer.signum(LEGACY_ORDER.compare(left, right)),
          Integer.signum(LedgerAccountingProvider.CREDENTIAL_ORDER.compare(left, right)),
          "comparator disagreement on " + left + " vs " + right);
    }

    List<Credential> expected = new ArrayList<>(credentials);
    expected.sort(LEGACY_ORDER);
    List<Credential> actual = new ArrayList<>(credentials);
    actual.sort(LedgerAccountingProvider.CREDENTIAL_ORDER);
    assertEquals(expected, actual, "sorted order must match the legacy comparator exactly");
  }

  @Test
  void sortedEmissionMatchesLegacyOrderAndScales() {
    Map<Credential, Long> rewards = randomRewards(200_000, 0xD31_7A);

    long legacyStart = System.nanoTime();
    List<LedgerAccountingProvider.RewardDelta> expected =
        rewards.entrySet().stream()
            .sorted(Map.Entry.comparingByKey(LEGACY_ORDER))
            .map(
                entry ->
                    new LedgerAccountingProvider.RewardDelta(
                        new LedgerStateEventProjection.Credential(
                            entry.getKey().isScript(), entry.getKey().hash()),
                        entry.getValue()))
            .toList();
    long legacyNanos = System.nanoTime() - legacyStart;

    long start = System.nanoTime();
    List<LedgerAccountingProvider.RewardDelta> actual =
        LedgerAccountingProvider.emitRewardDeltas(rewards, null);
    long nanos = System.nanoTime() - start;

    System.out.println(
        "emitRewardDeltas: sorted 200,000 entries took "
            + nanos / 1_000_000
            + "ms vs "
            + legacyNanos / 1_000_000
            + "ms for the legacy stream-sorted path");
    assertEquals(expected, actual, "sorted emission must match the legacy order and values");
    assertTrue(
        nanos <= legacyNanos,
        "optimized sort ("
            + nanos / 1_000_000
            + "ms) must not be slower than the legacy path ("
            + legacyNanos / 1_000_000
            + "ms)");
  }

  @Test
  void unsortedConsumerEmitsSameMultiset() {
    Map<Credential, Long> rewards = randomRewards(50_000, 0xBABE);
    Map<LedgerStateEventProjection.Credential, Long> expected = new HashMap<>();
    rewards.forEach(
        (credential, amount) ->
            expected.put(
                new LedgerStateEventProjection.Credential(
                    credential.isScript(), credential.hash()),
                amount));

    Map<LedgerStateEventProjection.Credential, Long> seen = new HashMap<>();
    List<LedgerAccountingProvider.RewardDelta> delivered =
        LedgerAccountingProvider.emitRewardDeltas(
            rewards, (credential, amount) -> seen.merge(credential, amount, Long::sum));

    assertEquals(expected, seen, "the consumer must see every credential exactly once");
    assertEquals(rewards.size(), delivered.size());
    Map<LedgerStateEventProjection.Credential, Long> fromDelivered = new HashMap<>();
    delivered.forEach(delta -> fromDelivered.put(delta.credential(), delta.amount()));
    assertEquals(expected, fromDelivered, "the returned list must carry the same multiset");

    List<LedgerAccountingProvider.RewardDelta> sorted =
        LedgerAccountingProvider.emitRewardDeltas(rewards, null);
    List<LedgerAccountingProvider.RewardDelta> resorted = new ArrayList<>(delivered);
    resorted.sort(
        Comparator.comparing(
            LedgerAccountingProvider.RewardDelta::credential, this::compareNeutral));
    List<LedgerAccountingProvider.RewardDelta> expectedSorted = new ArrayList<>(sorted);
    expectedSorted.sort(
        Comparator.comparing(
            LedgerAccountingProvider.RewardDelta::credential, this::compareNeutral));
    assertEquals(expectedSorted, resorted, "sorted and unsorted paths agree as multisets");
  }

  // ---- helpers --------------------------------------------------------------------------

  private int compareNeutral(
      LedgerStateEventProjection.Credential left, LedgerStateEventProjection.Credential right) {
    int script = Boolean.compare(left.script(), right.script());
    return script != 0 ? script : Arrays.compareUnsigned(left.hash(), right.hash());
  }

  private static Credential randomCredential(Random random) {
    byte[] hash = new byte[28];
    random.nextBytes(hash);
    return new Credential(random.nextBoolean(), hash);
  }

  private static Map<Credential, Long> randomRewards(int size, long seed) {
    Random random = new Random(seed);
    Map<Credential, Long> rewards = HashMap.newHashMap(size);
    while (rewards.size() < size) {
      rewards.putIfAbsent(randomCredential(random), random.nextLong(0L, 10_000_000_000L));
    }
    // Fall back to the sequential tail only on a (practically impossible) hash collision.
    long tail = 0;
    while (rewards.size() < size) {
      byte[] hash = new byte[28];
      Arrays.fill(hash, (byte) (tail & 0xFF));
      hash[0] = (byte) (tail >>> 8);
      hash[1] = (byte) (tail >>> 16);
      hash[2] = (byte) (tail >>> 24);
      rewards.putIfAbsent(new Credential((tail & 1) == 1, hash), tail);
      tail++;
    }
    return rewards;
  }

  private static void seedLifetimeMaps(LedgerAccountingProvider provider, int pools)
      throws Exception {
    Field blocksField = LedgerAccountingProvider.class.getDeclaredField("lifetimeBlocks");
    blocksField.setAccessible(true);
    @SuppressWarnings("unchecked")
    Map<String, Long> blocks = (Map<String, Long>) blocksField.get(provider);
    Field rewardsField = LedgerAccountingProvider.class.getDeclaredField("lifetimePoolRewards");
    rewardsField.setAccessible(true);
    @SuppressWarnings("unchecked")
    Map<String, Long> rewards = (Map<String, Long>) rewardsField.get(provider);
    for (int i = 0; i < pools; i++) {
      String hex = String.format("%056x", i);
      blocks.put(hex, (long) i + 1);
      rewards.put(hex, (long) i * 2 + 1);
    }
  }

  private static LedgerAccountingProvider provider() {
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        identity(),
        "BABBAGE",
        configuration(),
        seededLedgerCheckpoint(),
        bootstrapProtocol(),
        true,
        LedgerAccountingProvider.Frontier.origin(),
        List.of(),
        0L);
  }

  private static LedgerAccountingProvider.Configuration configuration() {
    return new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 0L, 0L, 8);
  }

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

  private static byte[] seededLedgerCheckpoint() {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 42L);
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    ledger.seedPoolVrf(
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(bytes(28, 0x7A), bytes(32, 0x7B), 0L, 1L, 0L)),
            0L));
    return LedgerStateCheckpointCodec.encode(ledger.snapshot());
  }

  private static byte[] bootstrapProtocol() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 6) {
        writer.writeUInt(500_000_000L);
      } else if (i == 9 || i == 10 || i == 11 || i == 30) {
        writer.writeTag(30).writeArrayHeader(2).writeUInt(i == 10 ? 3 : 0).writeUInt(1000);
      } else if (i == 12) {
        writer.writeArrayHeader(2).writeUInt(9).writeUInt(0);
      } else if (i == 15) {
        writer.writeMapHeader(0);
      } else if (i == 16) {
        writer.writeArrayHeader(2);
        writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(10);
        writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(10);
      } else if (i == 17 || i == 18) {
        writer.writeArrayHeader(2).writeUInt(1).writeUInt(1);
      } else if (i == 22) {
        writer.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 23) {
        writer.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        writer.writeUInt(i);
      }
    }
    return writer.toByteArray();
  }

  private static byte[] bytes(int count, int value) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
