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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * CKD-cred C1 (Medium, liveness): the settled checkpointer's fold thread probes the live state's
 * {@code stakeDeposits}, {@code drepDeposits}, {@code rewardBalances} and {@code delegations}
 * ({@code canonicalLong} / {@code canonicalDelegation}) while the live fold mutates them. Those
 * maps must be concurrent once {@link LedgerState#makeIncrementalStakeIndexConcurrent} runs (the
 * production share path calls it on the live state): a torn {@code HashMap} bin under a live
 * rotation can recurse without bound ({@code HashMap.TreeNode.find} throws {@code
 * StackOverflowError}, an {@code Error} the {@code RuntimeException} guard does not catch) and
 * halt the node.
 *
 * <p>The structural test below reads the fields directly so it also runs against the pre-fix
 * tree, where it FAILS (plain {@code HashMap}); a torn read itself cannot be reproduced
 * deterministically, so the concurrent stress only asserts no-throw plus final equality to a
 * control.
 */
final class Regression_ckd_cred_c1_probed_maps_are_concurrent {

  private static final List<String> PROBED_FIELDS =
      List.of("delegations", "stakeDeposits", "drepDeposits", "rewardBalances");

  /** Whether the four maps the settled thread probes are concurrent on {@code s}. */
  private static boolean probedMapsAreConcurrent(LedgerState s) {
    for (String name : PROBED_FIELDS) {
      try {
        Field f = LedgerState.class.getDeclaredField(name);
        f.setAccessible(true);
        Object m = f.get(s);
        if (!(m instanceof ConcurrentMap)) {
          return false;
        }
      } catch (ReflectiveOperationException e) {
        throw new AssertionError("cannot inspect LedgerState." + name, e);
      }
    }
    return true;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential stake(int i) {
    byte[] h = new byte[28];
    h[0] = (byte) 0x10;
    h[1] = (byte) (i >>> 8);
    h[2] = (byte) i;
    for (int j = 3; j < 28; j++) {
      h[j] = (byte) (0xA0 + j);
    }
    return Credential.keyHash(h);
  }

  private static void seed(LedgerState s, int creds) {
    s.seedPots(new Pots(1_000_000_000L, 10_000_000_000L, 0L));
    List<Credential> regs = new ArrayList<>(creds);
    Map<Credential, Long> deposits = new HashMap<>(creds * 2);
    for (int i = 0; i < creds; i++) {
      Credential c = stake(i);
      regs.add(c);
      deposits.put(c, 2_000_000L + i);
    }
    s.applyStakeCerts(new TxStakeCerts(List.of(), regs, List.of(), List.of(), List.of(), deposits));
    List<PoolDelegation> delegations = new ArrayList<>(creds);
    for (int i = 0; i < creds; i++) {
      delegations.add(new PoolDelegation(stake(i), filled(28, i % 2 == 0 ? 0xA0 : 0xB0)));
    }
    s.applyStakeCerts(new TxStakeCerts(delegations, List.of(), List.of(), List.of(), List.of()));
    Map<Credential, Long> rewards = new HashMap<>(creds * 2);
    for (int i = 0; i < creds; i++) {
      rewards.put(stake(i), 1_000L + i);
    }
    s.seedRewards(rewards);
  }

  @Test
  void makeConcurrentSwapsTheFourProbedMaps() {
    LedgerState live = new LedgerState();
    seed(live, 12);
    assertFalse(
        probedMapsAreConcurrent(live),
        "a seeded state holds the probed maps as plain HashMaps before the swap");
    live.makeIncrementalStakeIndexConcurrent();
    assertTrue(
        probedMapsAreConcurrent(live),
        "C1: delegations/stakeDeposits/drepDeposits/rewardBalances must be ConcurrentMaps "
            + "once the live index is made concurrent, or a settled probe can tear a bin");
    // Idempotent: a second call keeps the same concurrent instances.
    live.makeIncrementalStakeIndexConcurrent();
    assertTrue(probedMapsAreConcurrent(live), "the swap must be idempotent");
  }

  /**
   * One fold round both threads apply (same content, fresh instances): a fresh registration with
   * an explicit deposit, its delegation, and a credit to two seeded credentials.
   */
  private static void foldRound(LedgerState s, int round) {
    Credential fresh = Credential.keyHash(filled(28, 0x40 + (round % 64)));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(fresh, filled(28, 0xB0))),
            List.of(fresh),
            List.of(),
            List.of(),
            List.of(),
            Map.of(fresh, 2_000_111L + round)));
    Map<Credential, Long> credit = new HashMap<>();
    credit.put(stake(round % 512), 7L);
    credit.put(stake((round + 1) % 512), 13L);
    s.applyMir(MirMove.toRewards(true, credit));
  }

  @Test
  void concurrentLiveFoldAndSettledProbeStayEqual() throws Exception {
    final int creds = 2000;
    final int rounds = 60;
    LedgerState live = new LedgerState();
    LedgerState control = new LedgerState();
    seed(live, creds);
    seed(control, creds);
    LedgerState settled = new LedgerState();
    seed(settled, creds);
    // Like production: the live index (and, post-C1, the probed maps) is made concurrent, the
    // settled state shares from live, then both fold while the other thread mutates.
    live.makeIncrementalStakeIndexConcurrent();
    settled.shareCredentialMapsFrom(live);
    settled.internCredentialMapsAgainst(live);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch start = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try {
      pool.execute(
          () -> {
            try {
              start.await();
              for (int r = 0; r < rounds; r++) {
                foldRound(live, r);
              }
            } catch (Throwable t) {
              failure.compareAndSet(null, t);
            }
          });
      pool.execute(
          () -> {
            try {
              start.await();
              for (int r = 0; r < rounds; r++) {
                foldRound(settled, r);
              }
            } catch (Throwable t) {
              failure.compareAndSet(null, t);
            }
          });
      start.countDown();
      pool.shutdown();
      assertTrue(
          pool.awaitTermination(120, TimeUnit.SECONDS), "both fold threads must finish in time");
    } finally {
      pool.shutdownNow();
    }
    if (failure.get() != null) {
      fail("concurrent live fold / settled probe threw", failure.get());
    }
    for (int r = 0; r < rounds; r++) {
      foldRound(control, r);
    }
    assertEquals(
        control.stakeDeposits(), settled.stakeDeposits(), "stake deposits must match control");
    assertEquals(
        control.drepDeposits(), settled.drepDeposits(), "DRep deposits must match control");
    assertEquals(
        control.rewardBalancesView(), settled.rewardBalancesView(), "rewards must match control");
    assertDelegationsEqual(control, settled);
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(control.snapshot()),
        LedgerStateCheckpointCodec.encode(settled.snapshot()),
        "the concurrently probed checkpoint must stay byte for byte like a sequential fold");
  }

  /** Delegation maps compare by content: {@code byte[]} values never implement value equality. */
  private static void assertDelegationsEqual(LedgerState expected, LedgerState actual) {
    Map<Credential, byte[]> a = expected.snapshot().delegations();
    Map<Credential, byte[]> b = actual.snapshot().delegations();
    assertEquals(a.keySet(), b.keySet(), "delegation key sets must match");
    for (Credential k : a.keySet()) {
      assertArrayEquals(a.get(k), b.get(k), "delegation target of " + k + " must match");
    }
  }
}
