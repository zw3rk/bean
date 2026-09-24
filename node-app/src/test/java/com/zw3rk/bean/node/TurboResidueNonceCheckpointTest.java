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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The multi-peer nonce handoff at the TURBO snapshot-residue handoff point T−k
 * (lode/plan/turbo-snapshot-residue.md, risk 2): after turbo advances the ChainDb over the settled
 * residue, {@link TurboResidueNonceCheckpoint} folds the settled headers through the SAME {@link
 * PeerHeaderValidator} engine the multi-peer follow validators use and persists a {@link
 * PraosNonceCheckpoint} at T−k, so a {@code --peers} boot seeds every validator + {@code
 * LiveEpochNonce} at the handoff η <em>exactly as if it had followed serially to T−k</em>.
 *
 * <p>Synthetic ground truth (no oracle): a hand-built linked Conway chain whose η at every point is
 * derivable by folding the same headers, so the checkpoint's η is checked against a straight-line
 * reference fold — no snapshot, no live node.
 */
final class TurboResidueNonceCheckpointTest {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] ISSUER2 = SyntheticConwayChain.filled(32, 0xA1);
  private static final byte[] BASE_HASH = SyntheticConwayChain.filled(32, 0xB0); // snapshot base
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long STABILITY_WINDOW = 2L;

  /** One residue block: (slot, issuer, opcertCounter) — crosses epoch boundaries at 10 and 20. */
  private record Spec(long slot, byte[] issuer, long ocert) {}

  private static final List<Spec> RESIDUE =
      List.of(
          new Spec(5, ISSUER, 7),
          new Spec(7, ISSUER2, 3),
          new Spec(8, ISSUER, 7),
          new Spec(15, ISSUER, 8),
          new Spec(17, ISSUER2, 4),
          new Spec(25, ISSUER, 9));

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(SyntheticConwayChain.filled(32, 0x01)),
        new Nonce(SyntheticConwayChain.filled(32, 0x02)),
        new Nonce(SyntheticConwayChain.filled(32, 0x03)),
        new Nonce(SyntheticConwayChain.filled(32, 0x04)),
        new Nonce(SyntheticConwayChain.filled(32, 0x05)));
  }

  /** Fill the ChainDb with a linked ns8 Conway chain rooted at {@code root}; return the headers. */
  private static List<BlockHeader> fill(ChainDb db, byte[] root) {
    List<BlockHeader> headers = new ArrayList<>();
    byte[] prev = root;
    for (int i = 0; i < RESIDUE.size(); i++) {
      Spec s = RESIDUE.get(i);
      byte[] ns8 =
          SyntheticConwayChain.ns8Header(i, s.slot(), prev, 0x30 + i, s.issuer(), s.ocert());
      BlockHeader h = BlockHeader.decode(ns8);
      assertTrue(
          db.addBlock(new ChainDb.Block(i, s.slot(), h.headerHash(), prev, ns8, new byte[] {1})),
          "block " + i + " appended");
      headers.add(h);
      prev = h.headerHash();
    }
    db.awaitSettled();
    return headers;
  }

  /** The reference serial fold to T−k: the follow validators' engine over the same headers. */
  private static PeerHeaderValidator referenceFold(List<BlockHeader> headers) {
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            seed(),
            0L,
            new HashMap<>(),
            -1L,
            Map.<String, PoolDistribution.PoolStake>of(),
            TEN_SLOT_EPOCHS,
            STABILITY_WINDOW,
            (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true,
            2160);
    v.fastForwardThrough(headers);
    return v;
  }

  private static Optional<PraosNonceCheckpoint> writeAt(ChainDb db, byte[] seedHash, Path file) {
    return TurboResidueNonceCheckpoint.writeAtHandoff(
        db,
        seed(),
        0L,
        new HashMap<>(),
        seedHash,
        Long.MIN_VALUE,
        TEN_SLOT_EPOCHS,
        STABILITY_WINDOW,
        file);
  }

  @Test
  void checkpointsTheHandoffTipEtaEqualToASerialFold(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      List<BlockHeader> headers = fill(db, BASE_HASH);
      Path file = dir.resolve("praos-nonce");

      Optional<PraosNonceCheckpoint> ck = writeAt(db, BASE_HASH, file);

      assertTrue(ck.isPresent(), "a checkpoint is written at the handoff tip");
      PeerHeaderValidator ref = referenceFold(headers);
      // The handoff point is the ChainDb tip (T−k).
      assertEquals(db.tip().orElseThrow().slotNo(), ck.get().slot(), "checkpoint slot is T−k");
      assertArrayEquals(db.tip().orElseThrow().hash(), ck.get().hash(), "checkpoint hash is T−k");
      // η — the whole tuple, not just the epoch nonce — matches a straight-line serial fold.
      assertArrayEquals(
          ref.praosNonces().epoch().value(),
          ck.get().nonces().epoch().value(),
          "epoch η equals the serial fold");
      assertArrayEquals(
          ref.praosNonces().evolving().value(),
          ck.get().nonces().evolving().value(),
          "evolving η equals the serial fold");
      assertArrayEquals(
          ref.praosNonces().candidate().value(),
          ck.get().nonces().candidate().value(),
          "candidate η equals the serial fold");
      assertArrayEquals(
          ref.praosNonces().lastEpochBlock().value(),
          ck.get().nonces().lastEpochBlock().value(),
          "lastEpochBlock η equals the serial fold");
      assertEquals(ref.currentEpoch(), ck.get().epoch(), "epoch matches the serial fold");
      assertEquals(
          ref.opcertCountersSnapshot(), ck.get().opcertCounters(), "op-cert counters match");
    }
  }

  @Test
  void roundTripsThroughReadFromAndLeavesNoTmp(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      fill(db, BASE_HASH);
      Path file = dir.resolve("praos-nonce");

      PraosNonceCheckpoint written = writeAt(db, BASE_HASH, file).orElseThrow();
      PraosNonceCheckpoint reread =
          PraosNonceCheckpoint.readFrom(file).orElseThrow(() -> new AssertionError("no file"));

      assertEquals(written.slot(), reread.slot());
      assertArrayEquals(written.hash(), reread.hash());
      assertEquals(written.epoch(), reread.epoch());
      assertArrayEquals(written.nonces().epoch().value(), reread.nonces().epoch().value());
      assertEquals(written.opcertCounters(), reread.opcertCounters());
      assertFalse(
          Files.exists(file.resolveSibling(file.getFileName() + ".tmp")),
          "the atomic temp file is renamed away, not left behind");
    }
  }

  @Test
  void refusesWhenTheChainDoesNotDescendFromTheSeed(@TempDir Path dir) {
    // A seed gap (stale db vs a swapped-in snapshot): the store's first block does not link onto
    // the seed. The fold cannot reach the handoff tip, so NO checkpoint is written (a bogus/short η
    // is never persisted); the follower falls back to the snapshot seed.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      fill(db, BASE_HASH);
      Path file = dir.resolve("praos-nonce");

      Optional<PraosNonceCheckpoint> ck =
          writeAt(db, SyntheticConwayChain.filled(32, 0xCC), file); // wrong seed hash → gap

      assertTrue(ck.isEmpty(), "no checkpoint across a seed gap");
      assertEquals(Optional.empty(), PraosNonceCheckpoint.readFrom(file), "nothing persisted");
    }
  }

  @Test
  void refusesWhenTheSettledFoldCannotReachTheHandoffTip(@TempDir Path dir) {
    // A stored block whose HEADER encodes an inconsistent prev-hash (a corrupt/torn chain store):
    // block 3 is linked into the store on block 2 (so it becomes the tip), but its stored header
    // claims a different parent. The fold decodes the header, sees the break, and stops at block 2
    // —
    // its final point ≠ the handoff tip (block 3), so the write is REFUSED rather than persisting a
    // short η at the wrong point ("checkpoint slot ≠ handoff ⇒ refuse loudly").
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      byte[] prev = BASE_HASH;
      byte[] tipHash = null;
      for (int i = 0; i < 4; i++) {
        Spec s = RESIDUE.get(i);
        // Block 3's stored header points at a bogus parent, but the Block links onto block 2's hash
        // (prev) so the store accepts it as the tip — an inconsistency the fold must catch.
        byte[] headerPrev = (i == 3) ? SyntheticConwayChain.filled(32, 0xDD) : prev;
        byte[] ns8 =
            SyntheticConwayChain.ns8Header(
                i, s.slot(), headerPrev, 0x30 + i, s.issuer(), s.ocert());
        BlockHeader h = BlockHeader.decode(ns8);
        assertTrue(
            db.addBlock(new ChainDb.Block(i, s.slot(), h.headerHash(), prev, ns8, new byte[] {1})),
            "block " + i + " links onto the tip");
        prev = h.headerHash();
        tipHash = h.headerHash();
      }
      db.awaitSettled();
      assertArrayEquals(tipHash, db.tip().orElseThrow().hash(), "block 3 is the tip");
      Path file = dir.resolve("praos-nonce");

      Optional<PraosNonceCheckpoint> ck = writeAt(db, BASE_HASH, file);

      assertTrue(ck.isEmpty(), "refuse: the fold cannot reach the handoff tip");
      assertEquals(Optional.empty(), PraosNonceCheckpoint.readFrom(file), "nothing persisted");
    }
  }

  @Test
  void refusesOnAnEmptyStore(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      Path file = dir.resolve("praos-nonce");
      assertTrue(writeAt(db, BASE_HASH, file).isEmpty(), "nothing settled ⇒ no checkpoint");
      assertFalse(Files.exists(file), "no file written for an empty store");
    }
  }

  @Test
  void aTornCheckpointOnDiskIsNotHonoured(@TempDir Path dir) throws IOException {
    // Durability contract: a truncated/partial checkpoint on disk (a crash before the atomic rename
    // completed on a platform that does not honour ATOMIC_MOVE) must read back as ABSENT so the
    // resume falls back loudly to the snapshot seed — never silently reseeds a wrong η.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      fill(db, BASE_HASH);
      Path file = dir.resolve("praos-nonce");
      writeAt(db, BASE_HASH, file).orElseThrow();

      byte[] full = Files.readAllBytes(file);
      Files.write(file, java.util.Arrays.copyOf(full, full.length / 2)); // truncate → torn

      assertEquals(
          Optional.empty(),
          PraosNonceCheckpoint.readFrom(file),
          "a torn checkpoint is detected and treated as absent (fall back, never wrong η)");
    }
  }
}
