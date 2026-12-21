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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class PerasCertStoreTest {

  private static final PerasParams PARAMS = PerasP3TestSupport.params(3, 5, 10, 4, 30); // weight 15

  @Test
  void insertDedupAndArrivalTime(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      var cert = PerasP3TestSupport.cert(9, 500, 11);
      var outcome = store.addCert(cert, 4242L);
      assertEquals(PerasCertStore.AddOutcome.Status.ADDED, outcome.status());
      assertEquals(cert, outcome.canonicalCert());
      // Identical re-add: dedup, arrival time of the first record stands.
      var dup = store.addCert(cert, 9999L);
      assertEquals(PerasCertStore.AddOutcome.Status.DUPLICATE_IDENTICAL, dup.status());
      assertFalse(dup.multipleWinnersInRound());
      var stored = store.cert(new PerasRoundNo(9)).orElseThrow();
      assertEquals(4242L, stored.arrivalRelativeNanos());
      assertEquals(1, store.size());
      assertEquals(Set.of(new PerasRoundNo(9)), store.certIds());
      assertEquals(9L, store.latestCertSeen().orElseThrow().roundNo().value());
      assertEquals(15L, store.weightSnapshot().weightOf(PerasP3TestSupport.boosted(500, 11)));
    }
  }

  @Test
  void multipleWinnersNonCrashingKeepsCanonical(@TempDir Path dir) throws Exception {
    AtomicInteger callbacks = new AtomicInteger();
    try (var store = PerasCertStore.open(dir, PARAMS, callbacks::incrementAndGet)) {
      var first = PerasP3TestSupport.cert(9, 500, 11);
      var second = PerasP3TestSupport.cert(9, 501, 12); // distinct valid cert, same round
      assertEquals(PerasCertStore.AddOutcome.Status.ADDED, store.addCert(first, 1L).status());
      int afterFirst = callbacks.get();
      var outcome = store.addCert(second, 2L); // must NOT throw
      assertEquals(PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER, outcome.status());
      assertTrue(outcome.multipleWinnersInRound());
      assertEquals(first, outcome.canonicalCert());
      assertEquals(1, store.size());
      assertEquals(1, store.duplicateWinners().size());
      assertEquals(1L, store.duplicateWinnerCount());
      assertEquals(second, store.duplicateWinners().get(0).rejected());
      // Weight snapshot unchanged by the rejected winner (23 = 500-slot boost only).
      assertEquals(15L, store.weightSnapshot().weightOf(PerasP3TestSupport.boosted(500, 11)));
      assertEquals(0L, store.weightSnapshot().weightOf(PerasP3TestSupport.boosted(501, 12)));
      assertEquals(afterFirst, callbacks.get(), "no snapshot change -> no callback");
    }
  }

  @Test
  void snapshotCallbackFiresOnAcceptAndPrune(@TempDir Path dir) throws Exception {
    AtomicInteger callbacks = new AtomicInteger();
    try (var store = PerasCertStore.open(dir, PARAMS, callbacks::incrementAndGet)) {
      store.addCert(PerasP3TestSupport.cert(1, 100, 21), 1L);
      assertEquals(1, callbacks.get());
      store.addCert(PerasP3TestSupport.cert(2, 200, 22), 2L);
      assertEquals(2, callbacks.get());
      // Identical duplicate: no fingerprint change, no callback.
      store.addCert(PerasP3TestSupport.cert(2, 200, 22), 3L);
      assertEquals(2, callbacks.get());
      // Prune strictly before 150 drops slot-100 cert from index and snapshot.
      store.pruneStrictlyBefore(150L);
      assertEquals(3, callbacks.get());
      assertEquals(0L, store.weightSnapshot().weightOf(PerasP3TestSupport.boosted(100, 21)));
      assertEquals(15L, store.weightSnapshot().weightOf(PerasP3TestSupport.boosted(200, 22)));
      assertEquals(Set.of(new PerasRoundNo(2)), store.certIds());
      // Prune that removes nothing new: fingerprint unchanged -> no callback.
      store.pruneStrictlyBefore(150L);
      assertEquals(3, callbacks.get());
    }
  }

  @Test
  void pruneBoundaryKeepsPointAtImmTipSlot(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(1, 100, 31), 1L);
      store.addCert(PerasP3TestSupport.cert(2, 101, 32), 2L);
      store.pruneStrictlyBefore(100L); // strictly below 100 dropped; AT 100 kept
      assertEquals(Set.of(new PerasRoundNo(1), new PerasRoundNo(2)), store.certIds());
      assertEquals(15L, store.weightSnapshot().weightOf(PerasP3TestSupport.boosted(100, 31)));
    }
  }

  @Test
  void restartRebuildsExactSnapshotAndCerts(@TempDir Path dir) throws Exception {
    PerasWeightSnapshot before;
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(1, 100, 41), 111L);
      store.addCert(PerasP3TestSupport.cert(2, 200, 42), 222L);
      store.addCert(PerasP3TestSupport.originCert(3, 43), 333L);
      store.addCert(PerasP3TestSupport.cert(2, 200, 42), 444L); // identical dup
      store.addCert(PerasP3TestSupport.cert(2, 201, 44), 555L); // duplicate winner, not persisted
      store.pruneStrictlyBefore(50L); // nothing strictly below 50 except Origin cert (dropped)
      before = store.weightSnapshot();
      assertEquals(15L, before.weightOf(PerasP3TestSupport.boosted(100, 41)));
      assertEquals(15L, before.weightOf(PerasP3TestSupport.boosted(200, 42)));
    }
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      assertEquals(before, store.weightSnapshot());
      assertEquals(before.fingerprint(), store.weightSnapshot().fingerprint());
      assertEquals(Set.of(new PerasRoundNo(1), new PerasRoundNo(2)), store.certIds());
      assertEquals(111L, store.cert(new PerasRoundNo(1)).orElseThrow().arrivalRelativeNanos());
      assertEquals(222L, store.cert(new PerasRoundNo(2)).orElseThrow().arrivalRelativeNanos());
      assertTrue(store.immTipKnown());
      assertEquals(50L, store.immTipSlot());
    }
  }

  @Test
  void tornTailToleratedOnReopen(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      store.addCert(PerasP3TestSupport.cert(1, 100, 51), 1L);
    }
    Files.write(
        dir.resolve(PerasCertStore.DATA_FILE), new byte[] {9, 9, 9, 9, 1}, StandardOpenOption.APPEND);
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      assertEquals(1, store.size());
      store.addCert(PerasP3TestSupport.cert(2, 200, 52), 2L);
      assertEquals(2, store.size());
    }
  }

  @Test
  void hasCertOnChainVolatileImmutableAndNeither(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      // Round 5 boosts slot 500 (volatile region, immTip not yet known).
      store.addCert(PerasP3TestSupport.cert(5, 500, 61), 1L);
      assertTrue(store.hasCertOnChain(new PerasRoundNo(5), (s, h) -> s == 500, (s, h) -> false));
      assertFalse(store.hasCertOnChain(new PerasRoundNo(5), (s, h) -> false, (s, h) -> true));
      // Unknown round: false (never vacuous).
      assertFalse(store.hasCertOnChain(new PerasRoundNo(99), (s, h) -> true, (s, h) -> true));
      // Origin-boosted cert is on every chain.
      store.addCert(PerasP3TestSupport.originCert(6, 62), 2L);
      assertTrue(store.hasCertOnChain(new PerasRoundNo(6), (s, h) -> false, (s, h) -> false));
    }
  }

  @Test
  void singleWriterLockRejectsSecondOpener(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      var failure = org.junit.jupiter.api.Assertions.assertThrows(
          PerasOwnVoteWal.SingleWriterLockException.class, () -> PerasCertStore.open(dir, PARAMS));
      assertTrue(failure.getMessage().contains("peras-cert-store.lock"));
    }
  }

  @Test
  @Timeout(60)
  void hasKnownRoundCoversPrunedSummaryAndFloorRounds(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      // M-6: live round is known.
      store.addCert(PerasP3TestSupport.cert(1, 100, 61), 1L);
      store.addCert(PerasP3TestSupport.cert(2, 200, 62), 2L);
      assertTrue(store.hasKnownRound(new PerasRoundNo(1)));
      assertFalse(store.hasKnownRound(new PerasRoundNo(99)));
      // Prune round 1 into the retained summary window: still known (summary).
      store.pruneStrictlyBefore(150L);
      assertTrue(store.hasKnownRound(new PerasRoundNo(1)), "pruned summary round is known");
      assertTrue(store.hasKnownRound(new PerasRoundNo(2)), "live round is known");
      assertFalse(store.hasKnownRound(new PerasRoundNo(99)), "never-seen round stays unknown");
    }
    // Floor: overflow the 256-entry summary window so the evicted minimum rounds are
    // covered only by the pruned floor watermark — still known.
    try (var store = PerasCertStore.open(dir.resolve("floor"), PARAMS)) {
      for (long round = 1; round <= 300; round++) {
        store.addCert(PerasP3TestSupport.cert(round, 99 + round, (byte) round), round);
      }
      store.pruneStrictlyBefore(1000L); // every slot < 1000 pruned to summaries, window overflows
      assertTrue(store.hasKnownRound(new PerasRoundNo(1)), "floor-covered round is known");
      assertTrue(store.hasKnownRound(new PerasRoundNo(150)), "summary/floor round is known");
      assertTrue(store.hasKnownRound(new PerasRoundNo(300)), "latest pruned round is known");
      assertFalse(store.hasKnownRound(new PerasRoundNo(301)), "round above everything is unknown");
    }
  }
}
