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
package com.zw3rk.bean.index.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W2c — round-trip tests for the settled ledger-accounting checkpoint STORE ({@link
 * AccountingCheckpointStore}), the persistent-backend restart optimisation (plan {@code
 * from-genesis-accounting-and-checkpoint.md} §W2c). W2a already pins the CBOR codec; this pins the
 * <em>store</em>: the σ / rewards / pots survive a write → read → restore through the on-disk file
 * + its sidecar manifest, and a missing / corrupt / tip-mismatched checkpoint is handled cleanly.
 */
final class AccountingCheckpointStoreTest {

  private static final HexFormat HEX = HexFormat.of();

  @TempDir Path dir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HEX.formatHex(b);
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static Credential script(int b) {
    return Credential.scriptHash(filled(28, b));
  }

  /** A non-trivial ledger-accounting state built purely via the public {@code seedX} seam. */
  private static LedgerState buildRich() {
    Credential c1 = key(0x11);
    Credential c2 = script(0x22);
    Credential c3 = key(0x33);
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xBB);
    byte[] vrfA = filled(32, 0xA0);
    byte[] vrfB = filled(32, 0xB0);

    LedgerState s = new LedgerState();
    StakeSnapshot go =
        new StakeSnapshot(
            new HashMap<>(Map.of(c1, 100L, c2, 200L)), new HashMap<>(Map.of(c1, poolA, c2, poolB)));
    StakeSnapshot set =
        new StakeSnapshot(
            new HashMap<>(Map.of(c1, 150L, c2, 250L, c3, 50L)),
            new HashMap<>(Map.of(c1, poolA, c2, poolB, c3, poolA)));
    StakeSnapshot mark =
        new StakeSnapshot(new HashMap<>(Map.of(c1, 160L)), new HashMap<>(Map.of(c1, poolA)));
    s.seedSnapshots(mark, set, go, 42);
    s.seedPoolVrfKeys(new HashMap<>(Map.of(hex(poolA), vrfA, hex(poolB), vrfB)));
    s.seedRewards(new HashMap<>(Map.of(c1, 7L, c3, 9L)));
    s.seedPots(new Pots(1_000L, 45_000_000_000_000_000L, 5L));
    s.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500L, Ratio.of(1, 4)));
    PoolParameters ppA =
        new PoolParameters(
                1_000L,
                340L,
                Ratio.of(1, 50),
                key(0x99),
                List.of(key(0x77), script(0x78)),
                List.of(new Relay.Host("a.example", 3001), new Relay.Srv("b.example")))
            .withRawWire(Optional.of(filled(4, 0x01)), Optional.of(filled(6, 0x02)));
    s.seedPoolParams(new HashMap<>(Map.of(hex(poolA), ppA)));
    s.seedDelegations(new HashMap<>(Map.of(c1, poolA, c2, poolB, c3, poolA)));
    s.recordBlock(hex(poolA));
    s.recordBlock(hex(poolB));
    s.seedBlocksPrevEpoch(new HashMap<>(Map.of(hex(poolA), 10L)));
    return s;
  }

  private static Map<String, Long> byPool(PoolDistribution pd) {
    Map<String, Long> out = new HashMap<>();
    for (PoolDistribution.PoolStake p : pd.pools()) {
      out.put(HEX.formatHex(p.poolId()), p.totalStake());
    }
    return out;
  }

  private static IndexPoint tip() {
    return new IndexPoint(7_777L, filled(32, 0x5c));
  }

  @Test
  void writeReadRestoreReproducesTheQuerySurface() throws Exception {
    LedgerState orig = buildRich();
    AccountingCheckpointStore.write(dir, tip(), orig.snapshot());

    Optional<AccountingCheckpointStore.Loaded> loaded = AccountingCheckpointStore.read(dir);
    assertTrue(loaded.isPresent(), "a written checkpoint reads back");
    assertEquals(tip(), loaded.get().tip(), "the settled tip round-trips");

    LedgerState restored = new LedgerState();
    restored.restore(loaded.get().snapshot());

    assertEquals(42L, restored.currentEpoch(), "operating epoch");
    assertEquals(
        byPool(orig.poolDistributionForEpoch(42).orElseThrow()),
        byPool(restored.poolDistributionForEpoch(42).orElseThrow()),
        "set-snapshot σ (epoch 42)");
    assertEquals(
        byPool(orig.poolDistributionForEpoch(43).orElseThrow()),
        byPool(restored.poolDistributionForEpoch(43).orElseThrow()),
        "mark-snapshot σ (epoch 43)");
    assertEquals(orig.pots(), restored.pots(), "pots");
    assertEquals(orig.rewardBalanceOf(key(0x11)), restored.rewardBalanceOf(key(0x11)), "reward c1");
    assertEquals(orig.delegatedPool(key(0x11)), restored.delegatedPool(key(0x11)), "c1 delegation");
    assertTrue(restored.isPoolRegistered(hex(filled(28, 0xAA))), "poolA registered");
  }

  @Test
  void v2CompleteCheckpointRoundTripsTheStakeAndAccumulators() throws Exception {
    // Task #73: the FULL from-genesis state — the σ/pots snapshot PLUS the complete incremental
    // stake (aggregate + per-output index) PLUS the projection accumulators — round-trips.
    Credential c1 = key(0x11);
    Credential c2 = script(0x22);
    Transaction.Input o1 = new Transaction.Input(filled(32, 0xF1), 0L);
    Transaction.Input o2 = new Transaction.Input(filled(32, 0xF2), 3L);
    var liveStake =
        new AccountingCheckpointStore.LiveStake(
            true,
            Map.of(c1, 160L, c2, 250L),
            Map.of(
                o1, new IncrementalStake.StakeRef(c1, 160L),
                o2, new IncrementalStake.StakeRef(c2, 250L)));
    var accumulators =
        new AccountingCheckpointStore.Accumulators(
            7L, Map.of(hex(filled(28, 0xAA)), 42L), Map.of(hex(filled(28, 0xAA)), 9_000L));

    AccountingCheckpointStore.write(dir, tip(), buildRich().snapshot(), liveStake, accumulators);
    AccountingCheckpointStore.Loaded loaded = AccountingCheckpointStore.read(dir).orElseThrow();

    assertTrue(loaded.hasCompleteStake(), "a v2 complete checkpoint reports complete stake");
    assertEquals(
        liveStake.byCredential(), loaded.liveStake().orElseThrow().byCredential(), "aggregate");
    assertEquals(liveStake.index(), loaded.liveStake().orElseThrow().index(), "per-output index");
    assertEquals(accumulators, loaded.accumulators(), "the projection accumulators round-trip");
    // The σ / pots half still round-trips exactly as v1.
    LedgerState restored = new LedgerState();
    restored.restore(loaded.snapshot());
    restored.restoreIncrementalStake(
        loaded.liveStake().orElseThrow().byCredential(), loaded.liveStake().orElseThrow().index());
    assertEquals(160L, restored.utxoStakeOf(c1), "restored incremental stake (aggregate)");
    assertEquals(42L, restored.currentEpoch(), "the σ/pots half still round-trips (epoch 42)");
  }

  @Test
  void snapshotStyleWriteReportsIncompleteStake() throws Exception {
    // The 3-arg write is the pre-#73 (v1-behaviour) snapshot-style checkpoint: no complete stake.
    AccountingCheckpointStore.write(dir, tip(), buildRich().snapshot());
    AccountingCheckpointStore.Loaded loaded = AccountingCheckpointStore.read(dir).orElseThrow();
    assertTrue(!loaded.hasCompleteStake(), "a snapshot-style checkpoint carries no complete stake");
    assertEquals(
        AccountingCheckpointStore.Accumulators.EMPTY, loaded.accumulators(), "and no accumulators");
  }

  @Test
  void overwriteReplacesThePriorCheckpoint() throws Exception {
    AccountingCheckpointStore.write(
        dir, new IndexPoint(1L, filled(32, 0x01)), buildRich().snapshot());
    AccountingCheckpointStore.write(dir, tip(), buildRich().snapshot());
    Optional<AccountingCheckpointStore.Loaded> loaded = AccountingCheckpointStore.read(dir);
    assertTrue(loaded.isPresent());
    assertEquals(tip(), loaded.get().tip(), "the latest write wins");
  }

  @Test
  void missingCheckpointReadsAsEmpty() throws Exception {
    assertTrue(AccountingCheckpointStore.read(dir).isEmpty(), "no file ⇒ empty (clean fallback)");
    assertTrue(
        AccountingCheckpointStore.loadOrEmpty(dir).isEmpty(),
        "loadOrEmpty also empty when missing");
  }

  @Test
  void corruptCheckpointThrowsButLoadOrEmptyFallsBackCleanly() throws Exception {
    AccountingCheckpointStore.write(dir, tip(), buildRich().snapshot());
    Path cbor = dir.resolve("accounting.cbor");
    byte[] bytes = Files.readAllBytes(cbor);
    Files.write(cbor, Arrays.copyOf(bytes, bytes.length / 2)); // truncate ⇒ sha256 mismatch

    assertThrows(
        RuntimeException.class,
        () -> AccountingCheckpointStore.read(dir),
        "a corrupt checkpoint must fail loudly (sha256 guard), not restore a partial state");
    assertTrue(
        AccountingCheckpointStore.loadOrEmpty(dir).isEmpty(),
        "loadOrEmpty treats corruption as no-checkpoint (clean fallback to the seed path)");
  }

  @Test
  void tipMismatchBetweenFileAndManifestIsRejected() throws Exception {
    AccountingCheckpointStore.write(dir, tip(), buildRich().snapshot());
    Path manifest = dir.resolve("accounting.properties");
    Properties p = new Properties();
    try (var in = Files.newInputStream(manifest)) {
      p.load(in);
    }
    p.setProperty("tipHash", hex(filled(32, 0x99))); // a different, valid 32-byte tip hash
    try (var out = Files.newOutputStream(manifest)) {
      p.store(out, "tampered");
    }
    assertThrows(
        RuntimeException.class,
        () -> AccountingCheckpointStore.read(dir),
        "a manifest tip that disagrees with the file tip must be rejected");
  }
}
