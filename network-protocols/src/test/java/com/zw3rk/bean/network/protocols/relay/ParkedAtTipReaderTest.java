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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Unit tests for the NET-3 tip-parked tracking decorator. */
final class ParkedAtTipReaderTest {

  @Test
  @Timeout(15)
  void parkHooksMarkAndUnmarkWhileReadsDelegate() {
    AtomicInteger parked = new AtomicInteger();
    AtomicInteger unparked = new AtomicInteger();
    AtomicInteger delegateParks = new AtomicInteger();
    AtomicInteger delegateUnparks = new AtomicInteger();
    ChainReader base =
        new ChainReader() {
          @Override
          public Tip tip() {
            return new Tip(Point.ORIGIN, 0);
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            return Optional.of(Point.ORIGIN);
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.empty();
          }

          @Override
          public void onAwaitTip() {
            delegateParks.incrementAndGet();
          }

          @Override
          public void onTipAvailable() {
            delegateUnparks.incrementAndGet();
          }
        };
    ParkedAtTipReader reader =
        new ParkedAtTipReader(base, parked::incrementAndGet, unparked::incrementAndGet);

    // Reads delegate untouched.
    assertTrue(reader.tip().point().isOrigin());
    assertEquals(Optional.of(Point.ORIGIN), reader.findIntersect(List.of(Point.ORIGIN)));
    assertTrue(reader.nextHeader(Point.ORIGIN).isEmpty());

    // The park bracket marks, forwards, then unmarks.
    reader.onAwaitTip();
    assertEquals(1, parked.get());
    assertEquals(1, delegateParks.get());
    reader.onTipAvailable();
    assertEquals(1, unparked.get());
    assertEquals(1, delegateUnparks.get());
  }

  @Test
  @Timeout(15)
  void observerHooksAndLookupsDelegateUntouched() {
    // The decorator marks parks; everything else must reach the wrapped reader verbatim.
    // Swallowing onServedForward blinded the listener's HeaderServed telemetry (caught by
    // InboundN2nListenerTest.lifecycleObserverIsLosslessWhenHeaderTelemetrySaturatesTheEventQueue).
    AtomicInteger served = new AtomicInteger();
    AtomicInteger polls = new AtomicInteger();
    AtomicInteger unserveable = new AtomicInteger();
    Point tipPoint = Point.at(9L, new byte[32]);
    ChainReader base =
        new ChainReader() {
          @Override
          public Tip tip() {
            return new Tip(tipPoint, 1);
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            return Optional.of(Point.ORIGIN);
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.of(new byte[] {7});
          }

          @Override
          public void onServedForward(Point point) {
            served.incrementAndGet();
          }

          @Override
          public void onRequestNext() {
            polls.incrementAndGet();
          }

          @Override
          public void onUnserveableCursor(Point cursor) {
            unserveable.incrementAndGet();
          }
        };
    AtomicInteger unparked = new AtomicInteger();
    ParkedAtTipReader reader = new ParkedAtTipReader(base, () -> {}, unparked::incrementAndGet);

    reader.onServedForward(tipPoint);
    reader.onRequestNext();
    reader.onUnserveableCursor(tipPoint);
    assertEquals(1, served.get(), "onServedForward must reach the delegate");
    assertEquals(1, polls.get(), "onRequestNext must reach the delegate");
    assertEquals(1, unserveable.get(), "onUnserveableCursor must reach the delegate");
    assertEquals(1, unparked.get(), "an ending peer leaves the parked set");
    assertEquals(new Tip(tipPoint, 1), reader.tip());
    assertTrue(
        reader.block(tipPoint).map(b -> b.length == 1 && b[0] == 7).orElse(false),
        "block delegates");
    assertTrue(reader.servesCursor(Point.ORIGIN), "servesCursor delegates (default true)");
  }

  @Test
  @Timeout(15)
  void unmarkRunsEvenWhenTheDelegateThrows() {
    AtomicInteger unparked = new AtomicInteger();
    ChainReader throwing =
        new ChainReader() {
          @Override
          public Tip tip() {
            return new Tip(Point.ORIGIN, 0);
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            return Optional.of(Point.ORIGIN);
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.empty();
          }

          @Override
          public void onTipAvailable() {
            throw new RuntimeException("owner callback failed");
          }
        };
    ParkedAtTipReader reader = new ParkedAtTipReader(throwing, () -> {}, unparked::incrementAndGet);
    try {
      reader.onTipAvailable();
    } catch (RuntimeException expected) {
      // the delegate's failure propagates; the mark must still be cleared
    }
    assertEquals(1, unparked.get(), "a stale park mark would make the peer evictable forever");
  }
}
