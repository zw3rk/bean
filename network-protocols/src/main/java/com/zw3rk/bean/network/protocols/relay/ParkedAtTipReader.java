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

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * A {@link ChainReader} decorator that reports <b>tip-parked</b> time to the {@link RelayServer}
 * (NET-3).
 *
 * <p>Once an inbound peer catches up to our tip, its ChainSync responder parks indefinitely in
 * {@code awaitNextHeader} while the peer's own KeepAlives defeat the steady-state read timeout — so
 * a handful of source IPs can hold all inbound slots forever and eclipse legitimate peers. The
 * responder already brackets the park with {@link ChainReader#onAwaitTip} / {@link
 * ChainReader#onTipAvailable}; this decorator forwards those two hooks (plus every read) to the
 * delegate and additionally runs {@code markParked}/{@code markUnparked}, letting the server
 * LRU-evict the longest-parked peer when the connection semaphore is full.
 *
 * <p>Every other method — reads and observer hooks alike — is forwarded untouched. That is load
 * bearing, not boilerplate: production readers override the defaults (diffusion telemetry in {@code
 * onServedForward}, the consumer gauge in {@code onRequestNext}, the unserveable-cursor gauge in
 * {@code onUnserveableCursor}), and swallowing any of them would silently blind the observer the
 * next decorator in the chain serves.
 */
public final class ParkedAtTipReader implements ChainReader {

  private final ChainReader delegate;
  private final Runnable markParked;
  private final Runnable markUnparked;

  public ParkedAtTipReader(ChainReader delegate, Runnable markParked, Runnable markUnparked) {
    this.delegate = delegate;
    this.markParked = markParked;
    this.markUnparked = markUnparked;
  }

  @Override
  public Tip tip() {
    return delegate.tip();
  }

  @Override
  public Optional<Point> findIntersect(List<Point> points) {
    return delegate.findIntersect(points);
  }

  @Override
  public Optional<ServedHeader> nextHeader(Point cursor) {
    return delegate.nextHeader(cursor);
  }

  @Override
  public Optional<byte[]> block(Point point) {
    return delegate.block(point);
  }

  @Override
  public Optional<byte[]> peekBlock(Point point) {
    return delegate.peekBlock(point);
  }

  @Override
  public OptionalLong blockSize(Point point) {
    return delegate.blockSize(point);
  }

  @Override
  public Optional<Point> rollbackPoint(Point cursor) {
    return delegate.rollbackPoint(cursor);
  }

  @Override
  public boolean servesCursor(Point cursor) {
    return delegate.servesCursor(cursor);
  }

  @Override
  public List<byte[]> blockRange(Point from, Point to) {
    return delegate.blockRange(from, to);
  }

  @Override
  public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
    return delegate.awaitNextHeader(cursor, timeout);
  }

  @Override
  public void onUnserveableCursor(Point cursor) {
    try {
      delegate.onUnserveableCursor(cursor);
    } finally {
      // The responder ends for this peer: it cannot still be parked at our tip.
      markUnparked.run();
    }
  }

  @Override
  public void onServedForward(Point point) {
    onServedForward(point, false);
  }

  /**
   * Forwards the blocking flag. The one-arg override alone would call this reader's two-arg form
   * with false and drop a parked serve.
   */
  @Override
  public void onServedForward(Point point, boolean blockingRead) {
    delegate.onServedForward(point, blockingRead);
  }

  @Override
  public void onRequestNext() {
    delegate.onRequestNext();
  }

  @Override
  public void onAwaitTip() {
    markParked.run();
    delegate.onAwaitTip();
  }

  @Override
  public void onTipAvailable() {
    try {
      delegate.onTipAvailable();
    } finally {
      markUnparked.run();
    }
  }
}
