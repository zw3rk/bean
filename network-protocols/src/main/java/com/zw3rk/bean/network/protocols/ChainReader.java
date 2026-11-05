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
package com.zw3rk.bean.network.protocols;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The read-only view of our chain that the relay servers serve from: ChainSync streams {@linkplain
 * #nextHeader headers} forward from a cursor, BlockFetch serves whole {@linkplain #block blocks}.
 * Decoupled from the storage layer (an adapter wires it over the ChainDB) so the protocol servers
 * stay free of a storage dependency.
 *
 * <p><b>Thread-safety:</b> Implementations <em>must</em> be thread-safe. The methods {@link #tip},
 * {@link #block}, and {@link #nextHeader} are called concurrently by different virtual threads
 * serving different peers, so any shared mutable state (e.g. a volatile tip cache) must use
 * appropriate synchronization.
 */
public interface ChainReader {

  /** Our current chain tip. */
  Tip tip();

  /** The latest of {@code points} that lies on our chain — the intersection. */
  Optional<Point> findIntersect(List<Point> points);

  /**
   * The header of the block immediately after {@code cursor} (or the first block when {@code
   * cursor} is the origin), with that block's point. Empty at the tip. The header bytes are the
   * verbatim era-tagged CBOR item ChainSync's RollForward carries.
   */
  Optional<ServedHeader> nextHeader(Point cursor);

  /** The whole block at {@code point}, for BlockFetch. */
  Optional<byte[]> block(Point point);

  /**
   * Non-observing availability/body lookup for BlockFetch preflight checks.
   *
   * <p>The default delegates to {@link #block}; telemetry decorators that record a peer pull from
   * {@code block(point)} must override this to avoid counting server-side range preflight reads as
   * wire-served pulls.
   */
  default Optional<byte[]> peekBlock(Point point) {
    return block(point);
  }

  /**
   * <b>Index probe</b>: the stored body size at {@code point}, or empty when we do not hold it
   * (N-BFPRE).
   *
   * <p>BlockFetch's range preflight needs two facts about each point — do we hold it, and how big
   * is it — to size a batch against its byte budget. Reading the body to learn either is pure
   * amplification: an unauthenticated ~70-byte {@code MsgRequestRange} bought thousands of full
   * body materialisations, and the answer to an over-budget range is {@code MsgNoBlocks} anyway. A
   * store-backed reader answers this from its heap index (the settled store already carries a body
   * length per entry) at zero I/O, exactly as {@code ChainDb.blockNumberOf} resolves a cursor
   * without materialising a block (PERF-6).
   *
   * <p>The default falls back to {@link #peekBlock}, which is correct — just not cheap — for a
   * simple or in-memory reader; a production diffusion path must override it.
   */
  default OptionalLong blockSize(Point point) {
    Optional<byte[]> body = peekBlock(point);
    return body.isEmpty() ? OptionalLong.empty() : OptionalLong.of(body.get().length);
  }

  /**
   * The point a peer whose cursor is {@code cursor} must be <b>rolled back</b> to, when {@code
   * cursor} is no longer on our current chain — i.e. a reorg/rollback dropped the block the peer
   * was synced to. Returns the deepest point of our <em>current</em> chain that is still an
   * ancestor of {@code cursor} (down to {@link Point#ORIGIN} in the worst case). Empty when {@code
   * cursor} is still on our chain (the common case — no rollback needed).
   *
   * <p>ChainSync's contract is that a roll <em>backward</em> must precede any roll forward onto a
   * new fork. {@link #nextHeader} alone cannot express this: it returns empty both at the tip and
   * for an off-chain cursor, so the {@code ChainSyncResponder} consults this method to tell the two
   * apart and emit a {@code MsgRollBackward} before resuming forward. The default returns empty —
   * correct for an append-only / static reader that never reorgs; an event-driven store-backed
   * reader (e.g. the relay's {@code ChainDbChainReader}) overrides it so a local follower
   * (LocalChainSync) and an N2N peer both track our reorgs.
   */
  default Optional<Point> rollbackPoint(Point cursor) {
    return Optional.empty();
  }

  /**
   * Whether {@code cursor} is still a point on our <em>current</em> chain — the disambiguator the
   * {@code ChainSyncResponder} needs when {@link #nextHeader} returns empty (DIFF-1). An empty
   * {@code nextHeader} has two very different meanings that {@code nextHeader} alone cannot tell
   * apart: (a) the cursor is <b>at our tip</b> (on chain, its successor simply has not been
   * produced yet) — a legitimate MustReply park, hold the reply open; or (b) the cursor is
   * <b>un-serveable</b> — off our chain with no rollback we can offer (an origin cursor on a
   * non-archival window that no longer holds genesis, or a cursor that fell off the back of / was
   * re-anchored past the window). Case (b) has no protocol exit: a ChainSync client never
   * re-intersects mid-stream, so parking there wedges the peer forever, holding its slot and
   * poisoning the parked-at-tip gauge. The responder consults this to END on case (b) instead — the
   * mux collapse forces an honest peer to reconnect and re-intersect.
   *
   * <p>The default returns {@code true} (serveable — park), which is correct for an append-only /
   * static reader that never strands a cursor (it retains all served history and never re-anchors
   * past a peer). A bounded, non-archival reader (the relay's {@code WindowedChainReader})
   * overrides it to report {@code false} for the three off-chain cases above.
   */
  default boolean servesCursor(Point cursor) {
    return true;
  }

  /**
   * Notification that {@link #servesCursor} was {@code false} for {@code cursor} and the responder
   * is ENDING for that peer (DIFF-1) — an un-serveable cursor the peer must reconnect to recover
   * from. The default is a no-op; the relay's park-tracking decorator overrides it to move the peer
   * out of the parked-at-tip gauge into a distinct parked-unserveable count, so a wedged-off-chain
   * peer never inflates the retire-socat readiness signal.
   */
  default void onUnserveableCursor(Point cursor) {}

  /**
   * Notification that the header at {@code point} was just rolled forward to a peer over ChainSync
   * (an <em>announce</em>). Called only by the ChainSync server when it sends a {@code
   * MsgRollForward} — never by BlockFetch's internal cursor walk — so it is an unambiguous announce
   * for both the tip-follow and the catch-up serve paths. The default is a no-op; a
   * diffusion-observing decorator overrides it to time forge→announce.
   *
   * <p>The responder calls {@link #onServedForward(Point, boolean)}. This one-arg form stays so an
   * existing override still sees the point; it does not carry the blocking flag.
   */
  default void onServedForward(Point point) {}

  /**
   * As {@link #onServedForward(Point)}, with {@code blockingRead} true only when the header was
   * taken from {@link #awaitNextHeader} after {@code AwaitReply}. An immediate {@code nextHeader}
   * passes false. The default forwards to the one-arg method so an existing override still sees
   * the point. A wrapper that serves another reader must override this form and pass the flag
   * inward: forwarding only the point drops a parked serve into {@code blockingRead: false}, and
   * locli then ignores the announce. {@code MsgRollBackward} does not call this.
   */
  default void onServedForward(Point point, boolean blockingRead) {
    onServedForward(point);
  }

  /**
   * Notification that the peer sent a ChainSync {@code RequestNext} — its <em>poll cadence</em>.
   * Called by the ChainSync server once per RequestNext, <em>before</em> it is answered, so it
   * covers every request including the post-intersect rollback (which serves no header, so {@link
   * #onServedForward} would miss it). The default is a no-op; a consumer-observing decorator
   * overrides it to record how often a consumer pulls (consumer observability, #48). Distinct from
   * {@link #onServedForward}: this fires per <em>request</em>, that per header actually <em>served
   * forward</em>.
   */
  default void onRequestNext() {}

  /**
   * Notification that the peer has caught up to our tip and the ChainSync server is now <em>parked
   * waiting</em> for our chain to grow (it has sent {@code AwaitReply} and is blocked). Paired with
   * {@link #onTipAvailable}, which fires when the wait ends (the chain grew and we are about to
   * roll forward, or the peer disconnected). The default is a no-op; a consumer-observing decorator
   * marks the consumer "ready at our tip" between the two — the forge-time readiness signal (#48).
   */
  default void onAwaitTip() {}

  /** The {@link #onAwaitTip} wait ended (chain grew, or the peer disconnected). Default no-op. */
  default void onTipAvailable() {}

  /**
   * Fallback poll cadence for the default {@link #awaitNextHeader} (event-driven readers override).
   */
  long AWAIT_POLL_FALLBACK_MILLIS = 25;

  /**
   * Block until a header strictly after {@code cursor} is available, or {@code timeout} elapses;
   * returns it (as {@link #nextHeader}) or empty on timeout. The ChainSync server uses this to hold
   * a reply open once a peer has caught up to our tip: an <b>event-driven</b> implementation (the
   * {@code ChainDbChainReader}) wakes the instant the chain grows, so a freshly forged block is
   * rolled forward to that peer with no polling delay — which directly shrinks the window in which
   * a competing block can win the height race.
   *
   * <p>The default polls {@link #nextHeader} every {@link #AWAIT_POLL_FALLBACK_MILLIS} ms —
   * correct, but adds up to that much latency; it exists so simple/in-memory readers need not
   * implement waiting. Production diffusion paths must use an event-driven override.
   */
  default Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    while (true) {
      Optional<ServedHeader> header = nextHeader(cursor);
      if (header.isPresent()) {
        return header;
      }
      if (System.nanoTime() >= deadlineNanos) {
        return Optional.empty();
      }
      try {
        Thread.sleep(AWAIT_POLL_FALLBACK_MILLIS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return Optional.empty();
      }
    }
  }

  /**
   * The blocks of the inclusive range {@code [from, to]}, in chain order, for a BlockFetch batch.
   * Empty if {@code from} is not on our chain. The default walks forward with {@link #nextHeader}
   * from {@code from} to {@code to} (or the tip); an adapter may override it with a direct store
   * scan.
   *
   * <p>Returns an empty list unless the whole requested range is contiguous and every point has a
   * body. This keeps default readers from advertising a successful sparse BlockFetch-style range.
   */
  default List<byte[]> blockRange(Point from, Point to) {
    List<byte[]> batch = new ArrayList<>();
    Optional<byte[]> first = block(from);
    if (first.isEmpty()) {
      return batch; // range start not on our chain
    }
    batch.add(first.get());
    Point cursor = from;
    while (!cursor.equals(to)) {
      Optional<ServedHeader> next = nextHeader(cursor);
      if (next.isEmpty()) {
        return List.of(); // ran off the tip before reaching `to`
      }
      cursor = next.get().point();
      Optional<byte[]> body = block(cursor);
      if (body.isEmpty()) {
        return List.of(); // header was reachable but the body is missing: sparse range
      }
      batch.add(body.get());
    }
    return batch;
  }

  /**
   * A header served by ChainSync: the block's point and its raw header item.
   *
   * <p>The {@code header} byte[] is defensively copied on construction; the {@link #header()}
   * accessor returns the internal reference (do not mutate it).
   */
  record ServedHeader(Point point, byte[] header) {
    public ServedHeader {
      header = header.clone();
    }
  }
}
