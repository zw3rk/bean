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
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P0 tentative-header diffusion pipelining: a Praos-validated, body-hash-verified single-block
 * forward extension is announced to downstream ChainSync peers <em>before</em> ledger validation
 * commits it — and settles cleanly on the verdict. Covers the serve-before-commit fast path, the
 * commit (no duplicate {@code RollForward}), the ledger-reject rollback, the fork/non-contiguous
 * refusal with post-commit fallback, and the kill-switch regression.
 */
final class TentativeHeaderPipeliningTest {

  private static final String KILL_SWITCH = "cardano.bean.diffusion.tentativeHeaders";

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static BlockHeader header(long blockNo, long slot, byte[] prev, byte tag) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        prev,
        new byte[28],
        new byte[32],
        128L,
        hash(200),
        1L,
        9L,
        0L,
        new byte[] {tag, (byte) (tag + 1), (byte) (tag + 2)});
  }

  private static ChainDb.Block stored(BlockHeader h, byte[] body) {
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(),
        TentativeHeaderPipelining.ns8HeaderOf(h), body);
  }

  /** A two-block chain (block 0 rooted, block 1 the tip); k keeps everything volatile. */
  private static ChainDb openTip1(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8);
    db.addBlock(new ChainDb.Block(0, 0, hash(0), new byte[0], new byte[] {100}, new byte[] {0}));
    db.addBlock(
        new ChainDb.Block(1, 100, hash(1), hash(0), new byte[] {101}, new byte[] {1}));
    return db;
  }

  private static Point tipPoint() {
    return Point.at(100, hash(1));
  }

  @Test
  void forwardExtensionIsServedTentativelyBeforeCommit(@TempDir Path dir) {
    try (ChainDb db = openTip1(dir)) {
      AtomicInteger pokes = new AtomicInteger();
      TentativeHeaderPipelining tentative = new TentativeHeaderPipelining(pokes::incrementAndGet);
      ChainDbChainReader reader = new ChainDbChainReader(db, false, null, tentative);
      BlockHeader h2 = header(2, 200, hash(1), (byte) 7);
      byte[] body2 = new byte[] {7, 7, 7, 7};

      assertTrue(tentative.maybePublish(h2, body2, db), "contiguous tip extension must publish");
      assertEquals(1, pokes.get(), "the publish pokes parked tip waiters");
      assertEquals(
          Optional.of(Point.at(200, h2.headerHash())), tentative.pendingPoint());

      // The downstream peer parked at our tip is rolled forward NOW — ledger validation has not
      // run (the hash is absent from the store) yet both header and body are already servable.
      Optional<ChainReader.ServedHeader> rolled = reader.nextHeader(tipPoint());
      assertTrue(rolled.isPresent(), "tentative RollForward past the tip cursor");
      assertEquals(Point.at(200, h2.headerHash()), rolled.get().point());
      assertArrayEquals(
          TentativeHeaderPipelining.ns8HeaderOf(h2), rolled.get().header());
      assertArrayEquals(
          body2, reader.block(rolled.get().point()).orElseThrow(),
          "the tentative body is BlockFetch-servable pre-commit");
      assertFalse(
          db.contains(h2.headerHash()), "ledger validation has not committed the block yet");
      assertEquals(
          body2.length, reader.blockSize(rolled.get().point()).orElseThrow());
      assertTrue(
          reader.servesCursor(rolled.get().point()),
          "a peer parked on the pending tentative tip is serveable");
    }
  }

  @Test
  void committedTentativeIsNotReAnnounced(@TempDir Path dir) {
    try (ChainDb db = openTip1(dir)) {
      TentativeHeaderPipelining tentative = new TentativeHeaderPipelining(() -> {});
      ChainDbChainReader reader = new ChainDbChainReader(db, false, null, tentative);
      BlockHeader h2 = header(2, 200, hash(1), (byte) 7);
      byte[] body2 = new byte[] {7, 7, 7, 7};
      assertTrue(tentative.maybePublish(h2, body2, db));
      Point tentPoint = Point.at(200, h2.headerHash());

      // The verdict lands: ledger adopts the block, the follower reconciles.
      db.addBlock(stored(h2, body2));
      tentative.reconcile(db);

      assertTrue(tentative.pendingPoint().isEmpty(), "the commit drops the publication");
      // The peer that already received the tentative RollForward stays parked on the same point —
      // served byte-identical content from the chain now, never a second RollForward.
      Optional<ChainReader.ServedHeader> served = reader.nextHeader(tipPoint());
      assertTrue(served.isPresent());
      assertEquals(tentPoint, served.get().point());
      assertArrayEquals(
          TentativeHeaderPipelining.ns8HeaderOf(h2),
          served.get().header(),
          "the commit serves byte-identical content to the tentative announce");
      assertTrue(
          reader.nextHeader(tentPoint).isEmpty(),
          "no duplicate RollForward once the tentative block is canonical");
      assertTrue(
          reader.rollbackPoint(tentPoint).isEmpty(),
          "a committed cursor is on chain — never a rollback target");
    }
  }

  @Test
  void rejectedTentativeRollsBackToCanonicalTip(@TempDir Path dir) {
    try (ChainDb db = openTip1(dir)) {
      AtomicInteger pokes = new AtomicInteger();
      TentativeHeaderPipelining tentative = new TentativeHeaderPipelining(pokes::incrementAndGet);
      ChainDbChainReader reader = new ChainDbChainReader(db, false, null, tentative);
      BlockHeader h2 = header(2, 200, hash(1), (byte) 7);
      assertTrue(tentative.maybePublish(h2, new byte[] {7, 7, 7, 7}, db));
      Point tentPoint = Point.at(200, h2.headerHash());
      int pokesAfterPublish = pokes.get();

      // The verdict lands: ledger rejects the block — nothing is committed, the follower
      // reconciles, and the served peer gets a clean RollBackward to the canonical tip.
      tentative.reconcile(db);

      assertTrue(pokes.get() > pokesAfterPublish, "the reject pokes parked tip waiters");
      assertEquals(
          Optional.of(tipPoint()),
          reader.rollbackPoint(tentPoint),
          "the rejected tentative cursor rolls back to the canonical tip");
      assertTrue(
          reader.nextHeader(tipPoint()).isEmpty(),
          "the cleared tentative header is never served");
      assertTrue(reader.block(tentPoint).isEmpty(), "the rejected body is never served");
    }
  }

  @Test
  void forkHeaderIsNeverTentativeAndFallsBackToPostCommitServe(@TempDir Path dir) {
    try (ChainDb db = openTip1(dir)) {
      TentativeHeaderPipelining tentative = new TentativeHeaderPipelining(() -> {});
      ChainDbChainReader reader = new ChainDbChainReader(db, false, null, tentative);

      // A competing fork (extends block 0, not our tip) and a gapped header (unknown parent) are
      // never announced tentatively — only a contiguous single-block tip extension is.
      assertFalse(
          tentative.maybePublish(header(2, 200, hash(0), (byte) 9), new byte[] {9}, db),
          "a fork header must not publish tentatively");
      assertFalse(
          tentative.maybePublish(header(5, 500, hash(99), (byte) 11), new byte[] {11}, db),
          "a non-contiguous header must not publish tentatively");
      assertTrue(
          reader.nextHeader(tipPoint()).isEmpty(),
          "nothing tentative is served past the tip cursor");

      // The normal post-commit path is untouched: once the contiguous block is adopted, the same
      // reader serves it from the chain without any tentative publication.
      BlockHeader h2 = header(2, 200, hash(1), (byte) 7);
      byte[] body2 = new byte[] {7, 7, 7, 7};
      db.addBlock(stored(h2, body2));
      tentative.reconcile(db); // no-op: nothing was published
      Optional<ChainReader.ServedHeader> served = reader.nextHeader(tipPoint());
      assertTrue(served.isPresent(), "post-commit serving still works after a refused tentative");
      assertEquals(Point.at(200, h2.headerHash()), served.get().point());
      assertArrayEquals(body2, reader.block(served.get().point()).orElseThrow());
    }
  }

  @Test
  void killSwitchKeepsTentativeForwardingCompletelyInert(@TempDir Path dir) {
    String saved = System.getProperty(KILL_SWITCH);
    System.setProperty(KILL_SWITCH, "false");
    try (ChainDb db = openTip1(dir)) {
      assertFalse(TentativeHeaderPipelining.enabled(), "the kill-switch must read live");
      AtomicInteger pokes = new AtomicInteger();
      TentativeHeaderPipelining tentative = new TentativeHeaderPipelining(pokes::incrementAndGet);
      ChainDbChainReader reader = new ChainDbChainReader(db, false, null, tentative);
      BlockHeader h2 = header(2, 200, hash(1), (byte) 7);
      byte[] body2 = new byte[] {7, 7, 7, 7};

      assertFalse(
          tentative.maybePublish(h2, body2, db), "a disabled switch never publishes");
      assertEquals(0, pokes.get(), "a disabled switch never pokes tip waiters");
      assertTrue(tentative.pendingPoint().isEmpty());
      assertTrue(
          reader.nextHeader(tipPoint()).isEmpty(), "no tentative RollForward while disabled");
      assertTrue(
          reader.block(Point.at(200, h2.headerHash())).isEmpty(),
          "no tentative body while disabled");

      // Post-commit serving is unaffected by the switch: adoption still diffuses the block.
      db.addBlock(stored(h2, body2));
      tentative.reconcile(db);
      assertTrue(
          reader.nextHeader(tipPoint()).isPresent(),
          "post-commit serving works with the switch off");
    } finally {
      if (saved == null) {
        System.clearProperty(KILL_SWITCH);
      } else {
        System.setProperty(KILL_SWITCH, saved);
      }
    }
  }
}
