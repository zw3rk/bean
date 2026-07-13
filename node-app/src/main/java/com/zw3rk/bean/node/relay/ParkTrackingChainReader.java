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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * A per-connection {@link ChainReader} decorator that feeds the {@link RelayPeerRegistry}'s
 * <b>parked-at-tip</b> gauge (#96/#89): when the served ChainSync catches up to our tip it calls
 * {@link ChainReader#onAwaitTip} (this connection is parked awaiting the next block) and {@link
 * ChainReader#onTipAvailable} when the wait ends, so the registry can report how many DISTINCT real
 * external peers are following us in real time — the sharpest retire-socat readiness signal.
 *
 * <p>It wraps the relay's shared served reader per connection, keyed by the same {@code peer} label
 * the {@link com.zw3rk.bean.network.protocols.relay.RelayServer} passes to its connect
 * callback (the real client IP on the proxied fan-out). Every other method — including the
 * event-driven {@link #awaitNextHeader} and the reorg-aware {@link #rollbackPoint} — is forwarded
 * verbatim to the delegate, so wrapping does not degrade the window's tip-follow latency or reorg
 * handling (the same discipline as {@link LoggingChainReader}).
 */
final class ParkTrackingChainReader implements ChainReader {

  private final ChainReader delegate;
  private final String peer;
  private final RelayPeerRegistry registry;

  ParkTrackingChainReader(ChainReader delegate, String peer, RelayPeerRegistry registry) {
    this.delegate = delegate;
    this.peer = peer;
    this.registry = registry;
  }

  @Override
  public void onAwaitTip() {
    registry.onParked(peer); // caught up to our tip, awaiting the next block
    delegate.onAwaitTip();
  }

  @Override
  public void onTipAvailable() {
    registry.onUnparked(peer); // the wait ended (chain grew / peer polled again / disconnected)
    delegate.onTipAvailable();
  }

  @Override
  public boolean servesCursor(Point cursor) {
    // DIFF-1: forward the on-chain check so the responder ends (not parks) on an un-serveable
    // cursor. Without this override the ChainReader identity default (true) would dispatch on THIS
    // decorator, hiding the window's real off-chain / non-archival state and re-opening the wedge.
    return delegate.servesCursor(cursor);
  }

  @Override
  public void onUnserveableCursor(Point cursor) {
    // DIFF-1 gauge split: this peer is ending on an un-serveable cursor — move it OUT of the
    // parked-at-tip set into a distinct parked-unserveable count, so a wedged-off-chain peer never
    // inflates the retire-socat readiness signal (`ext-parked`).
    registry.onUnserveable(peer);
    delegate.onUnserveableCursor(cursor);
  }

  // ---- everything else: forward verbatim so the window's behaviour is preserved ---------------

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
    // Forward so the event-driven (non-polling) tip wait is preserved through this decorator.
    return delegate.awaitNextHeader(cursor, timeout);
  }

  @Override
  public Optional<Point> rollbackPoint(Point cursor) {
    // Forward so reorg detection (RollBackward past a peer's cursor) survives the decorator.
    return delegate.rollbackPoint(cursor);
  }

  @Override
  public Optional<byte[]> block(Point point) {
    return delegate.block(point);
  }

  @Override
  public Optional<byte[]> peekBlock(Point point) {
    // DIFF-2: forward the BlockFetch preflight probe to the delegate's non-observing peek. Without
    // this override the ChainReader default (peekBlock -> block) dispatches on THIS decorator, so
    // the preflight would route ParkTrackingChainReader.block -> LoggingChainReader.block ->
    // diffusion.onPull — double-counting every served block and recording phantom pulls for ranges
    // refused mid-preflight, inflating the relay-diffusion CSV.
    return delegate.peekBlock(point);
  }

  @Override
  public List<byte[]> blockRange(Point from, Point to) {
    return delegate.blockRange(from, to);
  }

  @Override
  public void onServedForward(Point point) {
    delegate.onServedForward(point);
  }

  @Override
  public void onRequestNext() {
    delegate.onRequestNext();
  }
}
