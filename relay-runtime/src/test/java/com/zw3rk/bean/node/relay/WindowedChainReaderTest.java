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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.storage.ChainDb;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit tests for {@link WindowedChainReader} — the light relay's bounded, ledger-free chain view: a
 * header ring (≥ k) + a recent-body LRU + an on-demand upstream refetch hook. Drives it with a fake
 * upstream (hand-built blocks with deterministic hashes) — no networking. Covers the Phase-1 gate
 * of {@code lode/plan/light-relay-build-handoff.md}: window holds the last ≥k headers, serves
 * findIntersect/nextHeader/block, LRU evicts oldest bodies, cache-miss → refetch, rollback within
 * the window, a consumer that falls off the window → re-intersect, and the ADR-0020 origin-only
 * refusal.
 */
final class WindowedChainReaderTest {

  // ---- synthetic chain helpers (no real CBOR — the window never decodes)
  // -------------------------

  private static byte[] hash(int i) {
    byte[] h = new byte[32];
    h[0] = (byte) i;
    h[1] = (byte) 0xBE;
    h[2] = (byte) 0xAD;
    return h;
  }

  private static byte[] header(int i) {
    return ("header-" + i).getBytes();
  }

  private static byte[] body(int i) {
    return ("body-" + i).getBytes();
  }

  private static long slot(int i) {
    return 100L * i;
  }

  private static Point point(int i) {
    return Point.at(slot(i), hash(i));
  }

  /** A block at height {@code i} that links the block at {@code i-1} (block 0 links the origin). */
  private static ChainDb.Block block(int i) {
    byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
    return new ChainDb.Block(i, slot(i), hash(i), prev, header(i), body(i));
  }

  /** Append blocks {@code [from, to]} (inclusive) to the reader. */
  private static void addRange(WindowedChainReader reader, int from, int to) {
    for (int i = from; i <= to; i++) {
      assertTrue(reader.addBlock(block(i)), "addBlock(" + i + ")");
    }
  }

  // ---- window / eviction ------------------------------------------------------------------------

  @Test
  void emptyReaderServesTheOriginTipAndNothingElse() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    assertEquals(new Tip(Point.ORIGIN, 0), reader.tip());
    assertEquals(0, reader.headerCount());
    assertFalse(reader.holdsGenesis());
    assertTrue(reader.findIntersect(List.of(point(3))).isEmpty());
    assertTrue(reader.nextHeader(point(3)).isEmpty());
    assertTrue(reader.block(point(3)).isEmpty());
  }

  @Test
  void windowHoldsTheLastMaxHeadersAndEvictsTheOldest() {
    WindowedChainReader reader = new WindowedChainReader(3, 10);
    addRange(reader, 0, 4); // 0,1,2 evicted down to a 3-deep suffix: [2,3,4]

    assertEquals(3, reader.headerCount());
    assertEquals(new Tip(point(4), 4), reader.tip());

    // Block 1 fell off the back of the window — not an intersection any more.
    assertTrue(reader.findIntersect(List.of(point(1))).isEmpty(), "evicted point is gone");
    // Block 2 is the window anchor and still serves.
    assertEquals(Optional.of(point(2)), reader.findIntersect(List.of(point(2))));
    assertArrayEquals(header(3), reader.nextHeader(point(2)).orElseThrow().header());
    assertTrue(reader.nextHeader(point(4)).isEmpty(), "tip has no successor");
  }

  @Test
  void servesFindIntersectNextHeaderAndBlockFromTheWindow() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 4);

    // findIntersect returns the LATEST candidate on our chain.
    assertEquals(Optional.of(point(4)), reader.findIntersect(List.of(point(4), point(2))));
    assertEquals(Optional.of(point(2)), reader.findIntersect(List.of(point(2), point(99))));

    ServedHeader next = reader.nextHeader(point(2)).orElseThrow();
    assertEquals(point(3), next.point());
    assertArrayEquals(header(3), next.header());

    assertArrayEquals(body(3), reader.block(point(3)).orElseThrow());
    assertEquals(new Tip(point(4), 4), reader.tip());
  }

  // ---- body LRU + refetch -----------------------------------------------------------------------

  @Test
  void bodyLruEvictsOldestBodiesWhileHeadersRemainServable() {
    WindowedChainReader reader = new WindowedChainReader(10, 2); // keep all headers, only 2 bodies
    addRange(reader, 0, 4);

    // Every header is still in the window.
    assertEquals(5, reader.headerCount());
    assertArrayEquals(header(0), reader.nextHeader(Point.ORIGIN).orElseThrow().header());

    // Only the two most-recent bodies survive the LRU; older bodies are gone (no refetch wired).
    assertArrayEquals(body(4), reader.block(point(4)).orElseThrow());
    assertArrayEquals(body(3), reader.block(point(3)).orElseThrow());
    assertTrue(reader.block(point(0)).isEmpty(), "oldest body evicted, no refetch");
    assertTrue(reader.block(point(1)).isEmpty(), "old body evicted, no refetch");
  }

  @Test
  void bodyCacheMissTriggersTheRefetchHookForWindowedPoints() {
    AtomicInteger refetches = new AtomicInteger();
    var bodies = new ConcurrentHashMap<String, byte[]>();
    for (int i = 0; i <= 4; i++) {
      bodies.put(Long.toString(slot(i)), body(i));
    }
    WindowedChainReader reader =
        new WindowedChainReader(
            10,
            2,
            point -> {
              refetches.incrementAndGet();
              return Optional.ofNullable(bodies.get(Long.toString(point.slotNo())));
            });
    addRange(reader, 0, 4);

    // A miss for a point whose HEADER is in the window goes to the refetch hook and is served.
    assertArrayEquals(body(0), reader.block(point(0)).orElseThrow());
    assertEquals(1, refetches.get());

    // It is now cached — a second read does not refetch.
    assertArrayEquals(body(0), reader.block(point(0)).orElseThrow());
    assertEquals(1, refetches.get(), "refetched body is cached");

    // A point we never held does NOT trigger a refetch (we only refetch what's in our window).
    assertTrue(reader.block(point(42)).isEmpty());
    assertEquals(1, refetches.get(), "no refetch for an unknown point");
  }

  @Test
  void refetchMissLeavesTheBlockUnavailable() {
    WindowedChainReader reader = new WindowedChainReader(10, 1, point -> Optional.empty());
    addRange(reader, 0, 4);
    assertTrue(reader.block(point(0)).isEmpty(), "refetch returned nothing");
  }

  @Test
  void refetchedBodyMustMatchTheStoredChainSyncHeaderBeforeCaching() {
    List<RelayChainFixtures.Blk> chain = RelayChainFixtures.chain(2);
    RelayChainFixtures.Blk expected = chain.get(0);
    RelayChainFixtures.Blk wrongBody = chain.get(1);
    AtomicReference<byte[]> nextFetch = new AtomicReference<>(wrongBody.body());
    WindowedChainReader reader =
        new WindowedChainReader(10, 10, point -> Optional.of(nextFetch.get()));

    assertTrue(
        reader.addHeader(
            expected.blockNo(),
            expected.slot(),
            expected.headerHash(),
            expected.prevHash(),
            expected.ns8Header()));

    assertTrue(
        reader.block(expected.point()).isEmpty(),
        "a refetched body for a different header must not enter the body cache");

    nextFetch.set(expected.body());
    assertArrayEquals(
        expected.body(),
        reader.block(expected.point()).orElseThrow(),
        "the matching body is verified, cached, and served");
  }

  @Test
  void addHeaderHoldsTheHeaderAndPullsTheBodyOnlyOnDemand() {
    // The traffic-minimizing intra-swarm path (#58 W8.3): add HEADERS only, then a body is pulled
    // from the refetch hook exactly once, on first request, and cached.
    AtomicInteger refetches = new AtomicInteger();
    var bodies = new ConcurrentHashMap<String, byte[]>();
    for (int i = 0; i <= 4; i++) {
      bodies.put(Long.toString(slot(i)), body(i));
    }
    WindowedChainReader reader =
        new WindowedChainReader(
            10,
            10,
            point -> {
              refetches.incrementAndGet();
              return Optional.ofNullable(bodies.get(Long.toString(point.slotNo())));
            });
    for (int i = 0; i <= 4; i++) {
      byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
      assertTrue(reader.addHeader(i, slot(i), hash(i), prev, header(i)), "addHeader(" + i + ")");
    }
    assertEquals(5, reader.headerCount());
    assertEquals(0, refetches.get(), "no body is pulled until one is requested — traffic-min");

    // The header serves immediately (no body needed for a header request).
    assertArrayEquals(header(2), reader.nextHeader(point(1)).orElseThrow().header());
    assertEquals(0, refetches.get(), "serving a header pulls no body");

    // A body is pulled on demand on first request, then cached.
    assertArrayEquals(body(3), reader.block(point(3)).orElseThrow());
    assertEquals(1, refetches.get(), "exactly one on-demand body pull");
    assertArrayEquals(body(3), reader.block(point(3)).orElseThrow());
    assertEquals(1, refetches.get(), "the pulled body is cached — no second pull");
  }

  @Test
  void addHeaderRejectsABlockThatDoesNotLinkTheTip() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    assertTrue(reader.addHeader(0, slot(0), hash(0), new byte[0], header(0)));
    // A header whose prevHash is not the current tip does not extend our chain.
    assertFalse(reader.addHeader(2, slot(2), hash(2), hash(1), header(2)), "must link the tip");
  }

  // ---- rollback within the window ---------------------------------------------------------------

  @Test
  void rollbackWithinTheWindowMovesTheTipBack() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 4);

    assertTrue(reader.rollbackTo(point(2)), "roll back to a point in the window");
    assertEquals(new Tip(point(2), 2), reader.tip());
    assertEquals(3, reader.headerCount()); // [0,1,2]
    assertTrue(reader.nextHeader(point(2)).isEmpty(), "block 2 is now the tip");
    assertTrue(reader.block(point(3)).isEmpty(), "rolled-back block dropped");

    // A fresh fork links the rollback point and is accepted.
    ChainDb.Block fork3 =
        new ChainDb.Block(3, slot(3) + 1, hash(33), hash(2), header(33), body(33));
    assertTrue(reader.addBlock(fork3), "a new block on the fork extends the rolled-back tip");
    assertEquals(3L, reader.tip().blockNo());
    assertEquals(Point.at(slot(3) + 1, hash(33)), reader.tip().point());
  }

  @Test
  void rollbackToAnUnknownPointIsRejected() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 4);
    assertFalse(reader.rollbackTo(point(99)), "unknown rollback target");
    assertEquals(new Tip(point(4), 4), reader.tip(), "tip unchanged after a refused rollback");
  }

  @Test
  void reanchorAheadDropsTheRetainedTailBelowTheGap() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 4);

    assertTrue(reader.reanchorAhead(10, slot(10), hash(10), hash(9), header(10)));

    assertEquals(new Tip(point(10), 10), reader.tip());
    assertEquals(1, reader.headerCount(), "only the ahead anchor is retained");
    assertTrue(reader.findIntersect(List.of(point(4))).isEmpty(), "stale tail was dropped");
    assertTrue(reader.nextHeader(point(4)).isEmpty(), "old cursor cannot roll across a gap");
    assertTrue(reader.rollbackPoint(point(4)).isEmpty(), "old cursor must re-intersect");
  }

  @Test
  void rollbackToOriginClearsTheWindow() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 4);
    assertTrue(reader.rollbackTo(Point.ORIGIN));
    assertEquals(0, reader.headerCount());
    assertEquals(new Tip(Point.ORIGIN, 0), reader.tip());
  }

  // ---- a consumer that falls off the window -----------------------------------------------------

  @Test
  void aConsumerThatFellOffTheWindowMustReIntersect() {
    WindowedChainReader reader = new WindowedChainReader(3, 10);
    addRange(reader, 0, 6); // window is now [4,5,6]; anchor = block 4 at slot 400

    // A consumer whose old cursor (block 1, slot 100) fell off the BACK of the window: it is OLDER
    // than the anchor (slot 400), so the anchor is AHEAD of it — rollbackPoint must NOT roll it
    // "back" to a point ahead of it (a ChainSync violation). It returns empty; the peer
    // re-intersects
    // (findIntersect of its gone point is empty too) and re-syncs from a deeper source.
    assertTrue(reader.findIntersect(List.of(point(1))).isEmpty());
    assertTrue(
        reader.rollbackPoint(point(1)).isEmpty(), "no forward rollback for a fell-behind peer");

    // A REORGED cursor (off-chain but at/after the anchor in slot) IS rolled back to the anchor —
    // the anchor is a genuine ancestor (the common ancestor of any rollback within the window).
    Point reorged = Point.at(slot(5) + 1, hash(99)); // slot 501 ≥ anchor slot 400, unknown hash
    assertEquals(Optional.of(point(4)), reader.rollbackPoint(reorged));

    // An on-chain cursor needs no rollback; the origin is always on chain.
    assertTrue(reader.rollbackPoint(point(5)).isEmpty());
    assertTrue(reader.rollbackPoint(Point.ORIGIN).isEmpty());
  }

  // ---- ADR-0020: a non-archival reader refuses origin-only sync ---------------------------------

  @Test
  void refusesOriginOnlySyncWhenItDoesNotHoldGenesis() {
    // A window that starts above block 0 (e.g. it scrolled past genesis) cannot honestly serve from
    // the origin — its oldest block would be a block-after-origin with a broken prevHash link.
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    reader.addBlock(new ChainDb.Block(5, slot(5), hash(5), hash(4), header(5), body(5)));
    reader.addBlock(block(6)); // links block 5 by construction

    assertFalse(reader.holdsGenesis());
    assertTrue(reader.findIntersect(List.of(Point.ORIGIN)).isEmpty(), "ADR-0020: refuse origin");
    assertTrue(
        reader.findIntersect(List.of(point(99), Point.ORIGIN)).isEmpty(),
        "no concrete match + origin, not anchored → not found");
  }

  @Test
  void servesOriginOnlySyncWhenItHoldsGenesis() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 4);

    assertTrue(reader.holdsGenesis());
    assertEquals(Optional.of(Point.ORIGIN), reader.findIntersect(List.of(Point.ORIGIN)));
    // The block after the origin is block 0.
    ServedHeader first = reader.nextHeader(Point.ORIGIN).orElseThrow();
    assertEquals(point(0), first.point());
    assertArrayEquals(header(0), first.header());
  }

  // ---- relaxed ingest: linkage is still required ------------------------------------------------

  @Test
  void addBlockThatDoesNotLinkTheTipIsRejected() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    assertTrue(reader.addBlock(block(0)));
    // Block 2 does not link the tip (block 0) — refused (relaxed ingest still keeps the chain
    // linked).
    assertFalse(reader.addBlock(block(2)));
    assertEquals(1, reader.headerCount());
    assertEquals(new Tip(point(0), 0), reader.tip());
  }

  // ---- event-driven awaitNextHeader -------------------------------------------------------------

  @Test
  void awaitNextHeaderReturnsImmediatelyWhenAHeaderIsAlreadyAvailable() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 2);
    ServedHeader next = reader.awaitNextHeader(point(0), Duration.ofSeconds(1)).orElseThrow();
    assertEquals(point(1), next.point());
  }

  @Test
  @Timeout(2)
  void awaitNextHeaderTimesOutAtTheTip() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 2);
    long start = System.nanoTime();
    assertTrue(reader.awaitNextHeader(point(2), Duration.ofMillis(150)).isEmpty());
    long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
    assertTrue(elapsedMs >= 140, "waited for roughly the timeout, was " + elapsedMs + "ms");
  }

  @Test
  @Timeout(5)
  void awaitNextHeaderWakesTheInstantTheChainGrows() throws Exception {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 2);

    CompletableFuture<Optional<ServedHeader>> parked =
        CompletableFuture.supplyAsync(
            () -> reader.awaitNextHeader(point(2), Duration.ofSeconds(4)));
    // Give the awaiter a moment to park, then grow the chain.
    Thread.sleep(100);
    reader.addBlock(block(3));

    Optional<ServedHeader> woken = parked.get(2, TimeUnit.SECONDS);
    assertEquals(point(3), woken.orElseThrow().point());
  }

  @Test
  @Timeout(5)
  void closeWakesParkedAwaiters() throws Exception {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 2);
    CompletableFuture<Optional<ServedHeader>> parked =
        CompletableFuture.supplyAsync(
            () -> reader.awaitNextHeader(point(2), Duration.ofSeconds(4)));
    Thread.sleep(100);
    reader.close();
    assertTrue(parked.get(2, TimeUnit.SECONDS).isEmpty(), "close releases the awaiter");
  }

  // ---- tipVersion bumps on growth (the event-driven signal) -------------------------------------

  @Test
  void tipVersionAdvancesOnGrowthAndRollback() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    long v0 = reader.tipVersion();
    addRange(reader, 0, 2);
    long v1 = reader.tipVersion();
    assertTrue(v1 > v0, "growth bumps the tip version");
    reader.rollbackTo(point(1));
    assertTrue(reader.tipVersion() > v1, "rollback bumps the tip version");
  }

  // ---- defensive copy: the served body is our cached array (BlockFetch streams it) --------------

  @Test
  void blockReturnsTheCachedBodyForRepeatedFetches() {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    addRange(reader, 0, 2);
    byte[] first = reader.block(point(1)).orElseThrow();
    byte[] second = reader.block(point(1)).orElseThrow();
    assertSame(first, second, "the body is served from the cache, not re-copied each fetch");
  }
}
