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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The "serve-minimal" chain (design §3.2), like {@link EmptyChainReader}: a sentry holds no chain,
 * but because it negotiates InitiatorAndResponder, a peer it has hot may run <em>its</em>
 * ChainSync/BlockFetch initiators against the sentry's responders. Serving nothing at all would
 * leave those requests unanswered until the peer's response timeout fires and the (all-or-nothing)
 * mux tears the whole connection down — killing tx capture. So we run the real responders over this
 * reader, which answers <em>correctly</em>: no intersection and no next header (the ChainSync
 * server then holds the reply open with {@code MsgAwaitReply} — a valid "caught up, nothing new"
 * state); the only residual risk is the peer's governor demoting us for delivering no blocks, which
 * the agent measures.
 *
 * <p>Unlike {@link EmptyChainReader}, {@link #tip} does not hardcode {@code Tip(ORIGIN, 0)}: the
 * sentry sees every header its provider-backed outbound peers roll forward ({@link CaptureFollow}),
 * so we track the best (highest {@link Tip#blockNo}) one in the shared {@link CaptureState} (see
 * {@link CaptureState#observeTip}) and advertise it here — live, not a snapshot taken at
 * construction.
 *
 * <p><b>Semantics — read before wiring this into anything beyond tip-polling:</b> the advertised
 * tip is a <em>network-liveness / fork-visibility proxy</em>, not an adopted-chain tip. A sentry
 * follows many peers concurrently and sees every branch they offer, with no chain-selection rule of
 * its own ever running over these headers — so "highest blockNo ever seen" answers "is the network
 * alive, and roughly how high", never "what did the sentry's own chain settle on". For
 * authoritative fork detection prefer the relays (each follows exactly one chain) or the passive
 * {@code block_header_seen} oracle. This reader still serves NO blocks — a syncing peer gets {@code
 * MsgAwaitReply} after the tip — which is truthful and sufficient for tip-polling / liveness /
 * fork-scan tooling that only needs "how high has this sentry seen the network go".
 */
public final class BestSeenTipReader implements ChainReader {

  private final Supplier<Tip> bestTip;

  /** Advertise whatever {@code bestTip} currently returns, read fresh on every {@link #tip()}. */
  public BestSeenTipReader(Supplier<Tip> bestTip) {
    this.bestTip = bestTip;
  }

  /** Convenience constructor: advertise a sentry's shared {@link CaptureState#bestSeenTip()}. */
  public BestSeenTipReader(CaptureState state) {
    this(state::bestSeenTip);
  }

  @Override
  public Tip tip() {
    return bestTip.get();
  }

  @Override
  public Optional<Point> findIntersect(List<Point> points) {
    return Optional.empty();
  }

  @Override
  public Optional<ServedHeader> nextHeader(Point cursor) {
    return Optional.empty();
  }

  @Override
  public Optional<byte[]> block(Point point) {
    return Optional.empty();
  }
}
