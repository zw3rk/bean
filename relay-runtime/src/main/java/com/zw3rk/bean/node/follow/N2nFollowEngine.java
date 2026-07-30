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
package com.zw3rk.bean.node.follow;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.n2n.N2nFollowSession;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The shared single-upstream N2N follow ENGINE: pipelined ChainSync &rarr; batched BlockFetch
 * &rarr; sink, over an already-handshaked pair of initiator clients. Extracted from {@code
 * RelayFollower} (#58 W2.3) so every relay follow path — and, later, the owner-gated node follow —
 * drives ONE copy of the correctness-critical loop instead of a hand-maintained fork.
 *
 * <p>What this engine owns (and is therefore single-sourced):
 *
 * <ul>
 *   <li>The pipelined ChainSync window-fill ({@code target = max(1, min(PIPELINE_DEPTH, tip -
 *       received))}) and the <b>load-bearing AwaitReply accounting</b> — a request that reaches the
 *       tip stays counted in flight and is NOT counted as a reply.
 *   <li>The #32 hot/cold body split — recent blocks (within {@code hotWindowBlocks} of the tip) are
 *       fetched in full via batched BlockFetch and held; older blocks are appended header-only.
 *   <li>The resume ladder (tip + exponential-offset ancestors) and the shared-window
 *       no-intersection policy (skip an empty/behind sibling; re-anchor to catch up to an ahead
 *       one).
 * </ul>
 *
 * <p>The only variable parts are the {@link FollowSink} (where blocks land) and the {@link
 * FollowPolicy} (hot-window depth + shared-window policy). The dial / handshake / keepalive /
 * reconnect SHELL belongs to the caller (e.g. {@code RelayFollower.follow}, {@code RelaySwarm},
 * {@code RelayUpstreamListener}); this engine is the pure pipeline given connected clients.
 */
public final class N2nFollowEngine {

  /** Max in-flight MsgRequestNext during catch-up (mirrors NodeFollower's pipelining). */
  public static final int PIPELINE_DEPTH = 100;

  /** Headers buffered before one BlockFetch range request. */
  public static final int FETCH_BATCH_BLOCKS = 32;

  /**
   * A6 (#101): explicit per-net in-flight BYTE bound on a catch-up BlockFetch burst. The batch is
   * also flushed once the buffered blocks' declared body bytes reach this budget — BEFORE the
   * 32-block count — so a burst of large blocks cannot materialise an unbounded body set on the
   * shared {@code -Xmx48m} heap when preview+preprod+leios catch up at once. The 32-block count
   * alone only bounds bytes if every block is small ({@code 32 × ~88 KB ≈ 2.75 MiB} on Praos); this
   * caps the worst case regardless of per-block size (a single block ≥ the budget flushes alone).
   */
  public static final long FETCH_BATCH_MAX_BYTES = 4L * 1024 * 1024; // 4 MiB

  /** Retry budget for a short/empty BlockFetch reply before reconnecting. */
  public static final int BLOCK_FETCH_ATTEMPTS = 3;

  /** Recent points offered on a resume MsgFindIntersect (tip + exponential-offset ancestors). */
  public static final int CHECKPOINT_LADDER = 16;

  /**
   * RELAY-3 non-landing bail-out: how many CONSECUTIVE fetched appends may fail to land (a false
   * {@code addBlock}/{@code addHeader}/{@code reanchorAhead}) before the engine RETURNS so the
   * caller's shell reconnects with a fresh intersect. A follow session whose cursor fell BESIDE the
   * shared window tip (a concurrent writer moved the tip) keeps consuming RollForwards,
   * BlockFetches every body, and drops them ALL — {@code received} advancing as if healthy while
   * nothing lands. Left unbounded it holds the single upstream-admission permit forever, locking
   * the producer's re-dials out (the leios "producer egress high, relay not carrying" signature).
   * One full batch's worth of consecutive non-landing appends is the natural "this session is a
   * zombie" threshold — far above any benign single-block non-link at a reorg boundary (which a
   * RollBackward resolves).
   */
  public static final int MAX_CONSECUTIVE_NON_LANDING = FETCH_BATCH_BLOCKS;

  /**
   * EGRESS re-anchor depth (#138 leios win-rate lever): the producer-dial-in EGRESS ({@link
   * FollowPolicy#boundedTipReanchor}) re-anchors to the producer's LEADING TIP whenever the
   * resolved resume point sits MORE than this many blocks below the producer's advertised tip —
   * rather than grinding forward from that deep point. A non-archival egress under frequent
   * reconnect churn must stay pinned near the tip (its one job is diffusing the CURRENT forged
   * block): a within-window but deep resume — a reorg / re-serve that drops the near-tip
   * checkpoints and falls back to a deep ladder point / the window anchor — would otherwise re-pull
   * hundreds+ of blocks on every reconnect and never reach the tip (the observed {@code :4003}
   * oscillation, {@code relay_n_pulls=0}). Kept above a normal small forward catch-up (a few blocks
   * of forge-ahead between reconnects) so the steady-state served tail is not needlessly wiped, but
   * far below a window-depth so a deep resume re-anchors instead of grinding. One BlockFetch batch
   * ({@link #FETCH_BATCH_BLOCKS}) of recent tail is the natural "recent" bound.
   */
  public static final int EGRESS_REANCHOR_DEPTH = FETCH_BATCH_BLOCKS;

  private N2nFollowEngine() {}

  /** A buffered, decoded header awaiting its body (the ns8 bytes re-served verbatim). */
  record BufferedHeader(byte[] ns8Header, BlockHeader header) {
    Point point() {
      return Point.at(header.slot(), header.headerHash());
    }
  }

  /** A no-op tip observer — the default when a caller does not gossip the upstream's tip. */
  private static final Consumer<Tip> IGNORE_TIP = tip -> {};

  /**
   * Follow {@code chainSync}/{@code blockFetch} into {@code sink} under {@code policy} until the
   * upstream says Done, the connection drops (the channel ops throw), or {@code running} goes
   * false. Returns the number of blocks/headers added this run.
   */
  public static int run(
      ChainSyncClient chainSync,
      BlockFetchClient blockFetch,
      FollowSink sink,
      FollowPolicy policy,
      BooleanSupplier running) {
    return run(chainSync, blockFetch, sink, policy, running, IGNORE_TIP);
  }

  /**
   * As {@link #run(ChainSyncClient, BlockFetchClient, FollowSink, FollowPolicy, BooleanSupplier)},
   * additionally reporting the upstream's advertised {@link Tip} (on intersect, no-intersect, and
   * every roll-forward) to {@code tipObserver}. The swarm uses this to gossip each sibling's
   * leading tip into a {@link com.zw3rk.bean.node.relay.SwarmTipGossip fleet-max tracker}
   * (SW-1b) without any extra dials — it learns from the follows it already runs. The observer must
   * be cheap and non-throwing (a throw would drop the follow); {@code null} is treated as no-op.
   */
  public static int run(
      ChainSyncClient chainSync,
      BlockFetchClient blockFetch,
      FollowSink sink,
      FollowPolicy policy,
      BooleanSupplier running,
      Consumer<Tip> tipObserver) {
    return run(transport(chainSync, blockFetch), sink, policy, running, tipObserver);
  }

  /** Run the follow engine over the owner-neutral N2N session facade. */
  public static int run(
      N2nFollowSession session, FollowSink sink, FollowPolicy policy, BooleanSupplier running) {
    return run(session, sink, policy, running, IGNORE_TIP);
  }

  /**
   * Run the follow engine over the owner-neutral N2N session facade and observe advertised tips.
   */
  public static int run(
      N2nFollowSession session,
      FollowSink sink,
      FollowPolicy policy,
      BooleanSupplier running,
      Consumer<Tip> tipObserver) {
    Consumer<Tip> observeTip = tipObserver == null ? IGNORE_TIP : tipObserver;
    int hotWindowBlocks = policy.hotWindowBlocks();
    boolean sharedWindow = policy.sharedWindow();

    // Resume by offering a LADDER of recent points (tip + exponential-offset ancestors), so a small
    // upstream rollback that happened while we were away intersects at a still-shared deeper point
    // —
    // a small rollback, not a full window clear. If NONE match (a deep reorg, or a non-archival
    // upstream — snapshot/pruned bean, ADR-0020 — that refuses our points/origin), the window is
    // ephemeral: clear it and re-anchor at the upstream's current tip, following forward (it
    // refills
    // to depth k — design edge case 7).
    List<Point> checkpoints = sink.recentCheckpoints(CHECKPOINT_LADDER);
    if (checkpoints.isEmpty()) {
      checkpoints =
          List.of(Point.ORIGIN); // empty window — try genesis (a genesis-holding upstream)
    }
    // Fix S: a laggard swarm follower re-anchors FORWARD to a strictly-higher sibling (see below).
    // Set when the first roll-forward past the re-anchor must be tip-jumped (kept, not linked).
    boolean reanchoring = false;
    ChainSyncMessage intersect = session.findIntersect(checkpoints);
    if (intersect instanceof ChainSyncMessage.IntersectNotFound notFound) {
      observeTip.accept(notFound.tip()); // gossip the sibling's tip even when we share no point
      if (sharedWindow && sink.headerCount() > 0) {
        // EXTEND-ONLY swarm invariant (#33 RCA): a swarm follower is NEVER a rollback/clear
        // authority over the shared, producer-filled window. A sibling that shares no resume point
        // with us cannot roll it back or empty it — re-anchoring by rollbackTo(ORIGIN) + follow the
        // sibling's tip (what a prior "catch-up" attempt did) EMPTIES a producer-filled window; an
        // empty machine then answers IntersectNotFound(ORIGIN) to ITS followers, who empty too — a
        // synchronized fleet-wide wipe within one reconcile cycle (the relayTipSlot=-1 cascade).
        //
        // Fix S (swarm re-anchor-to-leading-tip) is the SAFE catch-up the memory anticipated: when
        // the sibling's advertised tip is STRICTLY HIGHER than our tip, the follower has drifted
        // below the sibling's retained window (shares no resume point) and would otherwise freeze
        // at a stale tip forever while the leader advances away. Re-anchor FORWARD at the sibling's
        // tip and roll forward, KEEPING our tail (advance the tip only; never clear anything
        // below).
        // Because the window is never emptied and never rolled to ORIGIN, this can NOT re-open the
        // #33 cascade; because it only advances the tip toward a higher TRUSTED sibling and the
        // producer re-validates whatever it later pulls, it does not adopt an arbitrary forked
        // chain
        // as canonical (#52). A sibling whose tip is EQUAL or LOWER (an empty / behind sibling) is
        // still SKIPPED (return 0) without touching the window — never re-anchored.
        if (notFound.tip().blockNo() > sink.tip().blockNo() && !notFound.tip().point().isOrigin()) {
          ChainSyncMessage ahead = session.findIntersect(List.of(notFound.tip().point()));
          if (!(ahead instanceof ChainSyncMessage.IntersectFound)) {
            return 0; // the sibling moved on since it advertised its tip — retry next reconcile
          }
          intersect = ahead;
          reanchoring = true;
        } else {
          return 0; // #33: skip an empty / behind / equal sibling; never wipe a co-written window
        }
      } else {
        // Only the producer feed (sharedWindow=false, the sole rollback authority) or an EMPTY
        // shared window (a fresh non-ingress machine with nothing to lose) re-anchors at the tip.
        sink.rollbackTo(Point.ORIGIN);
        Point upstreamTip = notFound.tip().point();
        if (upstreamTip.isOrigin()) {
          return 0; // the upstream has no chain to follow yet
        }
        intersect = session.findIntersect(List.of(upstreamTip));
      }
    }
    // Bounded-tip EGRESS re-anchor (#138 leios win-rate lever): the producer-dial-in relay egress
    // (:400x) is non-archival and its one job is diffusing the producer's CURRENT forged block. On
    // resume the pipeline follows forward from the RESOLVED intersection `found.point()`. Two
    // resume
    // shapes must re-anchor to the LEADING TIP rather than grind history forward, discriminated
    // differently:
    //
    //   * ORIGIN resume (an empty window offered [ORIGIN] and the producer accepted it): the
    //     successor is EITHER block 0 (a from-genesis producer — grinding it re-syncs the whole
    //     chain) OR a shallow SNAPSHOT base (a snapshot producer — a legitimate recent backfill,
    // the
    //     #33 property). The successor's block number is not visible here, so distinguish by
    //     MAGNITUDE against the (empty) tip, exactly as before: a producer whose tip is a whole
    //     window-depth (sink.maxHeaders()) above us is a from-genesis re-sync => re-anchor; a
    // shallow
    //     snapshot suffix stays a backfill. This preserves NonArchivalBackfillSwarmIT.
    //   * CONCRETE resume (a checkpoint we offered): measure the resolved point's TRUE depth below
    //     the producer tip from its own block number, NOT the egress's still-high, not-yet-rolled-
    //     back `sink.tip()`. The earlier guard measured `found.tip() - sink.tip()` against a whole
    //     window-depth, which was inert for exactly the churny partial-window re-pulls it was meant
    //     to catch: a reorg / re-serve that drops the near-tip checkpoints falls back to a DEEP
    //     checkpoint while the egress's own tip is still high, so the gap read as ~0 and the egress
    //     ground the deep span forward on every reconnect, never reaching the tip (relay_n_pulls=0,
    //     the :4003 oscillation). Re-anchor whenever the resume sits more than
    // EGRESS_REANCHOR_DEPTH
    //     below the producer tip, so the egress stays pinned near the tip on EVERY reconnect; a
    //     normal small forward catch-up (the steady state) is inert, keeping the served tail.
    //
    // Egress-only (sharedWindow=false, sole rollback authority); a swarm follower uses
    // reanchorAhead
    // above.
    if (policy.boundedTipReanchor()
        && intersect instanceof ChainSyncMessage.IntersectFound found
        && !found.tip().point().isOrigin()) {
      boolean reanchor;
      if (found.point().isOrigin()) {
        reanchor = found.tip().blockNo() - sink.tip().blockNo() > sink.maxHeaders();
      } else {
        // blockNoAt is empty only for the just-cleared re-anchor re-offer, whose point IS the tip;
        // 0 there => re-anchor to the tip (a harmless no-op reset), the fail-safe direction.
        long resumeBlockNo = sink.blockNoAt(found.point()).orElse(0L);
        reanchor = found.tip().blockNo() - resumeBlockNo > EGRESS_REANCHOR_DEPTH;
      }
      if (reanchor) {
        // RELAY-1: re-anchor to the producer's leading tip WITHOUT serving an empty window. The old
        // rollbackTo(ORIGIN) + findIntersect(tip) left the window empty — tip()=ORIGIN,
        // holdsGenesis()=false, findIntersect=empty — until the producer's NEXT roll-forward, which
        // on sparse leios is minutes: carriesOurChain=false the whole gap, every parked downstream
        // peer stranded, and siblings hitting IntersectNotFound clearing THEIR windows too (the
        // fleet-wide relayTipSlot=-1 collapse). Install the producer tip BLOCK now instead.
        intersect = installReanchorTip(session, sink, found.tip().point());
      }
    }
    if (intersect instanceof ChainSyncMessage.IntersectFound found
        && policy.deepBackfillMinHeaders() > 0
        && !found.point().isOrigin()
        && sink.headerCount() > 0
        && sink.headerCount() < policy.deepBackfillMinHeaders()
        && sink.claimDeepBackfill()) {
      boolean keepClaim = false;
      try {
        // MsgFindIntersect is stateful on the upstream cursor: once ORIGIN is accepted, the next
        // RequestNext rolls backward to ORIGIN. Claim before probing so a reconnect with partial
        // backfill progress does not send another ORIGIN probe and clear itself again.
        ChainSyncMessage deep = session.findIntersect(List.of(Point.ORIGIN));
        if (deep instanceof ChainSyncMessage.IntersectFound deepFound
            && deepFound.point().isOrigin()) {
          sink.rollbackTo(Point.ORIGIN);
          intersect = deep;
          keepClaim = true;
        }
      } finally {
        if (!keepClaim) {
          sink.releaseDeepBackfillClaim();
        }
      }
    }
    if (!(intersect instanceof ChainSyncMessage.IntersectFound found)) {
      throw new ProtocolException("upstream offered no usable intersection: " + intersect);
    }
    observeTip.accept(found.tip()); // gossip the resolved upstream's leading tip (SW-1b fleet-max)

    long received = received(sink);
    long tip = found.tip().blockNo();
    int inFlight = 0;
    boolean cursorPositioned = false;
    List<BufferedHeader> batch = new ArrayList<>();
    int added = 0;
    // RELAY-3: consecutive appends that did NOT land (a false addBlock/addHeader/reanchorAhead). A
    // one-element holder so the flush helper can advance it. A landing resets it; reaching {@link
    // #MAX_CONSECUTIVE_NON_LANDING} returns so the caller's shell reconnects with a fresh intersect
    // — a session whose cursor fell beside the shared window tip must not fetch-and-drop forever
    // while holding the single upstream-admission permit.
    int[] nonLanding = {0};

    while (running.getAsBoolean()) {
      // Top up the pipeline: one request per available pre-tip block, capped at PIPELINE_DEPTH and
      // always >= 1 (to make progress and to await the next block at the tip).
      int target = (int) Math.max(1, Math.min(PIPELINE_DEPTH, tip - received));
      while (inFlight < target) {
        session.sendRequestNext();
        inFlight++;
      }
      ChainSyncMessage update = session.receiveNext();
      if (update instanceof ChainSyncMessage.AwaitReply) {
        // A request reached the tip; its final Roll* still follows. Flush the run and wait — do NOT
        // count this as a reply (the request stays in flight). This is the load-bearing accounting.
        added += flushTracking(sink, session, batch, nonLanding);
        if (nonLanding[0] >= MAX_CONSECUTIVE_NON_LANDING) {
          return added; // RELAY-3: appends never land — reconnect rather than fetch-and-drop
        }
        continue;
      }
      inFlight--; // a final reply (Roll* / Done) for one in-flight request
      switch (update) {
        case ChainSyncMessage.RollForward rollForward -> {
          cursorPositioned = true;
          observeTip.accept(rollForward.tip()); // gossip the sibling's advancing tip (SW-1b)
          BlockHeader header = BlockHeader.decode(rollForward.header());
          if (!header.isParsed()) {
            // The relay can only window an era whose header codec is implemented. Fail loudly at a
            // hard fork rather than silently gapping the served chain.
            throw new ProtocolException(
                "relay cannot window an unparsed header (era codecs pending): "
                    + header.era().map(e -> e.displayName()).orElse("unknown era"));
          }
          tip = Math.max(tip, rollForward.tip().blockNo());
          received = header.blockNo();
          if (reanchoring) {
            // Fix S: the FIRST block past a forward re-anchor is above the gap we jumped, so it
            // does
            // NOT link our (behind) tail — anchor it AHEAD (kept, not linked), preserving the tail.
            // Every subsequent block links normally onto this new tip via the hot/cold split below.
            // Flush first so ordering is respected (a no-op here — batch is empty at re-anchor).
            added += flushTracking(sink, session, batch, nonLanding);
            if (sink.reanchorAhead(
                header.blockNo(),
                header.slot(),
                header.headerHash(),
                header.prevHash(),
                rollForward.header())) {
              added++;
              nonLanding[0] = 0;
            } else if (++nonLanding[0] >= MAX_CONSECUTIVE_NON_LANDING) {
              return added; // RELAY-3: re-anchor never lands — reconnect
            }
            reanchoring = false;
            continue; // never fall through to the link-checked hot/cold append for this block
          }
          if (tip - header.blockNo() >= hotWindowBlocks) {
            // COLD tail (#32): older than the hot window — append HEADER-ONLY and let a consumer
            // pull
            // the body on demand (WindowedChainReader.block → BodyFetcher), minimizing intra-swarm
            // traffic. Flush any buffered recent blocks FIRST so the window's linked chain stays
            // contiguous: buffered blocks have a LOWER blockNo than this one, so they must be added
            // before this header can link. (In a normal in-order catch-up the cold prefix precedes
            // the hot suffix, so `batch` is already empty and the flush is a no-op; it only bites
            // if
            // the upstream tip jumps forward mid-catch-up and reclassifies a just-buffered block.)
            added += flushTracking(sink, session, batch, nonLanding);
            if (nonLanding[0] >= MAX_CONSECUTIVE_NON_LANDING) {
              return added; // RELAY-3: buffered appends never land — reconnect
            }
            if (sink.addHeader(
                header.blockNo(),
                header.slot(),
                header.headerHash(),
                header.prevHash(),
                rollForward.header())) {
              added++;
              nonLanding[0] = 0;
            } else if (++nonLanding[0] >= MAX_CONSECUTIVE_NON_LANDING) {
              return added; // RELAY-3: header appends never land — reconnect
            }
          } else {
            // HOT window: a recent block — buffer it for a ranged BlockFetch so the relay holds
            // (and
            // re-serves) its FULL body without a per-consumer on-demand round-trip.
            batch.add(new BufferedHeader(rollForward.header(), header));
            if (flushHotBatchNow(batch.size(), bufferedBodyBytes(batch), target)) {
              added += flushTracking(sink, session, batch, nonLanding);
              if (nonLanding[0] >= MAX_CONSECUTIVE_NON_LANDING) {
                return added; // RELAY-3: fetched bodies never land — reconnect
              }
            }
          }
        }
        case ChainSyncMessage.RollBackward rollBackward -> {
          batch.clear(); // abandon buffered (not-yet-added) blocks on the old fork
          if (cursorPositioned) {
            if (sharedWindow) {
              // EXTEND-ONLY: a swarm sibling's LIVE reorg (mid-session, after we positioned) is not
              // authority over the shared window — DROP the peer (return what we added) rather than
              // follow its rollback. The producer feed holds canonical rollback authority; any
              // reorg
              // fra actually adopted is picked up on the NEXT reconnect via the bounded positioning
              // roll below (re-intersect at the common ancestor, drop only our orphaned suffix,
              // link
              // the new fork). Never let a sibling roll the producer-filled window mid-stream.
              return added;
            }
            // The producer feed: a live reorg — roll the window back. A target outside the window
            // is
            // a reorg deeper than we can serve — reconnect and resync from a known point.
            boolean rolled = sink.rollbackTo(rollBackward.point());
            if (!rolled && !rollBackward.point().isOrigin()) {
              throw new ProtocolException(
                  "upstream rolled back to a point outside our window ("
                      + rollBackward.point()
                      + ") — resyncing");
            }
          } else {
            // First reply: position the cursor at the intersection — a point WE offered, so it is
            // IN
            // our window. Rolling to it is BOUNDED (drop only the orphaned suffix above the common
            // ancestor, never a wipe), which is how a follower adopts a small reorg; at our tip it
            // is
            // a harmless no-op. Safe for the producer feed AND a swarm follower — for a non-empty
            // tip-forward window the intersection is never ORIGIN, so the shared window is never
            // emptied here (a false return is fine: positioning, not a reorg, so we do NOT throw).
            sink.rollbackTo(rollBackward.point());
            cursorPositioned = true;
          }
          received = received(sink);
        }
        case ChainSyncMessage.Done ignored -> {
          added += flushBatch(sink, session, batch);
          batch.clear();
          return added; // upstream terminated ChainSync cleanly — reconnect
        }
        default -> throw new ProtocolException("unexpected ChainSync message: " + update);
      }
    }
    return added;
  }

  /**
   * Whether the buffered hot-window batch should be flushed to a ranged BlockFetch NOW, given how
   * many headers are buffered and the pipeline's current fill {@code target}.
   *
   * <p>During a bulk catch-up the buffered hot suffix is flushed only when it fills a whole {@link
   * #FETCH_BATCH_BLOCKS} batch, which amortises BlockFetch over the backlog. But at (or near) the
   * tip the pipeline requests exactly one block ({@code target == 1}, the {@code :256}
   * single-feed): there is no backlog to amortise, so waiting for the batch to fill — or for the
   * next {@code AwaitReply} — just delays the ONE block that matters by a whole ChainSync RTT. When
   * {@code target == 1} we therefore flush the single buffered block IMMEDIATELY, so the producer's
   * forged block reaches the relay (and its consumers) first (#146 P2.2). This mirrors
   * ouroboros-network's forked BlockFetch decision thread ({@code BlockFetch/Decision.hs:251}),
   * which fetches a new tip's body immediately rather than batching. A real backlog keeps {@code
   * target > 1}, so this never thrashes BlockFetch under bulk catch-up. Extracted as one pure
   * decision so the flush policy is testable in isolation (rule 0).
   *
   * <p>Count/target-only overload (no byte budget) — retained for the pure count/target policy
   * tests; production uses the byte-aware {@link #flushHotBatchNow(int, long, int)} below.
   */
  public static boolean flushHotBatchNow(int bufferedBlocks, int pipelineTarget) {
    return flushHotBatchNow(bufferedBlocks, 0L, pipelineTarget);
  }

  /**
   * As {@link #flushHotBatchNow(int, int)}, additionally flushing when the buffered blocks'
   * declared body bytes reach {@link #FETCH_BATCH_MAX_BYTES} — the A6 (#101) in-flight byte bound
   * that caps a catch-up BlockFetch burst regardless of per-block size, so a large-block backlog
   * cannot materialise an unbounded body set on the shared heap.
   */
  public static boolean flushHotBatchNow(
      int bufferedBlocks, long bufferedBodyBytes, int pipelineTarget) {
    return bufferedBlocks >= FETCH_BATCH_BLOCKS
        || bufferedBodyBytes >= FETCH_BATCH_MAX_BYTES
        || pipelineTarget == 1;
  }

  /**
   * Sum of the declared block-body sizes buffered for the next ranged BlockFetch (the A6 budget).
   */
  private static long bufferedBodyBytes(List<BufferedHeader> batch) {
    long sum = 0;
    for (BufferedHeader buffered : batch) {
      sum += buffered.header().bodySize();
    }
    return sum;
  }

  /**
   * RELAY-3: {@link #flushBatch} the buffered hot-window bodies (clearing {@code batch}) AND track
   * whether they LANDED. {@code nonLanding[0]} carries the running count of consecutive appends
   * that did not land: a flush that lands at least one block resets it to 0 (the window is
   * accepting our appends — a healthy session); an all-dropped flush advances it by the number
   * attempted. The caller returns once it reaches {@link #MAX_CONSECUTIVE_NON_LANDING}. Returns the
   * number landed.
   */
  static int flushTracking(
      FollowSink sink, N2nFollowSession session, List<BufferedHeader> batch, int[] nonLanding) {
    int attempted = batch.size();
    int landed = flushBatch(sink, session, batch);
    batch.clear();
    if (landed > 0) {
      nonLanding[0] = 0;
    } else {
      nonLanding[0] += attempted;
    }
    return landed;
  }

  /**
   * Fetch the buffered headers' bodies in one ranged BlockFetch and add each block to the sink.
   * Block bodies arrive tag-24 wrapped ({@code #6.24(bstr block)}); we unwrap them so the sink
   * stores — and re-serves — the same verbatim block bytes the upstream served (a re-wrap on serve
   * is then byte-identical). Returns the number of blocks added.
   */
  static int flushBatch(FollowSink sink, N2nFollowSession session, List<BufferedHeader> batch) {
    if (batch.isEmpty()) {
      return 0;
    }
    Point from = batch.get(0).point();
    Point to = batch.get(batch.size() - 1).point();
    List<FetchedBlockVerifier.VerifiedBlock> blocks = null;
    ProtocolException lastError = null;
    for (int attempt = 1; attempt <= BLOCK_FETCH_ATTEMPTS && blocks == null; attempt++) {
      List<byte[]> fetched = session.fetchRange(from, to);
      if (fetched.size() != batch.size()) {
        lastError =
            new ProtocolException(
                "block-fetch returned "
                    + fetched.size()
                    + " block(s) for a range of "
                    + batch.size()
                    + " header(s)");
        continue; // short/empty reply — re-fetch
      }
      List<FetchedBlockVerifier.VerifiedBlock> verified = new ArrayList<>(batch.size());
      boolean clean = true;
      for (int i = 0; i < batch.size() && clean; i++) {
        BufferedHeader buffered = batch.get(i);
        try {
          verified.add(
              FetchedBlockVerifier.verify(fetched.get(i), buffered.header(), buffered.point()));
        } catch (ProtocolException corrupt) {
          lastError = corrupt;
          clean = false;
        }
      }
      if (clean) {
        blocks = verified;
      }
    }
    if (blocks == null) {
      throw lastError != null ? lastError : new ProtocolException("block-fetch failed");
    }
    int added = 0;
    for (int i = 0; i < batch.size(); i++) {
      BufferedHeader buffered = batch.get(i);
      BlockHeader header = buffered.header();
      FollowBlock block =
          new FollowBlock(
              header.blockNo(),
              header.slot(),
              header.headerHash(),
              header.prevHash(),
              buffered.ns8Header(),
              blocks.get(i).bareBlock());
      if (sink.addBlock(block)) {
        added++;
      }
    }
    return added;
  }

  /**
   * RELAY-1: re-anchor the EGRESS to the producer's leading tip WITHOUT serving an empty window.
   * Re-intersect the cursor at {@code producerTip}, BlockFetch that tip block, and install it as
   * the new anchor via {@link FollowSink#reanchorTo} (atomic clear+install WITH body — the served
   * window is never observably empty, so parked downstream peers are not stranded and siblings do
   * not collapse). Returns the re-intersect message to drive the loop. Falls back to a full {@code
   * rollbackTo(ORIGIN)} only when the tip block cannot be fetched/verified — after {@link
   * #BLOCK_FETCH_ATTEMPTS} tries — or the producer no longer offers a concrete intersection, so a
   * stale tail is never re-served as canonical.
   *
   * <p>The tip fetch is <b>bound-retried</b> ({@link #fetchTipBlockRetrying}) before conceding the
   * ORIGIN wipe: a single fetch/verify miss is most often a TRANSIENT blip (a short/empty
   * BlockFetch reply, a momentarily-undecodable frame), and letting one blip trigger a full-window
   * wipe is the exact class RELAY-1 exists to prevent — it re-strands the parked downstream peers
   * the never-empty install was added to protect. Only a tip that stays unfetchable across every
   * attempt falls through to the wipe (still recoverable on the next roll-forward).
   */
  static ChainSyncMessage installReanchorTip(
      N2nFollowSession session, FollowSink sink, Point producerTip) {
    ChainSyncMessage reanchored = session.findIntersect(List.of(producerTip));
    Point anchor =
        reanchored instanceof ChainSyncMessage.IntersectFound found && !found.point().isOrigin()
            ? found.point()
            : null;
    FollowBlock tipBlock = anchor == null ? null : fetchTipBlockRetrying(session, anchor);
    if (tipBlock != null) {
      sink.reanchorTo(tipBlock); // atomic, never-empty install of the leading tip
    } else {
      // Could not materialise the tip across BLOCK_FETCH_ATTEMPTS tries (short/undecodable fetch,
      // hash mismatch, or the producer moved off this point): fall back to the old wipe so we never
      // serve a stale tail as canonical; the loop refills forward from the re-intersect.
      sink.rollbackTo(Point.ORIGIN);
    }
    return reanchored;
  }

  /**
   * RELAY-1: {@link #fetchTipBlock} bounded by {@link #BLOCK_FETCH_ATTEMPTS}, so a single TRANSIENT
   * tip-fetch failure (a short/empty BlockFetch reply, a momentarily-undecodable frame) does not
   * trip {@link #installReanchorTip}'s ORIGIN-wipe fallback. Re-fetches back-to-back with no
   * back-off — the same cheap "re-ask the same range" retry the batch path takes in {@link
   * #flushBatch} — because the fault we are absorbing is a per-reply blip, not a dead link (a dead
   * link is reaped by the caller's keepalive/read-timeout shell). Returns {@code null} only when
   * every attempt fails, i.e. a genuinely-unfetchable tip.
   */
  private static FollowBlock fetchTipBlockRetrying(N2nFollowSession session, Point point) {
    for (int attempt = 1; attempt <= BLOCK_FETCH_ATTEMPTS; attempt++) {
      FollowBlock block = fetchTipBlock(session, point);
      if (block != null) {
        return block; // a clean tip on this attempt — install it, no wipe
      }
    }
    return null; // unfetchable across every attempt — the caller concedes the ORIGIN fallback
  }

  /**
   * BlockFetch the single block at {@code point}, verify its identity matches the point, and build
   * a stored {@link ChainDb.Block} (the ns8 ChainSync header rebuilt from the block's own header
   * bytes, the body unwrapped from BlockFetch's tag-24). Returns {@code null} on any failure so the
   * caller falls back rather than installing a wrong/undecodable block.
   */
  private static FollowBlock fetchTipBlock(N2nFollowSession session, Point point) {
    List<byte[]> fetched;
    try {
      fetched = session.fetchRange(point, point);
    } catch (RuntimeException fetchFailed) {
      return null;
    }
    if (fetched.size() != 1) {
      return null;
    }
    BlockView view;
    try {
      view = BlockView.decode(fetched.get(0));
    } catch (RuntimeException undecodable) {
      return null;
    }
    if (!view.isParsed() || !Arrays.equals(view.headerHash(), point.hash())) {
      return null; // not the block we asked for, or an era whose header we cannot re-serve
    }
    BlockHeader header = view.header();
    return new FollowBlock(
        header.blockNo(),
        header.slot(),
        view.headerHash(),
        header.prevHash(),
        ns8Header(view),
        BlockView.unwrapFetchedBlock(fetched.get(0)));
  }

  /**
   * Rebuild the {@code ns8} ChainSync header — {@code [eraTelescopeIndex, header]} — from a fetched
   * block, so a re-anchored tip is served exactly as ChainSync delivers headers (a bare era-tagged
   * array; the inner header bytes are preserved verbatim so its Blake2b-256 identity is unchanged).
   * Mirrors the wire form {@code BlockHeader.decode} reads back.
   */
  private static byte[] ns8Header(BlockView view) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(view.header().eraIndex())
        .writeEncoded(view.headerCbor())
        .toByteArray();
  }

  /** Strip the BlockFetch {@code #6.24(bstr ...)} tag-24 wrapper, yielding the verbatim block. */
  public static byte[] unwrap(byte[] cborInCbor) {
    return new CborReader(MemorySegment.ofArray(cborInCbor))
        .readCborInCbor()
        .toArray(ValueLayout.JAVA_BYTE);
  }

  private static N2nFollowSession transport(
      ChainSyncClient chainSync, BlockFetchClient blockFetch) {
    return new N2nFollowSession() {
      @Override
      public ChainSyncMessage findIntersect(List<Point> points) {
        return chainSync.findIntersect(points);
      }

      @Override
      public void sendRequestNext() {
        chainSync.sendRequestNext();
      }

      @Override
      public ChainSyncMessage receiveNext() {
        return chainSync.receiveNext();
      }

      @Override
      public List<byte[]> fetchRange(Point from, Point to) {
        return blockFetch.fetchRange(from, to);
      }

      @Override
      public void close() {
        // The legacy overload does not own the caller's clients.
      }
    };
  }

  private static long received(FollowSink sink) {
    return sink.headerCount() == 0 ? -1L : sink.tip().blockNo();
  }
}
