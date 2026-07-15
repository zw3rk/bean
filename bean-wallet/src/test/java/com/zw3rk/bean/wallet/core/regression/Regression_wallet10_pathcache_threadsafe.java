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
package com.zw3rk.bean.wallet.core.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.core.HdWallet.DerivationPath;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (WALLET-10 / deep-review F6): {@link HdWallet}'s lazily-built {@code pathCache} must be
 * thread-safe.
 *
 * <p>The bug: {@code pathCache} was a plain nested {@link java.util.HashMap} populated on demand by
 * {@code ensureCache}. Signing spawns ad-hoc virtual threads from both {@code SendPanel} and {@code
 * UtxoGraphView}, so two concurrent sends (or a send racing a graph-view spend) mutate the nested
 * maps concurrently — a data race that can throw {@link java.util.ConcurrentModificationException} /
 * {@code NullPointerException} during a {@code HashMap} resize, or silently return a torn (wrong or
 * missing) {@code DerivationPath} for an address the wallet owns. The house rule requires either
 * immutability or a documented confinement contract; the cache had neither.
 *
 * <p>The fix makes the cache thread-safe (concurrent nesting + one-shot per-key build) without
 * changing any derivation result: for a given {@code (account, network)} the same {@code
 * DerivationPath} must be returned for the same address bytes.
 *
 * <p>Note on determinism: forcing a data race is inherently probabilistic. This test hammers a fresh
 * shared wallet from many virtual threads across many rounds, asserting <em>both</em> that no thread
 * throws <em>and</em> that every returned path matches the single-threaded reference. Under the old
 * {@code HashMap} it reliably reds within a handful of runs (CME / NPE / torn result); under the fix
 * it is deterministically green. The same-thread test below is fully deterministic.
 */
final class Regression_wallet10_pathcache_threadsafe {

  // A fixed BIP-39 mnemonic (a golden vector) keeps every derivation deterministic.
  private static final String MNEMONIC =
      "art forum devote street sure rather head chuckle guard poverty release quote oak craft enemy";
  private static final int NETWORK = AddressBuilder.NETWORK_TESTNET;
  private static final int SCAN_LIMIT = 8;
  private static final int ACCOUNTS = 64;

  /** A single lookup: the decoded address payload bytes + the path the wallet must return. */
  private record Query(byte[] addr, int account, DerivationPath expected) {}

  /**
   * Build the address-payload bytes for {@code (account, role, index)} exactly as {@code
   * ensureCache} indexes them, so {@link HdWallet#findPaymentAddressPath} resolves them.
   */
  private static byte[] addressPayload(HdWallet w, int account, int role, int index) {
    byte[] pkHash = w.paymentKeyHash(account, role, index);
    String addr = AddressBuilder.buildEnterpriseAddress(pkHash, NETWORK);
    Bech32.Bech32Data decoded = Bech32.decode(addr);
    return decoded.data();
  }

  /** The full set of expected (address → path) lookups, computed single-threaded up front. */
  private static List<Query> referenceQueries() {
    HdWallet ref = HdWallet.fromMnemonic(MNEMONIC);
    List<Query> qs = new ArrayList<>();
    for (int account = 0; account < ACCOUNTS; account++) {
      for (int role : new int[] {HdWallet.ROLE_EXTERNAL, HdWallet.ROLE_INTERNAL}) {
        for (int index = 0; index < SCAN_LIMIT; index++) {
          byte[] addr = addressPayload(ref, account, role, index);
          qs.add(new Query(addr, account, new DerivationPath(role, index)));
        }
      }
    }
    return qs;
  }

  @Test
  void cachedLookupMatchesUncachedSingleThreaded() {
    List<Query> queries = referenceQueries();
    // A pristine wallet whose cache is empty, so the first call builds and the second reads cache.
    HdWallet wallet = HdWallet.fromMnemonic(MNEMONIC);
    for (Query q : queries) {
      Optional<DerivationPath> first = wallet.findPaymentAddressPath(q.addr(), q.account(), NETWORK, SCAN_LIMIT);
      Optional<DerivationPath> second = wallet.findPaymentAddressPath(q.addr(), q.account(), NETWORK, SCAN_LIMIT);
      assertEquals(Optional.of(q.expected()), first, "uncached lookup wrong for account " + q.account());
      assertEquals(first, second, "cached lookup diverged from uncached for account " + q.account());
    }
  }

  @Test
  @Timeout(120)
  void concurrentLookupsAreConsistentAcrossManyVirtualThreads() throws InterruptedException {
    List<Query> queries = referenceQueries();
    int threadCount = 64;
    int rounds = 40;
    List<Throwable> failures = new CopyOnWriteArrayList<>();

    for (int round = 0; round < rounds && failures.isEmpty(); round++) {
      // A FRESH wallet each round, so every round races threads to populate an empty cache — the
      // window in which the old HashMap corrupts under concurrent structural modification.
      HdWallet shared = HdWallet.fromMnemonic(MNEMONIC);
      CountDownLatch start = new CountDownLatch(1);
      List<Thread> threads = new ArrayList<>(threadCount);
      for (int t = 0; t < threadCount; t++) {
        long seed = round * 1000L + t;
        Thread thread =
            Thread.ofVirtual()
                .unstarted(
                    () -> {
                      // Each thread visits every query in a thread-specific order to spread the
                      // concurrent access across distinct accounts (distinct outer-map keys).
                      List<Query> shuffled = new ArrayList<>(queries);
                      Collections.shuffle(shuffled, new java.util.Random(seed));
                      try {
                        start.await();
                        for (Query q : shuffled) {
                          Optional<DerivationPath> got =
                              shared.findPaymentAddressPath(q.addr(), q.account(), NETWORK, SCAN_LIMIT);
                          if (!Optional.of(q.expected()).equals(got)) {
                            failures.add(
                                new AssertionError(
                                    "torn result: account "
                                        + q.account()
                                        + " expected "
                                        + q.expected()
                                        + " got "
                                        + got));
                          }
                        }
                      } catch (Throwable ex) {
                        failures.add(ex);
                      }
                    });
        threads.add(thread);
        thread.start();
      }
      start.countDown();
      for (Thread thread : threads) {
        thread.join();
      }
    }

    assertTrue(
        failures.isEmpty(),
        "concurrent pathCache access must never throw or return a torn result; first failure: "
            + (failures.isEmpty() ? "none" : failures.get(0)));
  }
}
