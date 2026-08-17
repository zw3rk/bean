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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * A-MED-24: every N2C staking query must read the live {@link LedgerState} <b>serialized against the
 * follow thread's fold</b>. {@link LedgerState} is mutated in place and documents that "confinement
 * and locking are the caller's responsibility"; {@code StakeSnapshots} says "not thread-safe". Each
 * N2C connection is served by its own virtual thread, so before this fix {@code query
 * stake-snapshots} taken across a {@code rotate()} could serve a torn mark/set/go triple, {@code
 * query stake-distribution} could walk the ~1M-entry delegations map mid-mutation
 * ({@link java.util.ConcurrentModificationException} or a silently mixed distribution), and {@code
 * query stake-address-info} could report a registered credential as unregistered.
 *
 * <p>The tests below assert the property that closes all three at once, for both query-state paths:
 *
 * <ul>
 *   <li>(−) while the fold holds the ledger's monitor, <b>every</b> staking query blocks — it cannot
 *       observe a half-applied ledger. Without the gate the query returned immediately from the
 *       unlocked live state (the defect).
 *   <li>(−) a query's whole projection runs in a <b>single</b> monitor hold — one {@code read} per
 *       reply, so mark/set/go (and circulation vs. the per-pool numerators) cannot straddle a fold.
 *   <li>(+) the monitor is released again and the answers are byte-identical to the unlocked ones —
 *       the gate changes when a reply is computed, never what it says.
 *   <li>(+) a mutator folding under the monitor concurrently with many queries never yields a
 *       {@code ConcurrentModificationException} nor a mixed distribution.
 * </ul>
 */
final class StakingQueryLedgerSerializationTest {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  // ---- fixtures --------------------------------------------------------------------------------

  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] h32(int b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** A 28-byte credential hash distinct per {@code i} (for a many-delegator ledger). */
  private static Credential cred(int i) {
    byte[] h = new byte[28];
    h[0] = (byte) i;
    h[1] = (byte) (i >>> 8);
    h[2] = (byte) (i >>> 16);
    return Credential.keyHash(h);
  }

  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i < 15; i++) {
      w.writeUInt(i == 5 ? KEY_DEPOSIT : 0); // idx 5 = keyDeposit
    }
    return w.toByteArray();
  }

  private static ChainReader stubReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  /**
   * A ledger with pool {@code 0x07} registered (params + VRF), credential {@code 0xaa} registered
   * and delegated to it, mark/set/go seeded, and pots seeded so circulation is defined — i.e. every
   * staking query has a non-empty answer.
   */
  private static LedgerState populatedLedger() {
    LedgerState ls = new LedgerState();
    com.zw3rk.bean.ledger.conway.PoolParameters params =
        new com.zw3rk.bean.ledger.conway.PoolParameters(
            1_000_000L,
            340L,
            new com.zw3rk.bean.ledger.conway.Ratio(
                java.math.BigInteger.ONE, java.math.BigInteger.valueOf(50)),
            Credential.keyHash(h28(0x55)),
            List.of(Credential.keyHash(h28(0xaa))),
            List.of(new com.zw3rk.bean.ledger.conway.Relay.Host("relay.bean", 3001)));
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(new StakeDelegationCerts.PoolDelegation(Credential.keyHash(h28(0xaa)), h28(7))),
            List.of(Credential.keyHash(h28(0xaa))),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(h28(7), h32(0x99), params)),
            List.of()));
    var stake = Map.of(Credential.keyHash(h28(0xaa)), 100L);
    var deleg = Map.of(Credential.keyHash(h28(0xaa)), h28(7));
    var snap = new com.zw3rk.bean.ledger.conway.StakeSnapshot(stake, deleg);
    ls.seedSnapshots(snap, snap, snap, 42L);
    ls.seedDelegations(deleg);
    ls.seedIncrementalStakeByCredential(Map.of(Credential.keyHash(h28(0xaa)), 90L));
    ls.seedRewards(Map.of(Credential.keyHash(h28(0xaa)), 10L));
    ls.seedPots(new com.zw3rk.bean.ledger.conway.Pots(0L, MAX_SUPPLY - 1000L, 0L));
    return ls;
  }

  private static byte[] credSet(Credential... creds) {
    CborWriter w = new CborWriter().writeArrayHeader(creds.length);
    for (Credential c : creds) {
      StakingQueryCodec.writeCredential(w, c);
    }
    return w.toByteArray();
  }

  private static byte[] poolIdSet(byte[]... ids) {
    CborWriter w = new CborWriter().writeArrayHeader(ids.length);
    for (byte[] id : ids) {
      w.writeBytes(id);
    }
    return w.toByteArray();
  }

  /** One named staking query over a {@link NodeQueryState} (the reply, or null when empty). */
  private record Query(String name, Function<NodeQueryState, byte[]> run) {}

  /** Every LedgerState-backed staking query the snapshot path serves (10/16/17/19/20/22/37). */
  private static List<Query> snapshotQueries() {
    return List.of(
        new Query("GetStakePools(16)", NodeQueryState::stakePoolsCbor),
        new Query(
            "GetFilteredDelegationsAndRewardAccounts(10)",
            s -> s.delegationsAndRewardsCbor(credSet(Credential.keyHash(h28(0xaa))))),
        new Query("GetStakePoolParams(17)", s -> s.poolParamsCbor(poolIdSet(h28(7)))),
        new Query("GetPoolState(19)", s -> s.poolStateCbor(null)),
        new Query("GetStakeSnapshots(20)", s -> s.stakeSnapshotsCbor(null)),
        new Query(
            "GetStakeDelegDeposits(22)",
            s -> s.stakeDelegDepositsCbor(credSet(Credential.keyHash(h28(0xaa))))),
        new Query("GetStakeDistribution2(37)", NodeQueryState::stakeDistributionCbor));
  }

  /** The subset the snapshot-less (magic-164) path serves. */
  private static List<Query> chainQueries() {
    return List.of(
        new Query("GetStakePools(16)", NodeQueryState::stakePoolsCbor),
        new Query(
            "GetFilteredDelegationsAndRewardAccounts(10)",
            s -> s.delegationsAndRewardsCbor(credSet(Credential.keyHash(h28(0xaa))))),
        new Query("GetStakePoolParams(17)", s -> s.poolParamsCbor(poolIdSet(h28(7)))));
  }

  private static SnapshotNodeQueryState snapshotState(LedgerReadGate gate) {
    SnapshotNodeQueryState s = new SnapshotNodeQueryState(pparams(), null, stubReader(), true);
    s.setNetworkId(0);
    s.setMaxLovelaceSupply(MAX_SUPPLY);
    s.bindLedgerState(gate);
    return s;
  }

  private static ChainNodeQueryState chainState(LedgerReadGate gate) {
    ChainNodeQueryState s = new ChainNodeQueryState(stubReader());
    s.setNetworkId(0);
    s.bindLedgerState(gate);
    return s;
  }

  // ---- (−) while the fold holds the monitor, every staking query blocks -------------------------

  @Test
  void everySnapshotStakingQueryBlocksWhileTheFoldHoldsTheLedgerMonitor() throws Exception {
    assertQueriesBlockOnTheFold(
        snapshotQueries(), StakingQueryLedgerSerializationTest::snapshotState);
  }

  @Test
  void everyChainStakingQueryBlocksWhileTheFoldHoldsTheLedgerMonitor() throws Exception {
    assertQueriesBlockOnTheFold(chainQueries(), StakingQueryLedgerSerializationTest::chainState);
  }

  /**
   * The core A-MED-24 assertion, run per query: with the fold holding the ledger's monitor, the
   * query thread must be {@code BLOCKED} — it cannot read a ledger mid-fold. Before the fix each
   * query read the live state with no lock and completed straight through this window (the defect),
   * so this fails on the old code. After the monitor is released the query completes and its reply
   * is byte-identical to the uncontended one.
   */
  private static <S extends NodeQueryState> void assertQueriesBlockOnTheFold(
      List<Query> queries, Function<LedgerReadGate, S> build) throws Exception {
    LedgerState ledger = populatedLedger();
    Object monitor = new Object(); // stands in for the LedgerStateTracker's own monitor
    S state = build.apply(LedgerReadGate.over(monitor, () -> ledger));

    for (Query q : queries) {
      byte[] uncontended = q.run().apply(state);
      assertNotNull(uncontended, q.name() + " must have a non-empty reply in this fixture");

      CountDownLatch folding = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      Thread fold =
          new Thread(
              () -> {
                synchronized (monitor) { // exactly what LedgerStateTracker.applyBlock holds
                  folding.countDown();
                  try {
                    release.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
              },
              "fold-" + q.name());
      fold.start();
      assertTrue(folding.await(5, TimeUnit.SECONDS), "fold thread took the monitor");

      AtomicReference<byte[]> reply = new AtomicReference<>();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread query =
          new Thread(
              () -> {
                try {
                  reply.set(q.run().apply(state));
                } catch (Throwable t) {
                  failure.set(t);
                }
              },
              "query-" + q.name());
      query.start();

      // The query must park on the monitor, not race through it.
      assertTrue(
          awaitBlocked(query),
          q.name() + " must BLOCK on the ledger monitor while the fold holds it, not read live");
      assertFalse(
          query.getState() == Thread.State.TERMINATED,
          q.name() + " completed mid-fold — it read the ledger without the fold's monitor");

      release.countDown();
      fold.join(5_000);
      query.join(5_000);
      assertFalse(query.isAlive(), q.name() + " completes once the fold releases the monitor");
      assertNull(failure.get(), q.name() + " must not fail: " + failure.get());
      assertArrayEquals(
          uncontended, reply.get(), q.name() + " reply unchanged by the serialization");
    }
  }

  /** Wait (bounded) for {@code t} to reach {@code BLOCKED}, or give up when it terminates. */
  private static boolean awaitBlocked(Thread t) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      Thread.State s = t.getState();
      if (s == Thread.State.BLOCKED) {
        return true;
      }
      if (s == Thread.State.TERMINATED) {
        return false; // it read the ledger without waiting — the defect
      }
      Thread.sleep(2);
    }
    return false;
  }

  // ---- (−) one hold per reply: the projection is not split across reads -------------------------

  @Test
  void eachStakingQueryTakesExactlyOneLedgerReadSoItCannotStraddleAFold() {
    LedgerState ledger = populatedLedger();
    CountingGate gate = new CountingGate(ledger);
    SnapshotNodeQueryState snapshot =
        new SnapshotNodeQueryState(pparams(), null, stubReader(), true);
    snapshot.setNetworkId(0);
    snapshot.setMaxLovelaceSupply(MAX_SUPPLY);
    snapshot.bindLedgerState(gate.gate());

    for (Query q : snapshotQueries()) {
      gate.reset();
      assertNotNull(q.run().apply(snapshot), q.name());
      assertEquals(
          1,
          gate.reads(),
          q.name()
              + " must derive its whole reply from ONE ledger read; two reads can straddle a fold"
              + " and serve a torn answer (e.g. a mark/set/go triple from two epochs)");
    }
  }

  /** A gate that counts how many separate serialized reads a query performs. */
  private static final class CountingGate {
    private final LedgerState ledger;
    private int reads;

    CountingGate(LedgerState ledger) {
      this.ledger = ledger;
    }

    LedgerReadGate gate() {
      return LedgerReadGate.confined(
          () -> {
            reads++;
            return ledger;
          });
    }

    void reset() {
      reads = 0;
    }

    int reads() {
      return reads;
    }
  }

  // ---- (+) the gate contract itself -------------------------------------------------------------

  @Test
  void gateOverAMonitorIsSerializedAndConfinedIsNot() {
    LedgerState ledger = populatedLedger();
    assertTrue(LedgerReadGate.over(new Object(), () -> ledger).serialized());
    assertFalse(LedgerReadGate.confined(() -> ledger).serialized());
    // The projection sees the bound state, and the gate returns its value verbatim.
    assertSame(ledger, LedgerReadGate.confined(() -> ledger).read(ls -> ls));
    assertSame(ledger, LedgerReadGate.over(new Object(), () -> ledger).read(ls -> ls));
    // An unsynced node (null LedgerState) still answers through the gate — the projection empties.
    assertNull(LedgerReadGate.over(new Object(), () -> null).read(LedgerStakeQueries::stakePools));
  }

  @Test
  void unboundLedgerStillAnswersEmptyOnBothPaths() {
    SnapshotNodeQueryState snapshot =
        new SnapshotNodeQueryState(pparams(), null, stubReader(), true);
    for (Query q : snapshotQueries()) {
      assertNull(q.run().apply(snapshot), q.name() + " with no ledger bound → empty");
    }
    ChainNodeQueryState chain = new ChainNodeQueryState(stubReader());
    for (Query q : chainQueries()) {
      assertNull(q.run().apply(chain), q.name() + " with no ledger bound → empty");
    }
  }

  // ---- (+) a concurrent fold never corrupts a reply --------------------------------------------

  /**
   * The {@code stake-distribution} failure mode, in miniature: a fold that registers and delegates
   * fresh credentials under the ledger's monitor, concurrent with repeated {@code
   * GetStakeDistribution2} / {@code GetStakeSnapshots} / {@code stake-address-info} queries. Every
   * reply must be a complete, self-consistent answer — no {@link
   * java.util.ConcurrentModificationException} from walking the delegations map mid-rehash, and the
   * distribution's pool must always be present (never dropped mid-resize).
   */
  @Test
  void aConcurrentFoldNeverTearsOrThrowsInAStakingQuery() throws Exception {
    LedgerState ledger = populatedLedger();
    // Enough delegators that the aggregate walk is long enough to overlap the fold's mutations.
    Map<Credential, byte[]> bulk = new java.util.LinkedHashMap<>();
    Map<Credential, Long> bulkStake = new java.util.LinkedHashMap<>();
    bulkStake.put(Credential.keyHash(h28(0xaa)), 90L); // seedByCredential replaces — keep 0xaa
    for (int i = 1; i <= 20_000; i++) {
      bulk.put(cred(i), h28(7));
      bulkStake.put(cred(i), 1L);
    }
    ledger.seedDelegations(bulk);
    ledger.seedIncrementalStakeByCredential(bulkStake);

    Object monitor = new Object();
    SnapshotNodeQueryState state = snapshotState(LedgerReadGate.over(monitor, () -> ledger));

    CountDownLatch stop = new CountDownLatch(1);
    AtomicReference<Throwable> foldFailure = new AtomicReference<>();
    Thread fold =
        new Thread(
            () -> {
              int next = 100_000;
              try {
                // Bounded work so the test cannot run away; long enough to overlap every query
                // round below (each hold registers + delegates a fresh batch, rehashing the maps
                // the distribution walk iterates).
                for (int round = 0; round < 400 && stop.getCount() > 0; round++) {
                  synchronized (monitor) { // the fold's exclusion, as LedgerStateTracker holds it
                    for (int i = 0; i < 50; i++) {
                      Credential c = cred(next++);
                      ledger.applyStakeCerts(
                          new StakeDelegationCerts.TxStakeCerts(
                              List.of(new StakeDelegationCerts.PoolDelegation(c, h28(7))),
                              List.of(c),
                              List.of(),
                              List.of(),
                              List.of()));
                    }
                  }
                  Thread.yield();
                }
              } catch (Throwable t) {
                foldFailure.set(t);
              }
            },
            "fold");
    fold.start();

    List<Throwable> queryFailures = new ArrayList<>();
    try {
      for (int round = 0; round < 100; round++) {
        try {
          assertNotNull(state.stakeDistributionCbor(), "distribution present");
          assertNotNull(state.stakeSnapshotsCbor(null), "snapshots present");
          assertNotNull(
              state.delegationsAndRewardsCbor(credSet(Credential.keyHash(h28(0xaa)))),
              "delegations present");
          assertNotNull(state.poolStateCbor(null), "pool state present");
        } catch (Throwable t) {
          queryFailures.add(t);
        }
      }
    } finally {
      stop.countDown();
      fold.join(10_000);
    }
    assertNull(foldFailure.get(), "the fold itself must not fail: " + foldFailure.get());
    assertTrue(
        queryFailures.isEmpty(),
        "staking queries must never fail against a concurrent fold, got: " + queryFailures);
  }
}
