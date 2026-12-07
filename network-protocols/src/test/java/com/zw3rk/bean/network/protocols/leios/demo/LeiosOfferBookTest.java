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
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The offer book is bean's only POSITIVE per-(point, peer) record. Before it existed the closure
 * path knew only who had answered {@code EB_ABSENT}, so the ladder could rank peers by who had
 * failed but never by who had volunteered — and ~66% of in-window attempts came back absent in
 * lockstep across sources.
 */
final class LeiosOfferBookTest {

  private static final LeiosClosureSource A = new LeiosClosureSource("a.example", 3001, 164);
  private static final LeiosClosureSource B = new LeiosClosureSource("b.example", 3001, 164);
  private static final LeiosClosureSource C = new LeiosClosureSource("c.example", 3001, 164);

  private static DemoPoint point(int seed) {
    byte[] hash = new byte[32];
    for (int i = 0; i < 32; i++) {
      hash[i] = (byte) (seed + i);
    }
    return new DemoPoint(1000 + seed, hash);
  }

  @Test
  @DisplayName("(-) an empty book answers with empty lists — the ladder then composes as before")
  void emptyBookKnowsNothing() {
    LeiosOfferBook book = new LeiosOfferBook();

    assertEquals(List.of(), book.closureOfferers(point(1)));
    assertEquals(List.of(), book.bodyOfferers(point(1)));
    assertFalse(book.hasOfferer(point(1)));
    assertEquals(0, book.trackedPoints());
  }

  @Test
  @DisplayName("(+) offerers come back in FIRST-OFFER order — the earliest has held it longest")
  void offerersAreInsertionOrdered() {
    LeiosOfferBook book = new LeiosOfferBook();
    DemoPoint p = point(2);

    book.recordBody(p, C);
    book.recordBody(p, A);
    book.recordBody(p, B);
    book.recordBody(p, A); // a repeat must not move A to the back

    assertEquals(List.of(C, A, B), book.bodyOfferers(p));
    assertTrue(book.hasOfferer(p));
  }

  @Test
  @DisplayName("(+) body and closure offers are separate categories")
  void bodyAndClosureAreDistinct() {
    LeiosOfferBook book = new LeiosOfferBook();
    DemoPoint p = point(3);

    book.recordBody(p, A);
    book.recordClosure(p, B);

    assertEquals(List.of(A), book.bodyOfferers(p), "A offered only the body");
    assertEquals(List.of(B), book.closureOfferers(p), "B announced closure completeness");
  }

  @Test
  @DisplayName("(+) a closure offer fires the listener ONCE per (point, peer)")
  void listenerFiresOncePerPointAndPeer() {
    LeiosOfferBook book = new LeiosOfferBook();
    List<String> fired = new CopyOnWriteArrayList<>();
    book.setListener((p, offerer) -> fired.add(p.slot() + "@" + offerer.host()));
    DemoPoint p = point(4);

    book.recordClosure(p, A);
    book.recordClosure(p, A); // a reconnect re-seeds the same offer — must NOT re-dial
    book.recordClosure(p, B); // a SECOND peer is genuinely new: another peer we can dial

    assertEquals(List.of("1004@a.example", "1004@b.example"), fired);
  }

  @Test
  @DisplayName("(-) a BODY offer never fires the listener — only completeness triggers a dial")
  void bodyOfferDoesNotFireTheListener() {
    LeiosOfferBook book = new LeiosOfferBook();
    List<String> fired = new CopyOnWriteArrayList<>();
    book.setListener((p, offerer) -> fired.add(offerer.host()));

    book.recordBody(point(5), A);

    assertEquals(List.of(), fired, "a body offer says nothing about the closure being complete");
  }

  @Test
  @DisplayName("(-) a throwing listener must not cost the intake loop its connection")
  void throwingListenerIsContained() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.setListener(
        (p, offerer) -> {
          throw new IllegalStateException("a bad consumer must never reach the intake loop");
        });

    book.recordClosure(point(6), A); // must not throw

    assertEquals(List.of(A), book.closureOfferers(point(6)), "the record still landed");
  }

  @Test
  @DisplayName("(+) the book is BOUNDED: past capacity the least-recently-used point is evicted")
  void boundedByPointInLruOrder() {
    LeiosOfferBook book = new LeiosOfferBook(4);
    List<DemoPoint> points = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      DemoPoint p = point(10 + i);
      points.add(p);
      book.recordClosure(p, A);
    }
    // Touch the OLDEST so it is no longer the least-recently-used one.
    assertEquals(List.of(A), book.closureOfferers(points.get(0)));

    book.recordClosure(point(20), A); // one over capacity

    assertEquals(4, book.trackedPoints(), "the book never grows past its bound");
    assertTrue(book.hasOfferer(points.get(0)), "the point we just consulted survived");
    assertFalse(book.hasOfferer(points.get(1)), "the least-recently-used point was evicted");
  }

  @Test
  @DisplayName("(+) per-peer provenance: the fetch journal can stamp each dial OFFERED or BLIND")
  void perPeerProvenanceSplitsOfferedFromBlind() {
    LeiosOfferBook book = new LeiosOfferBook();
    DemoPoint p = point(11);
    book.recordBody(p, A);
    book.recordClosure(p, B);

    assertTrue(book.hasOffered(p, A), "A offered the body");
    assertTrue(book.hasOffered(p, B), "B offered the closure");
    assertFalse(book.hasOffered(p, C), "C never offered — a dial to C is blind");
    assertFalse(book.hasOffered(point(12), A), "A offered a DIFFERENT EB; this dial is blind");
  }

  @Test
  @DisplayName("(+) forget drops a point whose ladder is done")
  void forgetDropsAPoint() {
    LeiosOfferBook book = new LeiosOfferBook();
    DemoPoint p = point(7);
    book.recordClosure(p, A);

    book.forget(p);

    assertFalse(book.hasOfferer(p));
    assertEquals(0, book.trackedPoints());
  }

  @Test
  @DisplayName("(+) the status gauge counts what the intake links actually delivered")
  void statusCountsOffers() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordBody(point(8), A);
    book.recordClosure(point(8), A);
    book.recordClosure(point(8), A); // a duplicate is not a new offer
    book.recordClosure(point(9), B);

    String status = book.status();

    assertTrue(status.contains("body-offers=1"), status);
    assertTrue(status.contains("closure-offers=2"), status);
    assertTrue(status.contains("closure-pts=2"), status);
  }

  // AD111 (regression, -): closure-pts is a gauge; forgetting a point lowers it with pts.
  @Test
  @DisplayName("(-) AD111: closure-pts falls when a point is forgotten")
  void closurePointsIsAGaugeThatFallsOnForget() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(point(8), A);
    book.recordClosure(point(9), B);
    assertEquals(2, book.pointsWithClosureOffer());
    book.forget(point(8));
    assertEquals(1, book.pointsWithClosureOffer());
    assertTrue(book.status().contains("closure-pts=1"), book.status());
    book.forget(point(9));
    assertTrue(book.status().contains("closure-pts=0"), book.status());
  }

  // AD111 (+): a body-only point does not count as a closure point.
  @Test
  @DisplayName("(+) AD111: body-only points are not closure points")
  void bodyOnlyPointIsNotAClosurePoint() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordBody(point(8), A);
    assertEquals(0, book.pointsWithClosureOffer());
  }
}
