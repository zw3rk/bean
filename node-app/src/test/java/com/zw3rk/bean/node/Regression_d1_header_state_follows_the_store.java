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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * D1, at the step the single-peer follow runs per block ({@link
 * NodeFollower#checkHeaderThenAdopt}): the header state keeps a header only when the chain store
 * holds its block afterwards. {@link Regression_d1_first_followed_block_header_state} shows the
 * same through a whole follow.
 *
 * <p>The rule, at the pin (cardano-ledger a8202cd7f3): {@code prtlSeqChecks} ({@code
 * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Prtcl.hs:227-238}, the previous
 * hash comparison at {@code :233}) runs before the protocol transition that evolves the nonces
 * ({@code eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rules/Chain.hs:324-326}, then
 * {@code :362-368}), and a block that fails changes no state. A null prev_hash is {@code
 * GenesisHash}, which is the last applied hash only at the origin ({@code
 * libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:132-138, 459-461}). The relays'
 * revision (cardano-ledger-conway-1.22.1.0) has the same rule ({@code Rules/Prtcl.hs:232-243},
 * {@code Rules/Chain.hs:323-325} then {@code :362-368}, {@code BHeader.hs:127-133, 454-456}).
 *
 * <p>The store here is the one a snapshot boot opens: empty, its first block's parent the
 * snapshot's chain tip, exact chain-extension enforcement off. The monitor enforces, and its header
 * check is stood in by one that accepts, so the fold is what the tests observe.
 */
final class Regression_d1_header_state_follows_the_store {

  private static final byte[] ISSUER = filled(28, 0xA1);
  private static final byte[] GENESIS_MARKER = new byte[0]; // prev_hash decoded from CBOR null
  private static final byte[] SNAPSHOT_HASH = filled(32, 0x44);
  private static final long SNAPSHOT_BLOCK_NO = 40;
  private static final long SNAPSHOT_SLOT = 400;

  // -------------------------------------------------------- a first block the store refuses (−)

  /**
   * (−) The first block names the genesis. The store refuses it, and the header state is as it was
   * before the block: the block that does extend the snapshot point, at an earlier slot and from
   * the same issuer with a lower op-cert counter, is then checked and folded as on a monitor that
   * never saw the refused one.
   */
  @Test
  void aFirstBlockNamingTheGenesisLeavesTheHeaderStateAsItWas(@TempDir Path dir) {
    // HC11: counter 1, not 7. A first-seen counter above 1 is now itself a CONS-5 violation against
    // upstream's baseline 0, so 7 was refused by the header check before the store saw the block.
    // 1 still discriminates: leaked into the counter state, it makes the linking header's 0 a
    // violation (0 < 1), which the last assertion catches.
    BlockHeader refused = header(1, 500, GENESIS_MARKER, 0x21, 1);
    BlockHeader linking = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22, 0);
    AtomicInteger verified = new AtomicInteger();
    HeaderMonitor live = monitor(verified);
    try (ChainDb db = snapshotBootChain(dir)) {
      follow(db, live, refused);

      assertEquals(1, verified.get(), "precondition: the header reached the header check");
      assertTrue(db.tip().isEmpty(), "precondition: the chain store refused the block");
      assertEquals(seed(), live.nonces(), "a block the store refused is not in the nonces");

      follow(db, live, linking);

      HeaderMonitor reference = monitor(new AtomicInteger());
      reference.check(linking);
      assertArrayEquals(linking.headerHash(), db.tip().orElseThrow().hash(), "the store took it");
      assertEquals(2, verified.get(), "the linking header is checked, not skipped as a duplicate");
      assertEquals(reference.nonces(), live.nonces(), "the nonces are those of the stored chain");
      assertEquals(
          0, live.ocertViolationCount(), "the refused block left no op-cert counter behind");
    }
  }

  /** (−) The same for a first block that names a block other than the snapshot point. */
  @Test
  void aFirstBlockNamingAnotherBlockLeavesTheHeaderStateAsItWas(@TempDir Path dir) {
    BlockHeader refused = header(SNAPSHOT_BLOCK_NO + 2, 500, filled(32, 0x7E), 0x21, 0);
    HeaderMonitor live = monitor(new AtomicInteger());
    try (ChainDb db = snapshotBootChain(dir)) {
      follow(db, live, refused);

      assertTrue(db.tip().isEmpty(), "precondition: the chain store refused the block");
      assertEquals(seed(), live.nonces(), "a block the store refused is not in the nonces");
    }
  }

  /**
   * (−) The first block's adoption throws (the body check refused it, or the apply failed). The
   * block is not stored, so its header is not in the header state either, and the failure reaches
   * the caller unchanged.
   */
  @Test
  void aFirstBlockWhoseAdoptionThrowsLeavesTheHeaderStateAsItWas(@TempDir Path dir) {
    BlockHeader first = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22, 0);
    AtomicInteger verified = new AtomicInteger();
    HeaderMonitor live = monitor(verified);
    IllegalStateException bodyRefused = new IllegalStateException("the body check refused it");
    try (ChainDb db = snapshotBootChain(dir)) {
      IllegalStateException thrown =
          assertThrows(
              IllegalStateException.class,
              () ->
                  NodeFollower.checkHeaderThenAdopt(
                      db,
                      first,
                      live,
                      () -> {
                        throw bodyRefused;
                      }));

      assertSame(bodyRefused, thrown, "the failure reaches the caller unchanged");
      assertEquals(1, verified.get(), "precondition: the header reached the header check");
      assertTrue(db.tip().isEmpty(), "precondition: the block is not stored");
      assertEquals(seed(), live.nonces(), "a block that was not stored is not in the nonces");
    }
  }

  // ----------------------------------------------------------------- the valid neighbours (+)

  /** (+) A first block that extends the snapshot point is stored, and its header stays folded. */
  @Test
  void aFirstBlockThatExtendsTheSnapshotPointIsStoredAndFolded(@TempDir Path dir) {
    BlockHeader first = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22, 0);
    BlockHeader second = header(SNAPSHOT_BLOCK_NO + 2, 460, first.headerHash(), 0x23, 0);
    AtomicInteger verified = new AtomicInteger();
    HeaderMonitor live = monitor(verified);
    try (ChainDb db = snapshotBootChain(dir)) {
      follow(db, live, first);
      follow(db, live, second);

      HeaderMonitor reference = monitor(new AtomicInteger());
      reference.check(first);
      reference.check(second);
      assertArrayEquals(second.headerHash(), db.tip().orElseThrow().hash(), "both are stored");
      assertEquals(2, verified.get(), "each header is checked once");
      assertEquals(reference.nonces(), live.nonces(), "each stored block is folded once");
    }
  }

  /**
   * (+) A store opened without a snapshot point takes any first block (the legacy constructors).
   * Its header stays folded: the header state follows what the store did.
   */
  @Test
  void aStoreWithoutASnapshotPointKeepsTheFoldOfTheFirstBlockItTakes(@TempDir Path dir) {
    BlockHeader first = header(9, 450, filled(32, 0x7E), 0x22, 0);
    HeaderMonitor live = monitor(new AtomicInteger());
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      follow(db, live, first);

      HeaderMonitor reference = monitor(new AtomicInteger());
      reference.check(first);
      assertArrayEquals(first.headerHash(), db.tip().orElseThrow().hash(), "the store took it");
      assertEquals(reference.nonces(), live.nonces(), "a stored block's header stays folded");
    }
  }

  /**
   * (+) A block the store already holds, delivered again to a monitor that has not folded it (the
   * re-follow after a restart), is folded and stays folded: the store holds the block.
   */
  @Test
  void aStoredBlockDeliveredAgainIsFoldedByAMonitorThatHadNotSeenIt(@TempDir Path dir) {
    BlockHeader first = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22, 0);
    try (ChainDb db = snapshotBootChain(dir)) {
      follow(db, monitor(new AtomicInteger()), first);
      HeaderMonitor restarted = monitor(new AtomicInteger());

      follow(db, restarted, first);

      HeaderMonitor reference = monitor(new AtomicInteger());
      reference.check(first);
      assertEquals(reference.nonces(), restarted.nonces(), "the stored block is folded");
    }
  }

  /** (+) Without a monitor the block is adopted as before. */
  @Test
  void withoutAMonitorTheBlockIsAdopted(@TempDir Path dir) {
    BlockHeader first = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22, 0);
    try (ChainDb db = snapshotBootChain(dir)) {
      follow(db, null, first);

      assertArrayEquals(first.headerHash(), db.tip().orElseThrow().hash(), "the store took it");
    }
  }

  // ------------------------------------------------------------------------------- fixtures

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

  /**
   * The store as a snapshot boot opens it ({@code FullNodeMain.openChainDb}): empty, the snapshot's
   * chain tip the parent of its first block, exact chain-extension enforcement off (the default).
   */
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

  /**
   * An enforcing monitor at the snapshot point, over the Preview schedule. Its header check accepts
   * every header and counts it in {@code verified}.
   */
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

  /** A hand-built header: {@code vrf} makes its fold distinct, the raw bytes make its hash so. */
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
