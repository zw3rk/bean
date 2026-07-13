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
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.ConsumerRegistry;
import com.zw3rk.bean.node.DiffusionObserver;
import com.zw3rk.bean.node.DiffusionPath;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * A {@link ChainReader} decorator that makes <b>block diffusion observable</b>: it logs when a peer
 * <em>pulls our blocks</em> over BlockFetch — the concrete signal that a block we forged is
 * reaching the network. Wrapped per-connection around the real reader on both serve paths (the
 * inbound {@link RelayServer} and the outbound duplex {@link N2nResponders}), so the node log
 * shows, per peer, whether and how far it is syncing our chain. Without this the only diffusion
 * evidence is indirect (does a forged block later appear on the canonical chain?), and an inbound
 * peer that fails could go unnoticed.
 *
 * <p>BlockFetch is pull-based: a peer that wants our chain calls {@link #block}/{@link
 * #blockRange}; a peer that never promotes us to "hot" never does, so silence here is itself the
 * diagnosis. To avoid drowning the log during a peer's bulk catch-up, it logs the peer's
 * <em>first</em> fetch and then at most once per {@link #LOG_INTERVAL_MS}, always carrying the
 * running count and the latest slot served (a latest slot at the chain tip = our freshly forged
 * block being diffused). The delegate's own {@code blockRange} is used (preserving any optimised
 * store scan); only the observation is added.
 */
public final class LoggingChainReader implements ChainReader {

  /** Minimum spacing between progress lines for one peer (the first fetch always logs). */
  private static final long LOG_INTERVAL_MS = 15_000;

  // A1: the diffusion serve path this reader wraps. Defaults to a direct-peer path (SOCAT_INBOUND):
  // the diffusion-carrying wiring today is the inbound RelayServer + the outbound duplex, both of
  // which feed the legacy direct-peer columns. A caller wrapping the producer→relay upstream serve
  // passes DiffusionPath.RELAY_EGRESS so the tracker attributes it to the relay columns instead.
  private static final DiffusionPath DEFAULT_PATH = DiffusionPath.SOCAT_INBOUND;

  private final ChainReader delegate;
  private final String peer;
  private final Consumer<String> log;
  private final DiffusionObserver diffusion;
  private final DiffusionPath path;
  // Consumer observability (#48): when present, the ChainReader hooks (fired by ChainSyncResponder)
  // become per-consumer updates keyed by `peer` — the connection/session id, NOT the source IP
  // (every reverse-SSH-tunnelled peer looks like 127.0.0.1). The connection lifecycle
  // (register/unregister) is driven by the wiring root; this only reports activity. Empty ⇒ no
  // registry wired (the sentry / pre-#48 callers), so the hooks are cheap no-ops.
  private final Optional<ConsumerRegistry> consumers;
  private final AtomicLong served = new AtomicLong();
  private final AtomicLong lastLogMs = new AtomicLong();

  /** Log block-fetch activity by {@code peer} to stdout (no diffusion timing). */
  public LoggingChainReader(ChainReader delegate, String peer) {
    this(
        delegate,
        peer,
        System.out::println,
        DiffusionObserver.NOOP,
        Optional.empty(),
        DEFAULT_PATH);
  }

  /** As above, plus a {@link DiffusionObserver} fed forge-relative announce/pull timings. */
  public LoggingChainReader(ChainReader delegate, String peer, DiffusionObserver diffusion) {
    this(delegate, peer, System.out::println, diffusion, Optional.empty(), DEFAULT_PATH);
  }

  /**
   * A1: as above, but tags every announce/pull with an explicit {@link DiffusionPath} — use {@link
   * DiffusionPath#RELAY_EGRESS} when wrapping the producer→fly-relay upstream serve so the tracker
   * attributes it to the {@code relay_announce_ms}/{@code relay_n_pulls} columns.
   */
  public LoggingChainReader(
      ChainReader delegate, String peer, DiffusionObserver diffusion, DiffusionPath path) {
    this(delegate, peer, System.out::println, diffusion, Optional.empty(), path);
  }

  /**
   * As above, plus a {@link ConsumerRegistry}: the per-connection reader drives the consumer's
   * RequestNext cadence, park-at-tip and blocks-served into the registry (consumer observability,
   * #48), in addition to the diffusion timing.
   */
  public LoggingChainReader(
      ChainReader delegate, String peer, DiffusionObserver diffusion, ConsumerRegistry consumers) {
    this(delegate, peer, System.out::println, diffusion, Optional.of(consumers), DEFAULT_PATH);
  }

  /** A1: registry-wired reader with an explicit serve {@link DiffusionPath}. */
  public LoggingChainReader(
      ChainReader delegate,
      String peer,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers,
      DiffusionPath path) {
    this(delegate, peer, System.out::println, diffusion, Optional.of(consumers), path);
  }

  /** As above, with an injectable log sink (for tests). */
  LoggingChainReader(ChainReader delegate, String peer, Consumer<String> log) {
    this(delegate, peer, log, DiffusionObserver.NOOP, Optional.empty(), DEFAULT_PATH);
  }

  LoggingChainReader(
      ChainReader delegate, String peer, Consumer<String> log, DiffusionObserver diffusion) {
    this(delegate, peer, log, diffusion, Optional.empty(), DEFAULT_PATH);
  }

  /** Test seam: injectable log sink, diffusion observer, and consumer registry. */
  LoggingChainReader(
      ChainReader delegate,
      String peer,
      Consumer<String> log,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers) {
    this(delegate, peer, log, diffusion, Optional.of(consumers), DEFAULT_PATH);
  }

  private LoggingChainReader(
      ChainReader delegate,
      String peer,
      Consumer<String> log,
      DiffusionObserver diffusion,
      Optional<ConsumerRegistry> consumers,
      DiffusionPath path) {
    this.delegate = delegate;
    this.peer = peer;
    this.log = log;
    this.diffusion = diffusion;
    this.consumers = consumers;
    this.path = path;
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
  public Optional<ServedHeader> awaitNextHeader(Point cursor, java.time.Duration timeout) {
    // Forward to the delegate so the event-driven (non-polling) wait is preserved through this
    // logging decorator — otherwise the wrapper would silently fall back to the polling default.
    return delegate.awaitNextHeader(cursor, timeout);
  }

  @Override
  public Optional<Point> rollbackPoint(Point cursor) {
    // Forward so reorg detection (RollBackward on a fork past a peer's cursor) is preserved through
    // this decorator — otherwise the wrapper would fall back to the empty default and a wrapped
    // reader would never roll a peer back over a reorg.
    return delegate.rollbackPoint(cursor);
  }

  @Override
  public boolean servesCursor(Point cursor) {
    // DIFF-1: forward so the responder consults the real window's on-chain check (not the identity
    // default) to distinguish an at-tip park from an un-serveable cursor.
    return delegate.servesCursor(cursor);
  }

  @Override
  public void onUnserveableCursor(Point cursor) {
    delegate.onUnserveableCursor(cursor);
  }

  @Override
  public void onServedForward(Point point) {
    // Diffusion announce (#59): the ChainSync server calls this for every RollForward — tip-follow
    // AND catch-up — and never BlockFetch's cursor walk, so it captures the forge→announce for any
    // peer we serve the header to, not only a tip-waiting one (the prior awaitNextHeader-only
    // hook).
    diffusion.onAnnounce(
        point.hash(), point.slotNo(), peer, path); // A1: tagged with the serve path
    // #48 step 5: also record the announce against this consumer so a later pull of the same slot
    // yields a per-consumer announce→pull latency.
    consumers.ifPresent(c -> c.markAnnounced(peer, point.slotNo()));
  }

  @Override
  public void onRequestNext() {
    // Consumer observability (#48): this peer just polled us for the next header — record its
    // cadence keyed by the connection id. Fires for every RequestNext (incl. the rollback one).
    consumers.ifPresent(c -> c.markRequestNext(peer));
  }

  @Override
  public void onAwaitTip() {
    // The peer has caught up to our tip and is parked waiting for our chain to grow — it is "ready"
    // to receive a block we forge the instant we forge it. The forge-time readiness signal (#48).
    consumers.ifPresent(c -> c.setParked(peer, true));
  }

  @Override
  public void onTipAvailable() {
    // The wait ended (chain grew / peer disconnected) — no longer parked.
    consumers.ifPresent(c -> c.setParked(peer, false));
  }

  @Override
  public Optional<byte[]> block(Point point) {
    Optional<byte[]> b = delegate.block(point);
    if (b.isPresent()) {
      note(1, point.slotNo());
      // Diffusion pull: BlockFetchServer serves each block via block(point), so this fires once
      // per block a peer pulls, carrying that block's exact hash.
      diffusion.onPull(point.hash(), point.slotNo(), peer, path); // A1: tagged with the serve path
    }
    return b;
  }

  @Override
  public Optional<byte[]> peekBlock(Point point) {
    return delegate.peekBlock(point);
  }

  @Override
  public List<byte[]> blockRange(Point from, Point to) {
    List<byte[]> blocks =
        delegate.blockRange(from, to); // keep the delegate's (possibly optimised) scan
    if (!blocks.isEmpty()) {
      note(blocks.size(), to.slotNo());
      observeRangePulls(blocks);
    }
    return blocks;
  }

  private void observeRangePulls(List<byte[]> blocks) {
    for (byte[] block : blocks) {
      try {
        BlockView view = BlockView.decode(block);
        if (view.isParsed()) {
          diffusion.onPull(view.headerHash(), view.header().slot(), peer, path);
        }
      } catch (RuntimeException ignored) {
        // LoggingChainReader is telemetry-only. A malformed or not-yet-parsed range block should
        // not turn a successful BlockFetch serve into a failed serve; exact per-block pulls are
        // emitted when BlockView can recover the point from the bytes.
      }
    }
  }

  /**
   * Record {@code count} blocks served (latest at {@code latestSlot}); log the first + throttled.
   */
  private void note(int count, long latestSlot) {
    // Consumer observability (#48): attribute the blocks served to this consumer (keyed by the
    // connection id), carrying the latest slot — a latest slot at our tip means it pulled a freshly
    // forged block.
    consumers.ifPresent(c -> c.recordServed(peer, latestSlot, count));
    long total = served.addAndGet(count);
    long now = System.currentTimeMillis();
    long last = lastLogMs.get();
    boolean first = total == count; // served went 0 → count on this peer's first fetch
    if (first || (now - last >= LOG_INTERVAL_MS && lastLogMs.compareAndSet(last, now))) {
      if (first) {
        lastLogMs.set(now);
      }
      log.accept(
          String.format(
              "📤 [diffuse] %s is pulling our chain — %d block(s) served, latest at slot %d",
              peer, total, latestSlot));
    }
  }
}
