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
package com.zw3rk.bean.network.protocols.blockfetch;

import static com.zw3rk.bean.network.protocols.OwnerCallbackFailure.owner;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.OwnerCallbackFailure;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Responder side of BlockFetch (we serve blocks to a peer, acting as a relay). For each
 * requestRange we look the inclusive range up in the {@link ChainReader} and stream it back as a
 * batch (startBatch, a block per entry, batchDone), or reply noBlocks when the range start is not
 * on our chain.
 *
 * <p>Run {@link #run} on its own (virtual) thread; it returns when the peer says it is done or the
 * channel closes.
 */
public final class BlockFetchServer implements Responders.Restartable {

  private static final System.Logger LOG = System.getLogger(BlockFetchServer.class.getName());

  /** Public responder guardrail: large catch-up clients must request multiple bounded ranges. */
  public static final int DEFAULT_MAX_RANGE_BLOCKS = 4096;

  /**
   * FAD-14 responder egress guardrail: a single BlockFetch batch must fit inside this body-byte
   * budget. Mux now frames large messages one SDU at a time, but a public peer can still multiply
   * large range replies across slow connections; keeping one response below this cap limits
   * per-peer in-flight block body pressure while still allowing clients to catch up through
   * multiple ranges.
   */
  public static final long DEFAULT_MAX_RANGE_BYTES = 8L * 1024L * 1024L;

  /**
   * NET-16: sustained per-peer serve rate (bytes/s). Back-to-back 8 MiB batches at line rate let
   * one unauthenticated peer drive unbounded disk reads and egress; pacing bounds that while
   * keeping honest catch-up functional (two full batches burst immediately, then this rate). Retune
   * with {@code -Dcardano.bean.blockfetch.maxBytesPerSec=<n>}; the constructor overload takes
   * precedence for tests.
   */
  public static final long DEFAULT_MAX_SERVE_BYTES_PER_SEC = 8L * 1024L * 1024L;

  /**
   * NET-16: per-peer burst budget (bytes) before pacing applies. Two full batches, so a short
   * catch-up exchanges at line rate and only a sustained bulk pull is paced. Retune with {@code
   * -Dcardano.bean.blockfetch.maxBurstBytes=<n>}.
   */
  public static final long DEFAULT_MAX_BURST_BYTES = 2L * DEFAULT_MAX_RANGE_BYTES;

  private static long sysLong(String key, long fallback) {
    try {
      return Long.getLong(key, fallback);
    } catch (SecurityException e) {
      return fallback;
    }
  }

  private final MuxChannel channel;
  private final ChainReader reader;
  private final String peer; // the connection label, for attributing a violation
  private final ProtocolViolationLog violations;
  private final int maxRangeBlocks;
  private final long maxRangeBytes;
  private final ByteRateLimiter rateLimiter;

  /**
   * Hears one block immediately before it is handed to the mux. {@code MsgNoBlocks}, a cap refusal,
   * {@code StartBatch}, and {@code BatchDone} are not block sends and do not call this.
   */
  public interface SendObserver {
    SendObserver NOOP = new SendObserver() {};

    /**
     * Immediately before {@code channel.send} of one block. A null hash means genesis and is
     * rendered later as {@code GenesisHash}. Do not mutate {@code blockHash}.
     */
    default void sendingBlock(byte[] blockHash) {}
  }

  /**
   * Send-started listener for this connection. Default {@link SendObserver#NOOP}. Not consulted
   * from {@link BlockFetchSendObservers}; only the two production N2N constructors pass that in.
   */
  private volatile SendObserver sendObserver = SendObserver.NOOP;

  /**
   * NET5-4: minimum gap between repeated CapExceeded INFO logs for this connection. A peer
   * flooding over-cap ranges must not fill the logs at one INFO per ~70-byte request.
   */
  private static final long CAP_EXCEEDED_LOG_INTERVAL_NANOS = 30_000_000_000L;

  /** Last {@link System#nanoTime} a CapExceeded refusal was logged (see above). */
  private long lastCapExceededLogNanos = Long.MIN_VALUE;

  public BlockFetchServer(MuxChannel channel, ChainReader reader) {
    this(channel, reader, "?", ProtocolViolationLog.shared());
  }

  /**
   * As above, attributing any peer protocol violation to {@code peer} and routing it through {@code
   * violations} (so a malformed / out-of-protocol BlockFetch request from this peer is logged with
   * its identity and counted).
   */
  public BlockFetchServer(
      MuxChannel channel, ChainReader reader, String peer, ProtocolViolationLog violations) {
    this(channel, reader, peer, violations, DEFAULT_MAX_RANGE_BLOCKS);
  }

  /**
   * As the peer-attributed constructor, with a send-started observer. Existing constructors pass
   * {@link SendObserver#NOOP}. The callback runs immediately before {@code channel.send} of each
   * block: upstream traces before {@code SendMsgBlock} returns, and the remaining skew is the
   * encode inside {@code send} plus the time from the callback until the bytes leave the bearer.
   */
  public BlockFetchServer(
      MuxChannel channel,
      ChainReader reader,
      String peer,
      ProtocolViolationLog violations,
      SendObserver sendObserver) {
    this(channel, reader, peer, violations);
    this.sendObserver = sendObserver == null ? SendObserver.NOOP : sendObserver;
  }

  /** Replace the send observer. {@code null} restores {@link SendObserver#NOOP}. */
  public void setSendObserver(SendObserver sendObserver) {
    this.sendObserver = sendObserver == null ? SendObserver.NOOP : sendObserver;
  }

  /**
   * The hash passed to {@link SendObserver#sendingBlock}. Null means genesis (origin, or an empty
   * hash), which the trace renders as {@code GenesisHash}.
   */
  static byte[] traceHash(Point point) {
    if (point == null || point.isOrigin() || point.hash().length == 0) {
      return null;
    }
    return point.hash();
  }

  public BlockFetchServer(
      MuxChannel channel,
      ChainReader reader,
      String peer,
      ProtocolViolationLog violations,
      int maxRangeBlocks) {
    this(channel, reader, peer, violations, maxRangeBlocks, DEFAULT_MAX_RANGE_BYTES);
  }

  public BlockFetchServer(
      MuxChannel channel,
      ChainReader reader,
      String peer,
      ProtocolViolationLog violations,
      int maxRangeBlocks,
      long maxRangeBytes) {
    if (maxRangeBlocks < 1) {
      throw new IllegalArgumentException("maxRangeBlocks must be positive");
    }
    if (maxRangeBytes < 1) {
      throw new IllegalArgumentException("maxRangeBytes must be positive");
    }
    this(
        channel,
        reader,
        peer,
        violations,
        maxRangeBlocks,
        maxRangeBytes,
        new ByteRateLimiter(
            sysLong("cardano.bean.blockfetch.maxBurstBytes", DEFAULT_MAX_BURST_BYTES),
            sysLong("cardano.bean.blockfetch.maxBytesPerSec", DEFAULT_MAX_SERVE_BYTES_PER_SEC),
            System::nanoTime));
  }

  /**
   * As above with an explicit serve-rate limiter (one instance paces one connection). Tests inject
   * a limiter over a manual clock to assert pacing without real sleeping.
   */
  BlockFetchServer(
      MuxChannel channel,
      ChainReader reader,
      String peer,
      ProtocolViolationLog violations,
      int maxRangeBlocks,
      long maxRangeBytes,
      ByteRateLimiter rateLimiter) {
    if (maxRangeBlocks < 1) {
      throw new IllegalArgumentException("maxRangeBlocks must be positive");
    }
    if (maxRangeBytes < 1) {
      throw new IllegalArgumentException("maxRangeBytes must be positive");
    }
    this.channel = channel;
    this.reader = reader;
    this.peer = peer;
    this.violations = violations;
    this.maxRangeBlocks = maxRangeBlocks;
    this.maxRangeBytes = maxRangeBytes;
    this.rateLimiter = rateLimiter;
  }

  private volatile boolean endedCleanly;

  /** Whether the last {@link #run} ended on the peer's {@code MsgClientDone}. */
  @Override
  public boolean endedCleanly() {
    return endedCleanly;
  }

  /**
   * Serve this connection across clean mini-protocol restarts. Reuse the responder so ClientDone
   * cannot replenish its byte budget or reset its refusal-log throttle; {@link #run} resets only
   * the protocol termination flag.
   */
  public void runRestartingOnCleanExit() {
    Responders.runRestartingOnCleanExit(channel, peer, "block-fetch", () -> this);
  }

  /** Serve range requests until the peer is done or the channel closes. */
  @Override
  public void run() {
    endedCleanly = false;
    try {
      while (true) {
        BlockFetchRequest request = channel.receive(BlockFetch::decodeRequest);
        switch (request) {
          case BlockFetchRequest.ClientDone ignored -> {
            endedCleanly = true; // upstream restarts the responder on a clean termination
            return;
          }
          case BlockFetchRequest.RequestRange range -> serveRange(range);
        }
      }
    } catch (MuxException disconnected) {
      // peer disconnected / channel closed (also a send after the peer left) — expected, quiet
    } catch (OwnerCallbackFailure ownerFailure) {
      // The owner capability (our chain store) failed. End this responder — we cannot serve
      // anything — but do not attribute it to the peer, and do NOT stay silent about it (N-MED-03:
      // this used to be a catch with a comment and nothing else, so a storage/disk failure surfaced
      // to the peer as a bare EOF and the operator got no alert).
      Throwable cause = ownerFailure.getCause();
      // WS81 item 3: a storage failure is node-wide even on a peer's thread (upstream
      // consensusRethrowPolicy, Node/RethrowPolicy.hs:55-90): it halts the node.
      NodeFatal.failIfNodeWide("block-fetch server for " + peer, cause);
      LOG.log(
          System.Logger.Level.WARNING,
          "block-fetch: the chain store rejected a callback while serving "
              + peer
              + " — this is OUR fault, not the peer's ("
              + (cause == null ? ownerFailure.toString() : cause.toString())
              + "); ending this block-fetch responder.");
    } catch (BodyDisappearedAfterPreflight localReorg) {
      // The range was complete during preflight, but our local chain rolled back before the body
      // stream read it. End this now-invalid batch without charging the requesting peer.
      // HC55: upstream throws BlockGCed here, which surfaces through the mini-protocol driver
      // (ouroboros-consensus 0ce94ef21 MiniProtocol/BlockFetch/Server.hs:144-146). Say so: one
      // WARNING naming the peer and the point, and a counter, so a truncated batch is never
      // indistinguishable from a peer violation or a store fault. The wire behaviour is unchanged.
      long count = BODY_DISAPPEARED.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          "block-fetch: a local rollback removed "
              + localReorg.point
              + " mid-batch while serving "
              + peer
              + "; batch truncated, responder ended (our chain moved, not the peer's fault; "
              + count
              + " since start)");
    } catch (RuntimeException violation) {
      // F1: malformed / out-of-protocol request from the untrusted peer — end cleanly (MUX-W2),
      // attributing the violation to the peer so it is logged + counted (peer de-peerable).
      Responders.endOnViolation(violations, peer, "block-fetch", violation);
    }
  }

  /**
   * NET5-4: the synthetic serve cost of a refused range that walked {@code headersWalked} headers
   * in preflight: 1 KiB per walked header, floored at 1 KiB so even a zero-walk refusal pays.
   */
  static long refusedCost(long headersWalked) {
    return Math.max(1024L, headersWalked * 1024L);
  }

  /**
   * NET5-4: whether a CapExceeded refusal may log at {@code nowNanos}, throttling repeats to one
   * INFO per {@link #CAP_EXCEEDED_LOG_INTERVAL_NANOS} per connection. Package-private for
   * unit testing.
   */
  boolean capExceededLogDue(long nowNanos) {
    if (lastCapExceededLogNanos == Long.MIN_VALUE
        || nowNanos - lastCapExceededLogNanos >= CAP_EXCEEDED_LOG_INTERVAL_NANOS) {
      lastCapExceededLogNanos = nowNanos;
      return true;
    }
    return false;
  }

  /**
   * NET-16: sleep the bucket's required wait for this batch's bytes. Interrupt ends the responder
   * (the peer went away mid-pace); anything else propagates to the violation path.
   */
  private void paceFor(long bodyBytes) {
    long waitNanos = rateLimiter.reserve(bodyBytes);
    if (waitNanos <= 0) {
      return;
    }
    LOG.log(
        System.Logger.Level.DEBUG,
        "block-fetch: pacing "
            + peer
            + " for "
            + (waitNanos / 1_000_000L)
            + " ms ("
            + bodyBytes
            + " bytes over the per-peer serve rate)");
    try {
      Thread.sleep(waitNanos / 1_000_000L, (int) (waitNanos % 1_000_000L));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new MuxException("block-fetch pace interrupted for " + peer);
    }
  }

  private void serveRange(BlockFetchRequest.RequestRange range) {
    switch (preflight(range)) {
      case RangePreflight.NotOnChain notOnChain -> {
        // NET5-4: a refused range still pays for the headers preflight walked, so pipelined
        // failing requests cannot walk the chain for free.
        paceFor(refusedCost(notOnChain.headersWalked()));
        channel.send(BlockFetch.noBlocks());
      }
      case RangePreflight.CapExceeded cap -> {
        paceFor(refusedCost(cap.headersWalked()));
        // DIFF-9: we HOLD this range but it exceeds a responder cap (block count / byte budget), so
        // per spec we still answer MsgNoBlocks — one batch cannot carry it — yet we log it
        // DISTINCTLY
        // from a genuine don't-have, so an over-large bulk-sync request is not silently conflated
        // with "not on our chain". Honest ouroboros clients stay well within the caps; a client
        // that
        // trips this must split its request into smaller ranges.
        // NET5-4: throttle repeats to one INFO per interval — a peer flooding over-cap ranges
        // must not fill the logs at one line per ~70-byte request.
        if (capExceededLogDue(System.nanoTime())) {
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "📦 block-fetch: %s requested a held range over the responder cap (%s) — replying"
                      + " MsgNoBlocks; the client must split it into smaller ranges",
                  peer, cap.detail()));
        }
        channel.send(BlockFetch.noBlocks());
      }
      case RangePreflight.Serve serve -> {
        // NET-16: pace sustained bulk serving per peer. A ~70-byte RequestRange must not elicit
        // unbounded 8 MiB batches at line rate; pacing (sleeping) rather than refusing keeps
        // honest catch-up correct — the client still gets every block, just at the bounded rate.
        paceFor(serve.bodyBytes());
        channel.send(BlockFetch.startBatch());
        for (Point point : serve.points()) {
          byte[] block =
              owner(() -> reader.block(point))
                  .orElseThrow(() -> new BodyDisappearedAfterPreflight(point));
          // Egress guard: re-frame a non-segregated Dijkstra body's tx array to the canonical
          // framing so bean never forwards an indefinite-corrupted body (one byte short of its
          // header's committed hash) downstream. A no-op for Conway / segregated /
          // already-canonical
          // blocks (bean's own forges). See DijkstraNonSegregatedBody.
          // Send-started: the callback is before channel.send, matching upstream's trace before
          // SendMsgBlock returns. The remaining skew is the encode inside send plus the time from
          // this call until the bytes leave. NoBlocks, a cap refusal, StartBatch, and BatchDone
          // are not block sends.
          byte[] canonical = BlockView.canonicalBareBlock(block);
          sendObserver.sendingBlock(traceHash(point));
          channel.send(BlockFetch.block(canonical));
        }
        channel.send(BlockFetch.batchDone());
      }
    }
  }

  /**
   * DIFF-9: preflight a range request, distinguishing a range we cannot serve because it is not
   * (fully) on our chain from one we HOLD but that exceeds a responder cap. Both still go on the
   * wire as MsgNoBlocks (see {@link #serveRange}); the distinction exists so an over-large request
   * can be logged rather than silently conflated with a genuine don't-have. Package-private so the
   * classification is unit-tested directly.
   */
  RangePreflight preflight(BlockFetchRequest.RequestRange range) {
    if (range.from().isOrigin()
        || range.to().isOrigin()
        || range.to().slotNo() < range.from().slotNo()) {
      return new RangePreflight.NotOnChain(0);
    }
    // N-BFPRE, phase 1 — THE COUNT CAP IS DECIDED FROM HEADERS ALONE.
    //
    // This walk used to interleave a peekBlock with every nextHeader, and peekBlock has no
    // production override: ChainReader's default delegates to block(point), a full body read from
    // the store. So a ~70-byte MsgRequestRange naming an over-cap range bought up to maxRangeBlocks
    // body materialisations before the responder answered MsgNoBlocks — unauthenticated,
    // unthrottled, and entirely wasted, since an over-cap range is refused whatever the bodies say.
    // Walking headers first makes refusing free: nothing about the count decision needs a body, or
    // even an index probe.
    List<Point> points = new ArrayList<>();
    Point cursor = range.from();
    points.add(cursor);
    while (!cursor.equals(range.to())) {
      if (points.size() >= maxRangeBlocks) {
        return new RangePreflight.CapExceeded(
            "range exceeds the " + maxRangeBlocks + "-block cap", points.size());
      }
      Point previous = cursor;
      Optional<ChainReader.ServedHeader> next = owner(() -> reader.nextHeader(previous));
      if (next.isEmpty()) {
        // Either `from` is not on our chain at all (the first iteration) or the range runs off our
        // tip before reaching `to` — both a genuine don't-have.
        return new RangePreflight.NotOnChain(points.size());
      }
      cursor = next.get().point();
      if (cursor.slotNo() > range.to().slotNo()) {
        return new RangePreflight.NotOnChain(
            points.size()); // walked past `to`: it is not a descendant of `from`
      }
      points.add(cursor);
    }
    // N-BFPRE, phase 2 — the byte budget over INDEX PROBES, not body reads. blockSize answers "do
    // we hold it, and how big is it" from the store's heap index at zero I/O
    // (ChainReader#blockSize),
    // so an in-cap range is sized without reading a single body that serveRange is about to read
    // anyway. The probe stops at the first point that busts the budget.
    long bodyBytes = 0;
    for (Point point : points) {
      OptionalLong size = owner(() -> reader.blockSize(point));
      if (size.isEmpty()) {
        return new RangePreflight.NotOnChain(
            points.size()); // a hole in a range whose headers are contiguous
      }
      bodyBytes += size.getAsLong();
      if (bodyBytes > maxRangeBytes) {
        return new RangePreflight.CapExceeded(
            (points.size() == 1 ? "first block " : "range body total ")
                + bodyBytes
                + "B exceeds the "
                + maxRangeBytes
                + "B batch byte budget",
            points.size());
      }
    }
    // `points` is built fresh in this method and only iterated by the Serve consumer, so hand it
    // over directly instead of copying it into an unmodifiable wrapper first.
    return new RangePreflight.Serve(points, bodyBytes);
  }

  /**
   * DIFF-9: the classified outcome of preflighting a BlockFetch range. {@link Serve} streams; both
   * {@link NotOnChain} and {@link CapExceeded} answer MsgNoBlocks on the wire, but the latter is
   * logged distinctly (we hold the blocks; the range is merely too big for one batch).
   */
  sealed interface RangePreflight {
    /**
     * The full contiguous range is held and within caps — stream these points, whose bodies total
     * {@code bodyBytes} (summed from index probes during preflight, no body read).
     */
    record Serve(List<Point> points, long bodyBytes) implements RangePreflight {}

    /**
     * The range (or a body within it) is not on our chain — a genuine MsgNoBlocks. {@code
     * headersWalked} is how many headers preflight inspected before giving up, charged to {@code
     * paceFor} by the NET5-4 refusal pacing.
     */
    record NotOnChain(long headersWalked) implements RangePreflight {}

    /**
     * We hold the range but it exceeds a responder cap — MsgNoBlocks plus a distinct log. {@code
     * headersWalked} as above.
     */
    record CapExceeded(String detail, long headersWalked) implements RangePreflight {}
  }

  /**
   * HC55: how many batches this process truncated because a local rollback removed a body after
   * its range preflight (the upstream {@code BlockGCed} case).
   */
  private static final AtomicLong BODY_DISAPPEARED = new AtomicLong();

  /** HC55: the {@link #BODY_DISAPPEARED} count, for diagnostics and tests. */
  public static long bodyDisappearedCount() {
    return BODY_DISAPPEARED.get();
  }

  /** Typed local-chain race: a rollback removed a body after a successful range preflight. */
  private static final class BodyDisappearedAfterPreflight extends RuntimeException {
    private final transient Point point;

    private BodyDisappearedAfterPreflight(Point point) {
      super("block-fetch range body disappeared after preflight at " + point);
      this.point = point;
    }
  }
}
