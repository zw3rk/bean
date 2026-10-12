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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream FS-W4b: the seed of the settled nonce checkpointer ({@link
 * MultiPeerFollowBoot#settledSeed}) against the seed of the per-peer validators ({@link
 * MultiPeerFollowBoot#snapshotSeed}), over a real {@link ChainDb} with k = {@value #K}.
 *
 * <p>The settled catch-up stage ends with a nonce checkpoint at its handoff block H, the chain tip.
 * The validators must start there (FS-W4). The settled checkpointer must not: its cursor would be
 * above the settled tip for k blocks, and for that long the node would write no settled nonce
 * checkpoint, hence no ledger checkpoint and no pulser sidecar (the gap of {@code
 * reports/fs-parity-settled-checkpoint.md}).
 */
final class Regression_fs_w4b_settled_nonce_seed {

  private static final int K = 3;
  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final long WINDOW = 34_560L;
  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final Point SNAPSHOT =
      Point.at(SnapshotBootFixture.SLOT, SyntheticConwayChain.filled(32, 0xAB));

  /** A store with k = {@value #K}, the snapshot state, and the one nonce file of its directory. */
  private record Node(ChainDb db, byte[] state, Path dir, List<StoredBlock> blocks)
      implements AutoCloseable {

    static Node open(Path dir) throws IOException {
      Path state = dir.resolve("state");
      SnapshotBootFixture.writeState(state);
      return new Node(
          new ChainDb(new ImmutableDb(dir.resolve("chain.db")), K),
          Files.readAllBytes(state),
          dir,
          new ArrayList<>());
    }

    /**
     * Append {@code n} linked blocks after the snapshot slot; the first links onto {@code root}.
     */
    Node extend(byte[] root, int n) {
      return extend(root, n, SnapshotBootFixture.SLOT + 20L);
    }

    /** As above, with the first block of the store at {@code firstSlot}; 20 slots apart. */
    Node extend(byte[] root, int n, long firstSlot) {
      for (int i = 0; i < n; i++) {
        int at = blocks.size();
        byte[] prev = at == 0 ? root : blocks.get(at - 1).hash();
        long blockNo = SnapshotBootFixture.BLOCK_NO + 1 + at;
        long slot = firstSlot + 20L * at;
        byte[] ns8 = SyntheticConwayChain.ns8Header(blockNo, slot, prev, 0x30 + at, ISSUER, 7 + at);
        byte[] hash = BlockHeader.decode(ns8).headerHash();
        assertTrue(db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, ns8, new byte[] {1})));
        blocks.add(db.get(hash).orElseThrow());
      }
      db.awaitSettled();
      return this;
    }

    Path file() {
      return PraosNonceCheckpoint.defaultPath(dir);
    }

    PraosNonceCheckpoint onDisk() {
      return PraosNonceCheckpoint.readFrom(file()).orElseThrow();
    }

    /** The seed the per-peer validators get now. */
    MultiPeerFollowBoot.SnapshotSeed validatorSeed() {
      return MultiPeerFollowBoot.snapshotSeed(state, SNAPSHOT, db, dir);
    }

    /** The seed the settled nonce checkpointer gets now. */
    MultiPeerFollowBoot.SnapshotSeed settledSeed() {
      return MultiPeerFollowBoot.settledSeed(state, SNAPSHOT, db, dir);
    }

    /** The stage's handoff writer, seeded as {@code SettledCatchUpWiring.multiPeer} seeds it. */
    PraosNonceCheckpoint handOff() {
      MultiPeerFollowBoot.SnapshotSeed seed = validatorSeed();
      return TurboResidueNonceCheckpoint.writeAtHandoff(
              db,
              seed.nonces(),
              seed.epoch(),
              seed.ocert(),
              seed.seedPoint().hash(),
              seed.seedBlockNo(),
              PREVIEW,
              WINDOW,
              file())
          .orElseThrow(() -> new AssertionError("the handoff writer refused"));
    }

    /** One tick of a settled nonce checkpointer over {@code seed}, as the follower builds it. */
    void tick(MultiPeerFollowBoot.SnapshotSeed seed) {
      MultiPeerFollowBoot.settledNonceCheckpointer(seed, PREVIEW, WINDOW).advance(db);
    }

    StoredBlock settledTip() {
      return db.settledTip().orElseThrow();
    }

    /** The nonce state of a fold of the stored headers from the snapshot through {@code upTo}. */
    PeerHeaderValidator foldFromSnapshot(StoredBlock upTo) {
      return foldFromSnapshot(Long.MIN_VALUE, upTo);
    }

    /** As above, over the stored headers above block number {@code after} only. */
    PeerHeaderValidator foldFromSnapshot(long after, StoredBlock upTo) {
      PeerHeaderValidator v =
          new PeerHeaderValidator(
              SnapshotLoader.loadNonces(state),
              SnapshotLoader.loadEpoch(state),
              new HashMap<>(SnapshotLoader.loadOcertCounters(state)),
              -1L,
              Map.<String, PoolDistribution.PoolStake>of(),
              PREVIEW,
              WINDOW,
              (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true,
              2160);
      List<BlockHeader> headers = new ArrayList<>();
      for (StoredBlock b : blocks) {
        if (b.blockNo() > after && b.blockNo() <= upTo.blockNo()) {
          headers.add(BlockHeader.decode(b.header()));
        }
      }
      v.fastForwardThrough(headers);
      return v;
    }

    @Override
    public void close() {
      db.close();
    }
  }

  private static void assertNames(StoredBlock block, PraosNonceCheckpoint checkpoint, String what) {
    assertEquals(block.slotNo(), checkpoint.slot(), what);
    assertArrayEquals(block.hash(), checkpoint.hash(), what);
  }

  private static void assertAt(StoredBlock block, MultiPeerFollowBoot.SnapshotSeed seed, String w) {
    assertEquals(Point.at(block.slotNo(), block.hash()), seed.seedPoint(), w);
    assertEquals(block.blockNo(), seed.seedBlockNo(), w);
  }

  private static void assertAtSnapshot(MultiPeerFollowBoot.SnapshotSeed seed, String what) {
    assertEquals(SNAPSHOT, seed.seedPoint(), what);
    assertEquals(Long.MIN_VALUE, seed.seedBlockNo(), what);
  }

  // ── the running node: the seed is taken before the stage, the validators' after it ──

  @Test
  void afterAHandoffTheValidatorsStartAtHAndTheSettledCheckpointerWritesAtTheSettledTip(
      @TempDir Path dir) throws IOException {
    try (Node node = Node.open(dir).extend(SNAPSHOT.hash(), 10)) {
      StoredBlock h = node.db().tip().orElseThrow();
      StoredBlock settled = node.settledTip();
      assertEquals(h.blockNo() - K, settled.blockNo(), "the settled tip is k below the tip");

      // FollowStage: the settled seed first, then the stage and its handoff at the chain tip.
      MultiPeerFollowBoot.SnapshotSeed before = node.settledSeed();
      assertAtSnapshot(before, "no checkpoint on disk yet: the snapshot");
      PraosNonceCheckpoint handoff = node.handOff();
      assertNames(h, handoff, "the handoff checkpoint names the chain tip H");

      // followMultiPeer: the validators start at H from the state the stage wrote (FS-W4).
      MultiPeerFollowBoot.SnapshotSeed validators = node.validatorSeed();
      assertAt(h, validators, "the validators' seed is the handoff block");
      assertEquals(handoff.nonces(), validators.nonces());
      assertEquals(handoff.epoch(), validators.epoch());
      assertEquals(handoff.opcertCounters(), validators.ocert());
      assertEquals(SnapshotLoader.loadEpoch(node.state()), validators.leadershipGateEpoch());

      // The first tick of the settled checkpointer: the one file now names the settled tip.
      node.tick(before);
      PraosNonceCheckpoint written = node.onDisk();
      assertNames(settled, written, "the settled checkpointer wrote at the settled tip");
      PeerHeaderValidator reference = node.foldFromSnapshot(settled);
      assertEquals(reference.praosNonces(), written.nonces(), "with the state of that block");
      assertEquals(reference.currentEpoch(), written.epoch());
      assertEquals(reference.opcertCountersSnapshot(), written.opcertCounters());

      // A restart after that tick seeds the validators from a block of the settled chain.
      assertAt(settled, node.validatorSeed(), "after the tick a restart seeds at the settled tip");
    }
  }

  // ── a restart with the handoff checkpoint still on disk (stopped before the first tick) ──

  @Test
  void aHandoffCheckpointLeftOnDiskDoesNotSeedTheSettledCheckpointer(@TempDir Path dir)
      throws IOException {
    try (Node node = Node.open(dir).extend(SNAPSHOT.hash(), 10)) {
      StoredBlock h = node.db().tip().orElseThrow();
      node.handOff();

      // The validators honour it: it is on the chain and not above the tip.
      assertAt(h, node.validatorSeed(), "the validators start at H after the restart too");

      // A settled checkpointer seeded there stands still: its cursor is above the settled tip.
      node.tick(node.validatorSeed());
      assertNames(h, node.onDisk(), "seeded at H the settled checkpointer writes nothing");

      // The settled seed is the snapshot: the store starts right after it, so the fold covers it.
      MultiPeerFollowBoot.SnapshotSeed seed = node.settledSeed();
      assertAtSnapshot(seed, "a checkpoint above the settled tip is not the settled seed");
      node.tick(seed);
      PraosNonceCheckpoint written = node.onDisk();
      assertNames(node.settledTip(), written, "and its first tick writes at the settled tip");
      assertEquals(node.foldFromSnapshot(node.settledTip()).praosNonces(), written.nonces());
    }
  }

  // ── unchanged: a checkpoint of the settled chain is the seed ──

  @Test
  void aCheckpointAtTheSettledTipStaysTheSeedOfTheSettledCheckpointer(@TempDir Path dir)
      throws IOException {
    try (Node node = Node.open(dir).extend(SNAPSHOT.hash(), 10)) {
      node.tick(node.settledSeed());
      StoredBlock first = node.settledTip();
      assertNames(first, node.onDisk(), "a conventional node's checkpoint: at the settled tip");

      node.extend(SNAPSHOT.hash(), 2); // the chain grows, the settled tip moves two blocks
      StoredBlock second = node.settledTip();
      assertEquals(first.blockNo() + 2, second.blockNo());

      MultiPeerFollowBoot.SnapshotSeed seed = node.settledSeed();
      assertAt(first, seed, "a checkpoint at or below the settled tip seeds the checkpointer");
      assertAt(first, node.validatorSeed(), "and the validators, as before");
      node.tick(seed);
      PraosNonceCheckpoint written = node.onDisk();
      assertNames(second, written, "it folds on from there to the new settled tip");
      assertEquals(node.foldFromSnapshot(second).praosNonces(), written.nonces());
    }
  }

  // ── a store that does not reach back to the snapshot: the fold cannot start at the snapshot ──

  @Test
  void overAStoreThatDoesNotReachBackToTheSnapshotAHandoffCheckpointStaysTheSeed(@TempDir Path dir)
      throws IOException {
    byte[] otherRoot = SyntheticConwayChain.filled(32, 0xC1);
    try (Node node = Node.open(dir).extend(otherRoot, 10)) {
      StoredBlock h = node.db().tip().orElseThrow();
      PeerHeaderValidator state = node.foldFromSnapshot(h); // any state: only the point matters
      new PraosNonceCheckpoint(
              h.slotNo(),
              h.hash(),
              state.currentEpoch(),
              state.praosNonces(),
              state.opcertCountersSnapshot())
          .writeTo(node.file());

      // From the snapshot the checkpointer would report a seed gap and never write. The checkpoint
      // stays the seed, as before: it writes again once the settled tip has passed it.
      assertAt(h, node.settledSeed(), "the checkpoint stays the seed over a store with a gap");
    }
  }

  @Test
  void overAStoreThatHoldsTheSnapshotBlockTheFoldStartsAtItsSuccessor(@TempDir Path dir)
      throws IOException {
    // A store with history below the snapshot: its third block is the snapshot's own block. The
    // settled checkpointer starts such a fold at that block's successor, so a handoff checkpoint
    // above the settled tip is set aside here too.
    byte[] otherRoot = SyntheticConwayChain.filled(32, 0xC1);
    try (Node stored = Node.open(dir).extend(otherRoot, 12, SnapshotBootFixture.SLOT - 40L)) {
      StoredBlock snapshotBlock = stored.blocks().get(2);
      assertEquals(SnapshotBootFixture.SLOT, snapshotBlock.slotNo());
      Point snapshot = Point.at(snapshotBlock.slotNo(), snapshotBlock.hash());
      // The same snapshot state with that block as its chain point (the fixture's tip hash is 32
      // bytes of 0xAB, written once).
      byte[] state = stored.state().clone();
      int at = indexOf(state, SNAPSHOT.hash());
      assertTrue(at >= 0 && indexOf(state, SNAPSHOT.hash(), at + 1) < 0, "one tip hash to replace");
      System.arraycopy(snapshotBlock.hash(), 0, state, at, 32);
      Node node = new Node(stored.db(), state, stored.dir(), stored.blocks());

      StoredBlock h = node.db().tip().orElseThrow();
      PeerHeaderValidator atTip = node.foldFromSnapshot(snapshotBlock.blockNo(), h);
      new PraosNonceCheckpoint(
              h.slotNo(),
              h.hash(),
              atTip.currentEpoch(),
              atTip.praosNonces(),
              atTip.opcertCountersSnapshot())
          .writeTo(node.file());

      MultiPeerFollowBoot.SnapshotSeed seed =
          MultiPeerFollowBoot.settledSeed(state, snapshot, node.db(), node.dir());
      assertEquals(snapshot, seed.seedPoint(), "the snapshot is the seed");
      assertEquals(SnapshotLoader.loadNonces(state), seed.nonces());
      node.tick(seed);
      PraosNonceCheckpoint written = node.onDisk();
      assertNames(node.settledTip(), written, "the first tick writes at the settled tip");
      assertEquals(
          node.foldFromSnapshot(snapshotBlock.blockNo(), node.settledTip()).praosNonces(),
          written.nonces(),
          "with the fold of the blocks above the snapshot block");
    }
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    return indexOf(haystack, needle, 0);
  }

  private static int indexOf(byte[] haystack, byte[] needle, int from) {
    for (int i = from; i + needle.length <= haystack.length; i++) {
      if (java.util.Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length)) {
        return i;
      }
    }
    return -1;
  }

  @Test
  void atAPointThatIsNotTheSnapshotsOwnAHandoffCheckpointStaysTheSeed(@TempDir Path dir)
      throws IOException {
    // A boot that resumed its UTxO overlay hands on the overlay's point, not the snapshot's. The
    // snapshot's nonces are not the state at that point, so no fold may start there with them,
    // even when the stored chain starts right after it.
    Point resumed = Point.at(SnapshotBootFixture.SLOT + 5, SyntheticConwayChain.filled(32, 0xC2));
    try (Node node = Node.open(dir).extend(resumed.hash(), 10)) {
      StoredBlock h = node.db().tip().orElseThrow();
      PeerHeaderValidator state = node.foldFromSnapshot(h); // any state: only the point matters
      new PraosNonceCheckpoint(
              h.slotNo(),
              h.hash(),
              state.currentEpoch(),
              state.praosNonces(),
              state.opcertCountersSnapshot())
          .writeTo(node.file());

      MultiPeerFollowBoot.SnapshotSeed seed =
          MultiPeerFollowBoot.settledSeed(node.state(), resumed, node.db(), node.dir());
      assertAt(h, seed, "the checkpoint stays the seed at a point that is not the snapshot's own");
    }
  }

  @Test
  void takenBeforeTheStageASettledCheckpointSurvivesTheHandoffThatReplacesItsFile(@TempDir Path dir)
      throws IOException {
    byte[] otherRoot = SyntheticConwayChain.filled(32, 0xC1);
    try (Node node = Node.open(dir).extend(otherRoot, 10)) {
      // A settled checkpoint of an earlier run, two blocks below the settled tip; the store does
      // not reach back to the snapshot, so this checkpoint is the only state a fold can start from.
      StoredBlock earlier = node.blocks().get(4);
      PeerHeaderValidator state = node.foldFromSnapshot(earlier);
      new PraosNonceCheckpoint(
              earlier.slotNo(),
              earlier.hash(),
              state.currentEpoch(),
              state.praosNonces(),
              state.opcertCountersSnapshot())
          .writeTo(node.file());

      MultiPeerFollowBoot.SnapshotSeed before = node.settledSeed();
      assertAt(earlier, before, "before the stage: the settled checkpoint");

      StoredBlock h = node.db().tip().orElseThrow();
      assertNames(h, node.handOff(), "the handoff replaces the one file with a checkpoint at H");
      assertAt(h, node.settledSeed(), "taken after the stage the seed would be H and stand still");

      node.tick(before);
      PraosNonceCheckpoint written = node.onDisk();
      assertNames(node.settledTip(), written, "taken before, it folds on to the settled tip");
      assertEquals(node.foldFromSnapshot(node.settledTip()).praosNonces(), written.nonces());
    }
  }

  // ── FollowStage takes the settled seed before the stage and hands it to the follower ──

  @Test
  void theFollowStageTakesTheSettledSeedBeforeTheStageAndHandsItToTheFollower() throws IOException {
    Path rel = Path.of("src/main/java/com/zw3rk/bean/node/FollowStage.java");
    String text = Files.readString(Files.exists(rel) ? rel : Path.of("node-app").resolve(rel));
    String code = text.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
    int seed = code.indexOf("MultiPeerFollowBoot.settledSeed(");
    int stage = code.indexOf("SettledCatchUpBoot.maybeRunMultiPeer(");
    int follow = code.indexOf("followMultiPeer(", stage);
    assertTrue(seed > 0 && stage > 0 && follow > 0, "the three calls are in FollowStage");
    assertTrue(seed < stage, "the settled seed is taken before the settled catch-up stage");
    String call = code.substring(follow, code.indexOf("MultiPeerFollower started", follow));
    assertTrue(
        call.matches("(?s).*[(,]\\s*settledNonceSeed\\s*[,)].*"),
        "and it is an argument of followMultiPeer");
  }
}
