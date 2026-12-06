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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.IncrementalStake.StakeRef;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** {@link IncrementalStake} semantics preserved over the {@link CompactStakeIndex} backing. */
final class IncrementalStakeCompactIndexTest {

  private static Transaction.Input in(int i, long ix) {
    byte[] id = new byte[32];
    new Random(i).nextBytes(id);
    return new Transaction.Input(id, ix);
  }

  private static Credential cred(int b) {
    byte[] h = new byte[28];
    h[0] = (byte) b;
    return Credential.keyHash(h);
  }

  @Test
  void produceConsumeRoundTripWithBoundaryValues() {
    IncrementalStake s = new IncrementalStake();
    s.produceCredential(in(1, Integer.MAX_VALUE), cred(1), Long.MAX_VALUE - 5);
    s.produceCredential(in(2, 0), cred(1), 5);
    assertEquals(Long.MAX_VALUE, s.stakeOf(cred(1)));
    assertEquals(2, s.indexedOutputCount());
    s.consume(in(1, Integer.MAX_VALUE));
    assertEquals(5, s.stakeOf(cred(1)));
    s.consume(in(1, Integer.MAX_VALUE)); // already gone: no-op
    s.consume(in(2, 0));
    assertEquals(0, s.stakeOf(cred(1)));
    assertEquals(0, s.indexedOutputCount());
    assertTrue(s.indexView().isEmpty());
  }

  @Test
  void undoViaSetIndexAndSetByCredentialRestoresThePriorState() {
    IncrementalStake s = new IncrementalStake();
    Transaction.Input k = in(1, 0);
    s.produceCredential(k, cred(1), 10);
    StakeRef prior = s.peek(k);
    long priorStake = s.stakeOf(cred(1));
    s.consume(k);
    assertNull(s.peek(k));
    s.setByCredential(cred(1), priorStake);
    s.setIndex(k, prior);
    assertEquals(prior, s.peek(k));
    assertEquals(10, s.stakeOf(cred(1)));
    s.setIndex(k, null);
    assertNull(s.peek(k));
  }

  @Test
  void peekReturnsTheCanonicalCredentialInstance() {
    IncrementalStake s = new IncrementalStake();
    s.produceCredential(in(1, 0), cred(3), 1);
    s.produceCredential(in(2, 0), cred(3), 2); // an equal, distinct instance
    assertSame(s.peek(in(1, 0)).credential(), s.peek(in(2, 0)).credential());
    assertSame(
        s.peek(in(1, 0)).credential(),
        s.byCredential().keySet().iterator().next(),
        "aggregate key and index value are one instance");
  }

  @Test
  void restoreRoundTripsThroughTheViewAndDropsZeroAggregates() {
    IncrementalStake a = new IncrementalStake();
    for (int i = 0; i < 200; i++) {
      a.produceCredential(in(i, i % 4), cred(i % 7), i + 1);
    }
    IncrementalStake b = new IncrementalStake();
    Map<Credential, Long> agg = new HashMap<>(a.byCredential());
    agg.put(cred(200), 0L);
    b.restore(agg, a.indexView());
    assertEquals(a.byCredential(), b.byCredential());
    assertEquals(a.indexView(), b.indexView());
    assertTrue(a.contentEquals(b));
    b.consume(in(0, 0));
    assertFalse(a.contentEquals(b));
  }

  @Test
  void shareFromThenDivergeKeepsBothConsistent() {
    IncrementalStake live = new IncrementalStake();
    live.makeIndexConcurrent();
    for (int i = 0; i < 300; i++) {
      live.produceCredential(in(i, 0), cred(i % 5), 10);
    }
    IncrementalStake settled = new IncrementalStake();
    settled.shareFrom(live);
    assertTrue(live.contentEquals(settled));
    assertEquals(300, settled.sharedEntriesWith(live));
    live.consume(in(0, 0));
    settled.produceCredential(in(999, 0), cred(1), 1);
    assertFalse(live.contentEquals(settled));
    assertEquals(299, live.indexedOutputCount());
    // settled copied 300 entries, then produced one (999,0) that live never sees
    assertEquals(301, settled.indexedOutputCount());
    assertNull(live.peek(in(999, 0)));
    assertNotNull(settled.peek(in(999, 0)));
    assertNotNull(settled.peek(in(0, 0)), "the consume on live must not reach the copy");
  }

  @Test
  void pastPointViewRefusesPerOutputReads() {
    IncrementalStake view = new IncrementalStake(Map.of(cred(1), 5L), Map.of());
    assertEquals(5, view.stakeOf(cred(1)));
    assertThrows(IllegalStateException.class, () -> view.peek(in(1, 0)));
    assertThrows(IllegalStateException.class, () -> view.indexedOutputCount());
    assertThrows(IllegalStateException.class, () -> view.indexView().get(in(1, 0)));
    assertThrows(IllegalStateException.class, () -> view.consume(in(1, 0)));
  }

  @Test
  void concurrentModeKeepsReadsConsistentUnderAFoldingWriter() throws Exception {
    IncrementalStake s = new IncrementalStake();
    s.makeIndexConcurrent();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    int n = 20_000;
    Thread writer =
        new Thread(
            () -> {
              try {
                for (int i = 0; i < n; i++) {
                  s.produceCredential(in(i, 0), cred(i % 13), 3);
                  if (i % 2 == 1) {
                    s.consume(in(i - 1, 0));
                  }
                }
              } catch (Throwable e) {
                failure.compareAndSet(null, e);
              }
            });
    Thread reader =
        new Thread(
            () -> {
              try {
                Random r = new Random(1);
                while (writer.isAlive()) {
                  StakeRef ref = s.peek(in(r.nextInt(n), 0));
                  if (ref != null && ref.coin() != 3) {
                    throw new AssertionError("torn " + ref);
                  }
                  s.indexedOutputCount();
                }
              } catch (Throwable e) {
                failure.compareAndSet(null, e);
              }
            });
    reader.start();
    writer.start();
    writer.join(60_000);
    reader.join(10_000);
    if (failure.get() != null) {
      throw new AssertionError(failure.get());
    }
    assertEquals(n / 2, s.indexedOutputCount());
    long total = 0;
    for (long v : s.byCredential().values()) {
      total += v;
    }
    assertEquals(3L * (n / 2), total);
  }
}
