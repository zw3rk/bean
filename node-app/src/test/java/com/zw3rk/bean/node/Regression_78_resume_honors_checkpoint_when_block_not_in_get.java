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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for <b>#78, Bug B (defeated fast-path).</b> The #78 fix persists a {@link
 * PraosNonceCheckpoint} that carries the settled η/epoch/op-cert state at its point <em>by
 * design</em>, so a resume can seed the per-peer {@link PeerHeaderValidator}s at the checkpoint's
 * actual η instead of re-deriving it from the bootstrap snapshot over a possibly-gapped chain
 * (which VRF-false-rejects the canonical tip and wedges the follow — the production outage).
 *
 * <p>The resume-time honour predicate was too strict: {@code
 * PraosNonceCheckpoint.readFrom(f).filter(c -> chainDb.get(c.hash()).isPresent())} discards a valid
 * checkpoint whenever {@link ChainDb#get} cannot resolve the checkpoint's own block. On a resume
 * the volatile fragment is empty and {@code get} is an exact-hash lookup across the
 * volatile+immutable stores; a checkpoint at/just-behind the settled frontier (or below a
 * history-retention floor) is not always individually retrievable — yet its η is exactly the
 * settled η the follow needs. Discarding it re-arms the very re-derivation wedge #78 set out to
 * remove.
 *
 * <p>The fix honours a checkpoint whenever it is on our chain and <b>not ahead of our tip</b>,
 * <em>without</em> requiring {@code get} to resolve its block. This test drives that contract
 * through the extracted seam {@link FullNodeMain#resumableCheckpoint} over a real {@link ChainDb}
 * (no node/db): it fails against the {@code get}-only filter (the honoured case returns empty →
 * snapshot fallback → wrong η) and passes once the predicate is corrected, while an ahead-of-tip /
 * empty-store checkpoint is still rejected.
 */
final class Regression_78_resume_honors_checkpoint_when_block_not_in_get {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final byte[] BASE_HASH = filled(32, 0xB0); // block 0's parent (the snapshot base)
  // Distinct non-neutral η the checkpoint carries — must NOT equal the snapshot seed, so an
  // honoured
  // checkpoint is observably different from the snapshot fallback.
  private static final PraosNonces CHECKPOINT_NONCES =
      new PraosNonces(
          new Nonce(filled(32, 0x11)),
          new Nonce(filled(32, 0x12)),
          new Nonce(filled(32, 0x13)),
          new Nonce(filled(32, 0x14)),
          new Nonce(filled(32, 0x15)));
  private static final PraosNonces SNAPSHOT_NONCES =
      new PraosNonces(
          new Nonce(filled(32, 0x01)),
          new Nonce(filled(32, 0x02)),
          new Nonce(filled(32, 0x03)),
          new Nonce(filled(32, 0x04)),
          new Nonce(filled(32, 0x05)));
  private static final long[] SLOTS = {5, 7, 8, 15, 17, 25}; // k=1 ⇒ 5..17 settle, 25 is volatile

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal well-formed Conway {@code [era, #6.24(header_body ‖ kes)]} header. */
  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf) {
    byte[] bare =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo)
            .writeUInt(slot)
            .writeBytes(prevHash)
            .writeBytes(ISSUER)
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, vrf))
            .writeBytes(filled(80, 0x44))
            .writeUInt(1)
            .writeBytes(filled(32, 0xEE))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x77))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare)
        .toByteArray();
  }

  /** Fill {@code db} with a linked, settled Conway chain; return each block's header hash. */
  private static List<byte[]> fill(ChainDb db) {
    List<byte[]> hashes = new ArrayList<>();
    byte[] prev = BASE_HASH;
    for (int i = 0; i < SLOTS.length; i++) {
      byte[] ns8 = hdr(i, SLOTS[i], prev, 0x30 + i);
      BlockHeader h = BlockHeader.decode(ns8);
      assertTrue(
          db.addBlock(new ChainDb.Block(i, SLOTS[i], h.headerHash(), prev, ns8, new byte[] {0x01})),
          "block " + i + " appended");
      hashes.add(h.headerHash());
      prev = h.headerHash();
    }
    db.awaitSettled(); // k=1 ⇒ every block but the tip settles into the immutable store
    return hashes;
  }

  private static PraosNonceCheckpoint checkpointAt(long slot, byte[] hash) {
    return new PraosNonceCheckpoint(slot, hash, 1L, CHECKPOINT_NONCES, new HashMap<>());
  }

  /** The seed η a resume would pick: the checkpoint's when honoured, else the snapshot fallback. */
  private static PraosNonces seedNoncesFrom(ChainDb db, PraosNonceCheckpoint ck) {
    return FullNodeMain.resumableCheckpoint(db, ck)
        .map(PraosNonceCheckpoint::nonces)
        .orElse(SNAPSHOT_NONCES);
  }

  @Test
  void honorsOnChainCheckpointNotAheadOfTip_evenWhenGetCannotResolveItsBlock(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      fill(db);

      // A checkpoint whose settled point is NOT individually retrievable by hash (the resume case:
      // empty volatile fragment / a block below a retention floor). Its slot (12) is comfortably
      // within our settled history (settledTip is slot 17, tip is slot 25).
      byte[] unresolvable = filled(32, 0xDD);
      PraosNonceCheckpoint ck = checkpointAt(12, unresolvable);

      // Precondition: get() cannot resolve it — this is exactly what the old filter keyed off.
      assertTrue(db.get(ck.hash()).isEmpty(), "the checkpoint's block is not resolvable by get()");
      assertTrue(
          db.tip().orElseThrow().slotNo() >= ck.slot(), "checkpoint is not ahead of the tip");

      // THE FIX: honour it (its η is the settled η we need), rather than discarding it.
      assertTrue(
          FullNodeMain.resumableCheckpoint(db, ck).isPresent(),
          "a not-ahead-of-tip checkpoint is honoured even when get() cannot resolve its block");

      // Consequently the resume seeds from the checkpoint's η — NOT the snapshot (the wrong-η
      // wedge).
      assertArrayEquals(
          CHECKPOINT_NONCES.epoch().value(),
          seedNoncesFrom(db, ck).epoch().value(),
          "the resume seeds η from the checkpoint, not the snapshot (no multi-epoch"
              + " re-derivation)");
      assertFalse(
          Arrays.equals(SNAPSHOT_NONCES.epoch().value(), seedNoncesFrom(db, ck).epoch().value()),
          "the honoured checkpoint η is observably different from the snapshot fallback");
    }
  }

  @Test
  void honorsCheckpointWhoseBlockGetResolves(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      List<byte[]> hashes = fill(db);
      // A checkpoint pinned to a real, retrievable settled block (slot 8, block 2).
      PraosNonceCheckpoint ck = checkpointAt(SLOTS[2], hashes.get(2));
      assertTrue(db.get(ck.hash()).isPresent(), "the checkpoint's block IS resolvable");
      assertTrue(
          FullNodeMain.resumableCheckpoint(db, ck).isPresent(),
          "a retrievable on-chain checkpoint is honoured (the definitive on-chain confirmation)");
    }
  }

  @Test
  void checksumInvalidSidecarCannotReachTheSettledSlotFallback(@TempDir Path dir) throws Exception {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      fill(db);
      Path file = dir.resolve("praos-nonce");
      checkpointAt(12, filled(32, 0xDD)).writeTo(file);
      byte[] corrupt = java.nio.file.Files.readAllBytes(file);
      corrupt[16] ^= 0x01; // same length, valid hash shape, wrong integrity digest
      java.nio.file.Files.write(file, corrupt);

      Optional<PraosNonceCheckpoint> decoded = PraosNonceCheckpoint.readFrom(file);
      assertTrue(decoded.isEmpty(), "corrupt state must be rejected before resumability is tested");
      IllegalStateException startupFailure =
          org.junit.jupiter.api.Assertions.assertThrows(
              IllegalStateException.class, () -> PraosNonceCheckpoint.readForResume(file));
      assertTrue(startupFailure.getMessage().contains("refold"));
      assertTrue(
          decoded.flatMap(checkpoint -> FullNodeMain.resumableCheckpoint(db, checkpoint)).isEmpty(),
          "a corrupt unresolved checkpoint must never reach the settled-slot fallback");
    }
  }

  @Test
  void rejectsCheckpointAheadOfTip(@TempDir Path dir) {
    // A stale checkpoint for a wiped/rolled-back store: its point is ahead of the (shorter) tip.
    // It must NOT seed a phantom point — the resume falls back to the snapshot seed.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      fill(db);
      PraosNonceCheckpoint ahead = checkpointAt(999, filled(32, 0xEE));
      assertTrue(ahead.slot() > db.tip().orElseThrow().slotNo(), "checkpoint is ahead of the tip");
      assertTrue(
          FullNodeMain.resumableCheckpoint(db, ahead).isEmpty(),
          "an ahead-of-tip checkpoint is rejected (never seeds a point ahead of our history)");
      assertArrayEquals(
          SNAPSHOT_NONCES.epoch().value(),
          seedNoncesFrom(db, ahead).epoch().value(),
          "a rejected checkpoint falls back to the snapshot seed");
    }
  }

  @Test
  void rejectsCheckpointOverAnEmptyStore(@TempDir Path dir) {
    // Nothing settled/durable to trust a checkpoint against → fall back to the snapshot seed.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      PraosNonceCheckpoint ck = checkpointAt(5, filled(32, 0xDD));
      assertTrue(db.tip().isEmpty(), "empty store");
      assertTrue(
          FullNodeMain.resumableCheckpoint(db, ck).isEmpty(),
          "a checkpoint over an empty store is rejected");
    }
  }
}
