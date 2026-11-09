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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD11 / ZD62: the snapshot-boot resume honours a persisted nonce checkpoint only when its state
 * corresponds to its point (the epoch it records is the epoch its slot falls in), as the
 * from-genesis branch already does. A poisoned sidecar left by an earlier bundle (the P4a outage:
 * "slot 2666222 (epoch 3)" for a slot in epoch 30) seeded every per-peer validator and the settled
 * checkpointer from an η evolved off a stale base, and every header was then rejected.
 */
final class Regression_zd11_zd62_nonce_checkpoint_must_pair_state_with_point {

  private static final int K = 3;
  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final long WINDOW = 34_560L;
  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final Point SNAPSHOT =
      Point.at(SnapshotBootFixture.SLOT, SyntheticConwayChain.filled(32, 0xAB));

  /** A store of 10 blocks above the snapshot and an honest checkpoint at its settled tip. */
  private record Node(ChainDb db, byte[] state, Path dir) implements AutoCloseable {

    static Node open(Path dir) throws IOException {
      Path state = dir.resolve("state");
      SnapshotBootFixture.writeState(state);
      ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), K);
      byte[] prev = SNAPSHOT.hash();
      for (int i = 0; i < 10; i++) {
        long blockNo = SnapshotBootFixture.BLOCK_NO + 1 + i;
        long slot = SnapshotBootFixture.SLOT + 20L + 20L * i;
        byte[] header =
            SyntheticConwayChain.ns8Header(blockNo, slot, prev, 0x30 + i, ISSUER, 7 + i);
        byte[] hash = BlockHeader.decode(header).headerHash();
        assertTrue(
            db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, header, new byte[] {1})));
        prev = hash;
      }
      db.awaitSettled();
      Node node = new Node(db, Files.readAllBytes(state), dir);
      MultiPeerFollowBoot.SnapshotSeed snap =
          MultiPeerFollowBoot.snapshotSeed(node.state, SNAPSHOT, db, dir);
      MultiPeerFollowBoot.settledNonceCheckpointer(snap, PREVIEW, WINDOW).advance(db);
      return node;
    }

    Path file() {
      return PraosNonceCheckpoint.defaultPath(dir);
    }

    PraosNonceCheckpoint onDisk() {
      return PraosNonceCheckpoint.readFrom(file()).orElseThrow();
    }

    /** Rewrite the checkpoint with its epoch moved by {@code skew}: state not at its point. */
    void poison(long skew) {
      PraosNonceCheckpoint c = onDisk();
      new PraosNonceCheckpoint(c.slot(), c.hash(), c.epoch() + skew, c.nonces(), c.opcertCounters())
          .writeTo(file());
    }

    @Override
    public void close() {
      db.close();
    }
  }

  @Test
  void anHonestCheckpointStillSeedsBothBranches(@TempDir Path dir) throws IOException {
    try (Node node = Node.open(dir)) {
      PraosNonceCheckpoint ck = node.onDisk();
      assertEquals(PREVIEW.epochOf(ck.slot()), ck.epoch(), "the fixture checkpoint is honest");

      Point validators =
          MultiPeerFollowBoot.snapshotSeed(node.state(), SNAPSHOT, node.db(), dir, PREVIEW)
              .seedPoint();
      Point settled =
          MultiPeerFollowBoot.settledSeed(node.state(), SNAPSHOT, node.db(), dir, PREVIEW)
              .seedPoint();

      assertEquals(Point.at(ck.slot(), ck.hash()), validators, "validators resume from it");
      assertEquals(Point.at(ck.slot(), ck.hash()), settled, "the settled checkpointer too");
    }
  }

  @Test
  void aCheckpointWhoseEpochIsNotItsSlotsEpochIsDiscardedByBothBranches(@TempDir Path dir)
      throws IOException {
    try (Node node = Node.open(dir)) {
      node.poison(7);

      MultiPeerFollowBoot.SnapshotSeed validators =
          MultiPeerFollowBoot.snapshotSeed(node.state(), SNAPSHOT, node.db(), dir, PREVIEW);
      MultiPeerFollowBoot.SnapshotSeed settled =
          MultiPeerFollowBoot.settledSeed(node.state(), SNAPSHOT, node.db(), dir, PREVIEW);

      assertEquals(SNAPSHOT, validators.seedPoint(), "ZD62: validators fall back to the snapshot");
      assertEquals(SNAPSHOT, settled.seedPoint(), "ZD11: so does the settled checkpointer");
      assertEquals(Long.MIN_VALUE, validators.seedBlockNo());
    }
  }
}
