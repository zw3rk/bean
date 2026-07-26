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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class ConsumerTrackingChainReaderTest {

  @Test
  void tracksOnlySuccessfullyServedBlocksAndForwardsEveryHook() {
    Point point = Point.at(42, new byte[32]);
    FakeReader delegate = new FakeReader(point);
    ConsumerRegistry registry = new ConsumerRegistry(() -> Instant.EPOCH);
    String peer = "inbound:/127.0.0.1:55123";
    registry.register(peer);
    ChainReader reader = new ConsumerTrackingChainReader(delegate, peer, registry);

    assertSame(delegate.tip, reader.tip());
    assertEquals(Optional.of(Point.ORIGIN), reader.findIntersect(List.of(Point.ORIGIN)));
    assertEquals(Optional.of(delegate.header), reader.nextHeader(Point.ORIGIN));
    assertEquals(
        Optional.of(delegate.header), reader.awaitNextHeader(Point.ORIGIN, Duration.ofMillis(1)));
    assertEquals(Optional.of(Point.ORIGIN), reader.rollbackPoint(point));
    assertFalse(reader.servesCursor(point));
    reader.onUnserveableCursor(point);
    assertArrayEquals(new byte[] {9}, reader.peekBlock(point).orElseThrow());

    reader.onRequestNext();
    reader.onRequestNext();
    reader.onAwaitTip();
    assertEquals(1, registry.parkedAtTipCount());
    reader.onTipAvailable();
    assertEquals(0, registry.parkedAtTipCount());
    reader.onServedForward(point);
    assertArrayEquals(new byte[] {1}, reader.block(point).orElseThrow());
    List<byte[]> range = reader.blockRange(point, point);
    assertEquals(3, range.size());
    assertArrayEquals(new byte[] {2}, range.get(0));
    assertArrayEquals(new byte[] {3}, range.get(1));
    assertArrayEquals(new byte[] {4}, range.get(2));
    delegate.serve = false;
    assertEquals(Optional.empty(), reader.block(point));
    assertEquals(List.of(), reader.blockRange(point, point));

    ConsumerRegistry.ConsumerSnapshot snapshot = registry.snapshot().get(0);
    assertEquals(2, snapshot.requestNextCount());
    assertEquals(4, snapshot.blocksServed());
    assertEquals(Optional.of(42L), snapshot.lastServedSlot());
    assertEquals(Optional.of(0L), snapshot.lastAnnounceToPullMillis());
    assertEquals(2, delegate.requestNextCalls);
    assertEquals(1, delegate.awaitTipCalls);
    assertEquals(1, delegate.tipAvailableCalls);
    assertEquals(1, delegate.servedForwardCalls);
    assertEquals(1, delegate.unserveableCalls);
    assertEquals(2, delegate.blockCalls);
    assertEquals(2, delegate.rangeCalls);
  }

  @Test
  void doesNotRecordSuccessWhenTheDelegateFails() {
    Point point = Point.at(42, new byte[32]);
    FakeReader delegate = new FakeReader(point);
    ConsumerRegistry registry = new ConsumerRegistry(() -> Instant.EPOCH);
    String peer = "outbound:relay.example:3001";
    registry.register(peer);
    ChainReader reader = new ConsumerTrackingChainReader(delegate, peer, registry);

    delegate.failHooks = true;
    assertThrows(IllegalStateException.class, reader::onRequestNext);
    assertThrows(IllegalStateException.class, reader::onAwaitTip);
    assertThrows(IllegalStateException.class, reader::onTipAvailable);
    assertThrows(IllegalStateException.class, () -> reader.onServedForward(point));
    assertThrows(IllegalStateException.class, () -> reader.block(point));
    assertThrows(IllegalStateException.class, () -> reader.blockRange(point, point));

    ConsumerRegistry.ConsumerSnapshot snapshot = registry.snapshot().get(0);
    assertEquals(0, snapshot.requestNextCount());
    assertEquals(0, registry.parkedAtTipCount());
    assertEquals(0, snapshot.blocksServed());
    assertEquals(Optional.empty(), snapshot.lastAnnounceToPullMillis());
  }

  private static final class FakeReader implements ChainReader {
    private final Tip tip;
    private final ServedHeader header;
    private boolean serve = true;
    private int requestNextCalls;
    private int awaitTipCalls;
    private int tipAvailableCalls;
    private int servedForwardCalls;
    private int unserveableCalls;
    private int blockCalls;
    private int rangeCalls;
    private boolean failHooks;

    private FakeReader(Point point) {
      tip = new Tip(point, 1);
      header = new ServedHeader(point, new byte[] {7});
    }

    @Override
    public Tip tip() {
      return tip;
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.of(header);
    }

    @Override
    public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
      return Optional.of(header);
    }

    @Override
    public Optional<Point> rollbackPoint(Point cursor) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public boolean servesCursor(Point cursor) {
      return false;
    }

    @Override
    public void onUnserveableCursor(Point cursor) {
      unserveableCalls++;
    }

    @Override
    public void onServedForward(Point point) {
      failIfRequested();
      servedForwardCalls++;
    }

    @Override
    public void onRequestNext() {
      failIfRequested();
      requestNextCalls++;
    }

    @Override
    public void onAwaitTip() {
      failIfRequested();
      awaitTipCalls++;
    }

    @Override
    public void onTipAvailable() {
      failIfRequested();
      tipAvailableCalls++;
    }

    @Override
    public Optional<byte[]> peekBlock(Point point) {
      return Optional.of(new byte[] {9});
    }

    @Override
    public Optional<byte[]> block(Point point) {
      failIfRequested();
      blockCalls++;
      return serve ? Optional.of(new byte[] {1}) : Optional.empty();
    }

    @Override
    public List<byte[]> blockRange(Point from, Point to) {
      failIfRequested();
      rangeCalls++;
      return serve ? List.of(new byte[] {2}, new byte[] {3}, new byte[] {4}) : List.of();
    }

    private void failIfRequested() {
      if (failHooks) {
        throw new IllegalStateException("delegate failed");
      }
    }
  }
}
