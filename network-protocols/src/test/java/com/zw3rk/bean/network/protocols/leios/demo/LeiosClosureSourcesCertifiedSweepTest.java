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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link LeiosClosureSources#sweepCertified}: the sweep for an EB a chain block certifies is not
 * gated on the offer book. On 2026-12-12 the darwin-2 Leios producer (offerOnly=true) came back
 * from a 15-minute outage and was HELD (CN55) forever at the block certifying EB 5c7b133246fc,
 * announced while it was down: nobody would ever offer that EB to it again, so the offer-only
 * sweep dialled nothing ({@code PREFETCH MISS ... elapsedMs=0}, ok=0).
 */
final class LeiosClosureSourcesCertifiedSweepTest {

  private static final String OFFER_ONLY = LeiosClosureSources.OFFER_ONLY_PROPERTY;
  private static final DemoPoint POINT = new DemoPoint(859114, new byte[] {0x5c, 0x7b, 0x13});
  private static final long BUDGET_NANOS = 2_000_000_000L;

  private static LeiosClosureSource src(int i) {
    return new LeiosClosureSource("s" + i + ".example", 3001, 164);
  }

  private static LeiosClosureSources ring(int n) {
    List<LeiosClosureSource> extras = new ArrayList<>();
    for (int i = 1; i < n; i++) {
      extras.add(src(i));
    }
    return LeiosClosureSources.of(src(0), extras);
  }

  private static <T> T withOfferOnly(Supplier<T> body) {
    String prior = System.getProperty(OFFER_ONLY);
    System.setProperty(OFFER_ONLY, "true");
    try {
      return body.get();
    } finally {
      if (prior == null) {
        System.clearProperty(OFFER_ONLY);
      } else {
        System.setProperty(OFFER_ONLY, prior);
      }
    }
  }

  private record Seen(List<String> dialed, boolean held) {}

  private static Seen run(
      boolean certified, LeiosClosureSources sources, LeiosOfferBook book, int... winners) {
    List<String> dialed = new CopyOnWriteArrayList<>();
    Set<String> serve = new java.util.HashSet<>();
    for (int w : winners) {
      serve.add(src(w).host());
    }
    LeiosClosureSources.OutcomeSourceFetcher fetcher =
        (source, point, timeout) -> {
          dialed.add(source.host());
          return serve.contains(source.host())
              ? ClosureFetchOutcome.SERVED
              : ClosureFetchOutcome.EB_ABSENT;
        };
    boolean ok =
        certified
            ? sources.sweepCertified(
                POINT, BUDGET_NANOS, fetcher, LeiosClosureSources.AttemptObserver.NONE, book)
            : sources.sweep(
                POINT, BUDGET_NANOS, fetcher, LeiosClosureSources.AttemptObserver.NONE, book);
    return new Seen(dialed, ok);
  }

  @Test
  @Timeout(30)
  @DisplayName("(repro) offer-only sweep of an EB nobody offered dials nothing: the wedge")
  void offerOnlySweepOfAnUnofferedEbDialsNothing() {
    Seen seen = withOfferOnly(() -> run(false, ring(4), new LeiosOfferBook(), 2));
    assertFalse(seen.held(), "the EB is never fetched");
    assertTrue(seen.dialed().isEmpty(), "zero sockets: the 'elapsedMs=0' miss of the incident");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) certified sweep of an EB nobody offered dials the ring until one serves")
  void certifiedSweepOfAnUnofferedEbDialsTheRing() {
    Seen empty = withOfferOnly(() -> run(true, ring(4), new LeiosOfferBook(), 2));
    assertTrue(empty.held(), "a peer that holds the certified EB serves it by point");
    assertEquals(List.of("s0.example", "s1.example", "s2.example"), empty.dialed());

    Seen noBook = withOfferOnly(() -> run(true, ring(4), null, 3));
    assertTrue(noBook.held(), "no book (the boot replay) is not a reason to dial nothing");
    assertEquals(List.of("s0.example", "s1.example", "s2.example", "s3.example"), noBook.dialed());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) certified sweep asks the offerers first, then the rest of the ring, once each")
  void certifiedSweepAsksOfferersFirst() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(2));
    book.recordBody(POINT, src(1));
    book.recordClosure(POINT, new LeiosClosureSource("outsider.example", 3001, 164));

    Seen seen = withOfferOnly(() -> run(true, ring(4), book));

    assertFalse(seen.held(), "nobody serves in this script");
    assertEquals(
        List.of("s2.example", "s1.example", "s0.example", "s3.example"),
        seen.dialed(),
        "closure-offerer, body-offerer, then the ring; never a non-ring offerer, never twice");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) certified sweep fails closed: a ring that does not hold the EB is a miss")
  void certifiedSweepMissesWhenNobodyServes() {
    Seen seen = withOfferOnly(() -> run(true, ring(3), new LeiosOfferBook()));
    assertFalse(seen.held());
    assertEquals(3, seen.dialed().size(), "each ring member asked once, then a miss");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) offer-only OFF: the certified sweep is the plain blind sweep")
  void certifiedSweepWithoutOfferOnlyIsThePlainSweep() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(2));
    Seen certified = run(true, ring(4), book);
    Seen plain = run(false, ring(4), book);
    assertEquals(plain, certified);
    assertEquals(
        List.of("s0.example", "s1.example", "s2.example", "s3.example"), certified.dialed());
  }
}
