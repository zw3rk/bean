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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HDR35-1: {@link NodeFollower#checkHeaderThenAdopt} snapshots the {@link HeaderMonitor} whenever
 * the header is fresh to the store — not just for the first block of an empty store — and restores
 * it when the store does not hold the block afterwards. On a non-empty chain a valid header whose
 * body adoption is refused (or throws) must not poison the monitor's live state.
 */
final class Regression_hdr35_1_header_state_restored_on_nonempty_store {

  private static final byte[] ISSUER = filled(28, 0xA1);
  private static final byte[] SNAPSHOT_HASH = filled(32, 0x44);
  private static final long SNAPSHOT_BLOCK_NO = 40;
  private static final long SNAPSHOT_SLOT = 400;

  /**
   * (−) A fresh header on a non-empty store whose adoption stores nothing leaves the header state
   * as it was before the check.
   */
  @Test
  void aRefusedBlockOnANonEmptyStoreLeavesTheHeaderStateAsItWas(@TempDir Path dir) {
    BlockHeader first = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22, 0);
    BlockHeader refused = header(SNAPSHOT_BLOCK_NO + 2, 460, first.headerHash(), 0x23, 0);
    AtomicInteger verified = new AtomicInteger();
    HeaderMonitor live = monitor(verified);
    try (ChainDb db = snapshotBootChain(dir)) {
      follow(db, live, first);
      assertArrayEquals(first.headerHash(), db.tip().orElseThrow().hash(), "precondition");

      NodeFollower.checkHeaderThenAdopt(db, refused, live, () -> {});

      assertEquals(2, verified.get(), "precondition: the refused header reached the check");
      assertArrayEquals(first.headerHash(), db.tip().orElseThrow().hash(), "nothing was adopted");
      HeaderMonitor reference = monitor(new AtomicInteger());
      reference.check(first);
      assertEquals(reference.nonces(), live.nonces(), "the refused header was rolled back");
      assertEquals(0, live.ocertViolationCount(), "the refused header left no op-cert behind");
    }
  }

  /** (−) The same when the adoption throws: the failure propagates and the state is restored. */
  @Test
  void aThrowingAdoptionOnANonEmptyStoreLeavesTheHeaderStateAsItWas(@TempDir Path dir) {
    BlockHeader first = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22, 0);
    BlockHeader refused = header(SNAPSHOT_BLOCK_NO + 2, 460, first.headerHash(), 0x23, 0);
    HeaderMonitor live = monitor(new AtomicInteger());
    IllegalStateException bodyRefused = new IllegalStateException("the body check refused it");
    try (ChainDb db = snapshotBootChain(dir)) {
      follow(db, live, first);

      IllegalStateException thrown =
          assertThrows(
              IllegalStateException.class,
              () ->
                  NodeFollower.checkHeaderThenAdopt(
                      db,
                      refused,
                      live,
                      () -> {
                        throw bodyRefused;
                      }));

      assertSame(bodyRefused, thrown, "the failure reaches the caller unchanged");
      HeaderMonitor reference = monitor(new AtomicInteger());
      reference.check(first);
      assertEquals(reference.nonces(), live.nonces(), "the refused header was rolled back");
    }
  }

  /** (+) A fresh header the store takes stays folded — the restore must not fire when stored. */
  @Test
  void aStoredBlockOnANonEmptyStoreStaysFolded(@TempDir Path dir) {
    BlockHeader first = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22, 0);
    BlockHeader second = header(SNAPSHOT_BLOCK_NO + 2, 460, first.headerHash(), 0x23, 0);
    HeaderMonitor live = monitor(new AtomicInteger());
    try (ChainDb db = snapshotBootChain(dir)) {
      follow(db, live, first);
      follow(db, live, second);

      assertArrayEquals(second.headerHash(), db.tip().orElseThrow().hash(), "both are stored");
      HeaderMonitor reference = monitor(new AtomicInteger());
      reference.check(first);
      reference.check(second);
      assertEquals(reference.nonces(), live.nonces(), "each stored block is folded once");
    }
  }

  /** One step of the follow: check the header, then offer the block to the chain store. */
  private static void follow(ChainDb db, HeaderMonitor monitor, BlockHeader header) {
    byte[] body = new byte[] {0x01};
    ChainDb.Block block =
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            header.rawHeader(),
            body);
    NodeFollower.checkHeaderThenAdopt(
        db,
        header,
        monitor,
        () ->
            NodeFollower.persistFollowedBlock(
                db, null, new LedgerPoint(header.slot(), header.headerHash()), block, body));
  }

  private static ChainDb snapshotBootChain(Path dir) {
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable")),
        2160,
        new ChainExtension.Parent(SNAPSHOT_BLOCK_NO, SNAPSHOT_SLOT, SNAPSHOT_HASH),
        false);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static HeaderMonitor monitor(AtomicInteger verified) {
    HeaderMonitor monitor =
        new HeaderMonitor(
            seed(),
            0L,
            EpochSchedule.forNetwork("preview"),
            new PoolDistribution(List.of(), 0L),
            Map.of(),
            Ratio.of(1, 20),
            HeaderMonitor.randomnessStabilisationWindow(432),
            129_600,
            62,
            (raw, nonce, sigma, f, kesPeriod, kesEvolutions, leadership, vrfHash) -> {
              verified.incrementAndGet();
              return true;
            });
    monitor.setEnforce(true);
    return monitor;
  }

  private static BlockHeader header(
      long blockNo, long slot, byte[] prevHash, int vrf, long opcertCounter) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        prevHash,
        ISSUER,
        filled(64, vrf),
        1L,
        filled(32, 0x44),
        opcertCounter,
        9L,
        0L,
        new byte[] {(byte) vrf, (byte) (slot >> 8), (byte) slot, (byte) blockNo});
  }
}
