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

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Node-only {@link ChainReader} decorator that records one connected consumer's serve activity.
 *
 * <p>The delegate always runs first. A failed serve or hook therefore cannot be reported as a
 * successful consumer observation.
 */
public final class ConsumerTrackingChainReader implements ChainReader {

  private final ChainReader delegate;
  private final String peer;
  private final ConsumerRegistry consumers;

  public ConsumerTrackingChainReader(
      ChainReader delegate, String peer, ConsumerRegistry consumers) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.peer = Objects.requireNonNull(peer, "peer");
    this.consumers = Objects.requireNonNull(consumers, "consumers");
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
  public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
    return delegate.awaitNextHeader(cursor, timeout);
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
  public void onUnserveableCursor(Point cursor) {
    delegate.onUnserveableCursor(cursor);
  }

  @Override
  public void onServedForward(Point point) {
    onServedForward(point, false);
  }

  /**
   * Forwards the blocking flag, then records the announce. Calling the delegate's one-arg form
   * would drop the flag before {@code LoggingChainReader} can tell a parked serve from catch-up.
   */
  @Override
  public void onServedForward(Point point, boolean blockingRead) {
    delegate.onServedForward(point, blockingRead);
    consumers.markAnnounced(peer, point.slotNo());
  }

  @Override
  public void onRequestNext() {
    delegate.onRequestNext();
    consumers.markRequestNext(peer);
  }

  @Override
  public void onAwaitTip() {
    delegate.onAwaitTip();
    consumers.setParked(peer, true);
  }

  @Override
  public void onTipAvailable() {
    delegate.onTipAvailable();
    consumers.setParked(peer, false);
  }

  @Override
  public Optional<byte[]> block(Point point) {
    Optional<byte[]> block = delegate.block(point);
    block.ifPresent(ignored -> consumers.recordServed(peer, point.slotNo(), 1));
    return block;
  }

  @Override
  public Optional<byte[]> peekBlock(Point point) {
    return delegate.peekBlock(point);
  }

  /**
   * N-BFPRE: pass the index probe through. Like {@link #peekBlock} it is a preflight lookup, not a
   * wire-served pull, so it records no consumer activity — and it must NOT fall back to the
   * interface default, which would route the probe through {@link #block} and re-arm both the
   * amplification and a false "served" count.
   */
  @Override
  public java.util.OptionalLong blockSize(Point point) {
    return delegate.blockSize(point);
  }

  @Override
  public List<byte[]> blockRange(Point from, Point to) {
    List<byte[]> blocks = delegate.blockRange(from, to);
    if (!blocks.isEmpty()) {
      consumers.recordServed(peer, to.slotNo(), blocks.size());
    }
    return blocks;
  }
}
