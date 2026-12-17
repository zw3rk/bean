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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.SealPolicy;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The relay's view of the chain. Focused on the origin-intersect rule (ADR-0013 §4): a
 * snapshot-bootstrapped or front-pruned store does not hold genesis and must decline an origin-only
 * sync (IntersectNotFound), while a caught-up peer offering a recent on-chain point is always
 * served — and a genesis-rooted store still offers the origin.
 */
final class ChainDbChainReaderTest {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  private static ChainDb open(Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  @Test
  void genesisRootedStoreOffersOrigin(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i)); // rooted at block 0
      }
      ChainDbChainReader reader = new ChainDbChainReader(db);
      Optional<Point> r = reader.findIntersect(List.of(Point.ORIGIN));
      assertTrue(r.isPresent(), "a genesis-rooted store can serve from origin");
      assertTrue(r.get().isOrigin());
    }
  }

  @Test
  void nonGenesisStoreDeclinesAnOriginOnlySync(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      // A snapshot-bootstrapped chain rooted at block 10 (block 10 settles, 11/12 volatile).
      db.addBlock(
          new ChainDb.Block(10, 1000, hash(10), hash(9), new byte[] {110}, new byte[] {10}));
      db.addBlock(
          new ChainDb.Block(11, 1100, hash(11), hash(10), new byte[] {111}, new byte[] {11}));
      db.addBlock(
          new ChainDb.Block(12, 1200, hash(12), hash(11), new byte[] {112}, new byte[] {12}));
      ChainDbChainReader reader = new ChainDbChainReader(db);
      assertTrue(
          reader.findIntersect(List.of(Point.ORIGIN)).isEmpty(),
          "a non-genesis-rooted store must report IntersectNotFound for an origin-only offer");
      assertFalse(
          reader.servesCursor(Point.ORIGIN),
          "the same strict reader must not park ChainSync forever at an unservable origin");
    }
  }

  @Test
  void backfillReaderServesOurRecentChainFromOriginToTheAuthenticatedRelay(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      // A snapshot-bootstrapped chain rooted at block 10 (block 10 settles, 11/12 volatile).
      db.addBlock(
          new ChainDb.Block(10, 1000, hash(10), hash(9), new byte[] {110}, new byte[] {10}));
      db.addBlock(
          new ChainDb.Block(11, 1100, hash(11), hash(10), new byte[] {111}, new byte[] {11}));
      db.addBlock(
          new ChainDb.Block(12, 1200, hash(12), hash(11), new byte[] {112}, new byte[] {12}));
      db.awaitSettled(); // block 10 durable in the immutable store; 11/12 stay volatile

      // ADR-0020-strict (every public / N2C reader): an origin-only sync is still refused.
      assertTrue(
          new ChainDbChainReader(db).findIntersect(List.of(Point.ORIGIN)).isEmpty(),
          "the strict reader still refuses origin (ADR-0020 unchanged)");

      // The BACKFILL reader (served only over our authenticated relay link): origin is accepted and
      // the settled tip (block 10) is the block-after-origin, then the volatile fragment forward.
      ChainDbChainReader backfill = new ChainDbChainReader(db, true);
      Optional<Point> origin = backfill.findIntersect(List.of(Point.ORIGIN));
      assertTrue(origin.isPresent() && origin.get().isOrigin(), "backfill accepts an origin sync");
      assertTrue(backfill.servesCursor(Point.ORIGIN), "backfill can advance an origin cursor");

      Optional<ChainReader.ServedHeader> first = backfill.nextHeader(Point.ORIGIN);
      assertTrue(first.isPresent(), "backfill serves a block-after-origin");
      assertArrayEquals(
          hash(10),
          first.get().point().hash(),
          "origin-successor = the settled immutable tip (10)");
      Optional<ChainReader.ServedHeader> second = backfill.nextHeader(first.get().point());
      assertTrue(second.isPresent());
      assertArrayEquals(
          hash(11),
          second.get().point().hash(),
          "then it walks the volatile fragment forward (11)");
    }
  }

  @Test
  void stillServesACaughtUpPeersRecentPoint(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      // Non-genesis chain, but the peer offers a recent on-chain point alongside origin.
      db.addBlock(
          new ChainDb.Block(10, 1000, hash(10), hash(9), new byte[] {110}, new byte[] {10}));
      db.addBlock(
          new ChainDb.Block(11, 1100, hash(11), hash(10), new byte[] {111}, new byte[] {11}));
      ChainDbChainReader reader = new ChainDbChainReader(db);
      Optional<Point> r = reader.findIntersect(List.of(Point.at(1100, hash(11)), Point.ORIGIN));
      assertTrue(r.isPresent(), "a recent on-chain point is always served");
      assertEquals(1100, r.get().slotNo());
      assertArrayEquals(hash(11), r.get().hash());
    }
  }

  @Test
  void genesisRootedEmptyStoreKeepsAnOriginCursorServeable(@TempDir Path dir) {
    // Round 11 item 1 (red first): a from-genesis boot with nothing stored yet. findIntersect
    // already answers ORIGIN (liveness hole 2), so the peer's cursor IS the origin — the reader
    // must report it serveable so the responder parks (AwaitReply) instead of ending the session
    // (DIFF-1). Upstream blocks and waits for the chain to change here (chainSyncServerForFollower
    // at release-ouroboros-consensus-5.4.0.1: "Follower is at the head, we have to block and wait
    // for the chain to change").
    try (ChainDb db = open(dir, 2)) {
      ChainDbChainReader reader = new ChainDbChainReader(db, false, null, true);
      Optional<Point> r = reader.findIntersect(List.of(Point.ORIGIN));
      assertTrue(
          r.isPresent() && r.get().isOrigin(),
          "an empty genesis-rooted store intersects at origin (liveness hole 2)");
      assertTrue(
          reader.servesCursor(Point.ORIGIN),
          "an empty genesis-rooted store must park an origin cursor (AwaitReply), not end it");
      // A strict (snapshot-seeded / non-archival) empty store keeps refusing, exactly as today
      // (ADR-0020): genesisRooted is false there.
      ChainDbChainReader strict = new ChainDbChainReader(db);
      assertTrue(
          strict.findIntersect(List.of(Point.ORIGIN)).isEmpty(),
          "a strict empty store still reports IntersectNotFound for origin (ADR-0020 unchanged)");
      assertFalse(
          strict.servesCursor(Point.ORIGIN),
          "a strict empty store still ends an unserveable origin cursor (DIFF-1 unchanged)");
    }
  }

  /**
   * The outbound-duplex reader MultiPeerFollowBoot builds for a snapshot-less from-genesis boot
   * (5-arg construction, genesisRooted=true): a full-duplex peer (e.g. Dingo) runs its own
   * ChainSync client on the same mux and offers origin while our store is empty; answering
   * IntersectNotFound makes it tear the connection down, aborting our follow fragment too.
   */
  @Test
  void multiPeerDuplexReaderOnFromGenesisBootServesOriginWhileEmpty(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      ChainDbChainReader duplex = new ChainDbChainReader(db, false, null, null, true);
      Optional<Point> r = duplex.findIntersect(List.of(Point.ORIGIN));
      assertTrue(
          r.isPresent() && r.get().isOrigin(),
          "the from-genesis multi-peer duplex reader must intersect at origin while empty");
      assertTrue(
          duplex.servesCursor(Point.ORIGIN),
          "the from-genesis multi-peer duplex reader must park an origin cursor, not end it");
    }
  }

  @Test
  void tipFindIntersectRollbackPointServesCursorAndNextHeaderDoNotReadSettledBlockBodies(
      @TempDir Path dir) {
    // Open ImmutableDb with a SettledContentVerifier that rejects EVERY block body. Any settled
    // body read (get/atNumber/next/tip) throws StorageException and increments bodyReadCount().
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"), block -> false);
    try (ChainDb db = new ChainDb(immutable, 1)) {
      db.addBlock(new ChainDb.Block(0, 0, hash(0), new byte[0], new byte[] {100}, new byte[] {0}));
      db.addBlock(new ChainDb.Block(1, 100, hash(1), hash(0), new byte[] {101}, new byte[] {1}));
      db.addBlock(new ChainDb.Block(2, 200, hash(2), hash(1), new byte[] {102}, new byte[] {2}));
      db.awaitSettled();

      ChainDbChainReader reader = new ChainDbChainReader(db);

      // 1. tip() when volatile fragment is non-empty (block 2) and when volatile fragment is empty
      // (after rolling back to settled tip block 1, IF-BFPRE-3).
      assertEquals(2L, reader.tip().blockNo());
      assertArrayEquals(hash(2), reader.tip().point().hash());

      // 2. extensionParent on a settled block is index-only (ROLLSPLIT-3).
      var extParent0 = db.extensionParent(hash(0));
      assertTrue(extParent0.isPresent());
      assertEquals(0L, extParent0.get().blockNo());
      assertEquals(0L, extParent0.get().slotNo());
      assertArrayEquals(hash(0), extParent0.get().hash());

      // 3. findIntersect on a settled point (block 0).
      Optional<Point> intersect = reader.findIntersect(List.of(Point.at(0, hash(0))));
      assertTrue(intersect.isPresent());
      assertEquals(0, intersect.get().slotNo());
      assertArrayEquals(hash(0), intersect.get().hash());

      // 4. servesCursor on a settled point (block 0).
      assertTrue(reader.servesCursor(Point.at(0, hash(0))));
      assertFalse(reader.servesCursor(Point.at(999, hash(99))));

      // 5. rollbackPoint on a retained settled point (block 0) and on an evicted point (hash 99).
      assertEquals(Optional.empty(), reader.rollbackPoint(Point.at(0, hash(0))));
      Optional<Point> rb = reader.rollbackPoint(Point.at(999, hash(99)));
      assertTrue(rb.isPresent());
      assertEquals(100, rb.get().slotNo());
      assertArrayEquals(hash(1), rb.get().hash());

      // 6. nextHeader across settled blocks (origin -> 0 -> 1 -> 2).
      Optional<ChainReader.ServedHeader> h0 = reader.nextHeader(Point.ORIGIN);
      assertTrue(h0.isPresent());
      assertArrayEquals(new byte[] {100}, h0.get().header());
      Optional<ChainReader.ServedHeader> h1 = reader.nextHeader(h0.get().point());
      assertTrue(h1.isPresent());
      assertArrayEquals(new byte[] {101}, h1.get().header());
      Optional<ChainReader.ServedHeader> h2 = reader.nextHeader(h1.get().point());
      assertTrue(h2.isPresent());
      assertArrayEquals(new byte[] {102}, h2.get().header());

      // 7. Clear the volatile fragment back to the settled tip (block 1) and verify reader.tip()
      // still resolves from the settled tip's index entry without reading or verifying its body
      // (IF-BFPRE-3).
      assertTrue(db.rollbackTo(hash(1), false));
      assertEquals(1L, reader.tip().blockNo());
      assertEquals(100L, reader.tip().point().slotNo());
      assertArrayEquals(hash(1), reader.tip().point().hash());

      assertEquals(
          0L,
          immutable.bodyReadCount(),
          "ChainSync / preflight / extensionParent operations must not read settled block bodies");

      // And header-only reads must NOT mark the entry verified: a subsequent full body read via
      // block() still runs SettledContentVerifier and fails closed with StorageException.
      org.junit.jupiter.api.Assertions.assertThrows(
          com.zw3rk.bean.storage.StorageException.class, () -> reader.block(Point.at(0, hash(0))));
    }
  }

  private static ChainDb threeBlockChain(Path dir) {
    // A snapshot-bootstrapped chain rooted at block 10 (blocks 10/11/12 at slots 1000/1100/1200).
    ChainDb db = open(dir, 2);
    db.addBlock(new ChainDb.Block(10, 1000, hash(10), hash(9), new byte[] {110}, new byte[] {10}));
    db.addBlock(new ChainDb.Block(11, 1100, hash(11), hash(10), new byte[] {111}, new byte[] {11}));
    db.addBlock(new ChainDb.Block(12, 1200, hash(12), hash(11), new byte[] {112}, new byte[] {12}));
    return db;
  }

  /**
   * STO40-1 (+): a correctly paired {@code (slotNo, hash)} still intersects, remapped from our
   * chain.
   */
  @Test
  void findIntersectAcceptsASlotMatchingPoint(@TempDir Path dir) {
    try (ChainDb db = threeBlockChain(dir)) {
      ChainDbChainReader reader = new ChainDbChainReader(db);
      Optional<Point> r = reader.findIntersect(List.of(Point.at(1100, hash(11))));
      assertTrue(r.isPresent(), "a slot-matching offered point intersects");
      assertEquals(1100L, r.get().slotNo());
      assertArrayEquals(hash(11), r.get().hash());
    }
  }

  /**
   * STO40-1 (−): a known hash paired with a wrong slot is rejected — even when it names the newest
   * block, the reader falls back to a valid offered point instead of returning the unoffered {@code
   * (actualSlot, knownHash)}.
   */
  @Test
  void findIntersectRejectsAKnownHashWithTheWrongSlot(@TempDir Path dir) {
    try (ChainDb db = threeBlockChain(dir)) {
      ChainDbChainReader reader = new ChainDbChainReader(db);
      Optional<Point> r =
          reader.findIntersect(List.of(Point.at(9999, hash(12)), Point.at(1100, hash(11))));
      assertTrue(r.isPresent(), "the valid fallback still intersects");
      assertEquals(1100L, r.get().slotNo(), "the wrong-slot hash must not win");
      assertArrayEquals(hash(11), r.get().hash());
    }
  }

  /** STO40-1 (−): a wrong-slot-only offer intersects nothing (and no origin was offered). */
  @Test
  void findIntersectWithOnlyAWrongSlotPointIsEmpty(@TempDir Path dir) {
    try (ChainDb db = threeBlockChain(dir)) {
      ChainDbChainReader reader = new ChainDbChainReader(db);
      assertTrue(
          reader.findIntersect(List.of(Point.at(9999, hash(12)))).isEmpty(),
          "a known hash with the wrong slot is not an intersection");
    }
  }

  /**
   * F-intersect liveness hole 2 (+): a from-genesis boot with NOTHING stored yet must still
   * intersect at an offered origin — on a genesis-rooted network the origin is an ancestor of every
   * chain. Only the explicitly genesisRooted reader answers.
   */
  @Test
  void emptyGenesisRootedStoreOffersOrigin(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      ChainDbChainReader reader = new ChainDbChainReader(db, false, null, true);
      Optional<Point> r = reader.findIntersect(List.of(Point.ORIGIN));
      assertTrue(r.isPresent(), "an empty genesis-rooted store honestly intersects at the origin");
      assertTrue(r.get().isOrigin());
      assertTrue(
          reader.servesCursor(Point.ORIGIN),
          "an empty genesis-rooted store must serve ORIGIN so ChainSync parks instead of closing");
      // The flag never invents an intersection: an unoffered origin is still refused.
      assertTrue(
          reader.findIntersect(List.of(Point.at(100, hash(0)))).isEmpty(),
          "an unoffered origin is still refused");
    }
  }

  /**
   * F-intersect liveness hole 2 (−): an empty store that may be snapshot-rooted keeps refusing —
   * the default (and an explicit {@code false}) stays ADR-0020-strict.
   */
  @Test
  void emptySnapshotRootedStoreStillRefusesOrigin(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      ChainDbChainReader defaultReader = new ChainDbChainReader(db);
      assertTrue(
          defaultReader.findIntersect(List.of(Point.ORIGIN)).isEmpty(),
          "an empty snapshot-rooted store must still report IntersectNotFound");
      assertFalse(
          defaultReader.servesCursor(Point.ORIGIN),
          "an empty snapshot-rooted store must not serve ORIGIN");
      ChainDbChainReader explicitFalse = new ChainDbChainReader(db, false, null, false);
      assertTrue(
          explicitFalse.findIntersect(List.of(Point.ORIGIN)).isEmpty(),
          "explicit genesisRooted=false refuses too");
      assertFalse(
          explicitFalse.servesCursor(Point.ORIGIN),
          "explicit genesisRooted=false must not serve ORIGIN");
    }
  }

  /**
   * F-intersect liveness hole 2 (−): the flag rescues ONLY the empty store. A store whose genesis
   * prefix was front-pruned (history retention) still refuses, even to a genesisRooted reader.
   */
  @Test
  void prunedStoreStillRefusesOriginEvenWhenGenesisRooted(@TempDir Path dir) {
    // One segment per 10-slot chunk, so pruneBelow can drop the genesis chunk alone.
    ImmutableDb immutable =
        new ImmutableDb(dir.resolve("immutable"), new SealPolicy(Long.MAX_VALUE, 10, 0));
    try (ChainDb db = new ChainDb(immutable, 1)) {
      for (int i = 0; i < 3; i++) {
        db.addBlock(block(i)); // slots 0/100/200, rooted at block 0
      }
      db.awaitSettled();
      assertTrue(db.holdsGenesis(), "precondition: the intact store holds genesis");
      db.pruneBelow(100); // drop the genesis chunk; the first retained block is block 1
      assertFalse(db.holdsGenesis(), "the pruned store must not hold genesis");
      assertTrue(db.size() > 0, "the pruned store is non-empty");
      assertEquals(100L, db.firstSlot().orElseThrow(), "only the genesis chunk was pruned");
      ChainDbChainReader genesisReader = new ChainDbChainReader(db, false, null, true);
      assertTrue(
          genesisReader.findIntersect(List.of(Point.ORIGIN)).isEmpty(),
          "a pruned store must still refuse the origin even when genesisRooted");
      assertFalse(
          genesisReader.servesCursor(Point.ORIGIN),
          "a pruned store must not serve ORIGIN even when genesisRooted");
      ChainDbChainReader defaultReader = new ChainDbChainReader(db);
      assertTrue(
          defaultReader.findIntersect(List.of(Point.ORIGIN)).isEmpty(),
          "and the default reader refuses too (unchanged)");
      assertFalse(
          defaultReader.servesCursor(Point.ORIGIN), "and the default reader must not serve ORIGIN");
    }
  }
}
