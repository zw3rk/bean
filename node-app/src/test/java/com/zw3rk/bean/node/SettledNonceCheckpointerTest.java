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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The write side of the #78 fix: {@link SettledNonceCheckpointer} folds the settled chain forward
 * and persists a {@link PraosNonceCheckpoint} at the settled tip — the state a resume seeds the
 * per-peer validators from (instead of re-deriving η over a possibly-gapped chain and wedging).
 *
 * <p>Uses a real {@link ChainDb} (k=1 so blocks settle immediately) with real CBOR-encoded Conway
 * headers, so it exercises the settled-store walk, the Conway decode, and the contiguity guard
 * end-to-end.
 */
final class SettledNonceCheckpointerTest {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final byte[] BASE_HASH =
      filled(32, 0xB0); // the "snapshot base" — block 0's parent
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long STABILITY_WINDOW = 2L;
  private static final long[] SLOTS = {5, 7, 8, 15, 17, 25}; // crosses boundaries at 10 and 20

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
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
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash, vrf))
        .toByteArray();
  }

  /** Fill a ChainDb with a linked Conway chain rooted at {@code rootPrevHash}; return the ns8s. */
  private static List<byte[]> fill(ChainDb db, byte[] rootPrevHash) {
    List<byte[]> ns8s = new ArrayList<>();
    byte[] prev = rootPrevHash;
    for (int i = 0; i < SLOTS.length; i++) {
      byte[] ns8 = hdr(i, SLOTS[i], prev, 0x30 + i);
      BlockHeader h = BlockHeader.decode(ns8);
      assertTrue(
          db.addBlock(new ChainDb.Block(i, SLOTS[i], h.headerHash(), prev, ns8, new byte[] {0x01})),
          "block " + i + " appended");
      ns8s.add(ns8);
      prev = h.headerHash();
    }
    db.awaitSettled(); // k=1 ⇒ all but the tip settle
    return ns8s;
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  /** A reference validator (accept-all crypto) — the fold the follow path performs. */
  private static PeerHeaderValidator referenceValidator() {
    return new PeerHeaderValidator(
        seed(),
        0L,
        new HashMap<>(),
        -1L,
        Map.<String, PoolDistribution.PoolStake>of(),
        TEN_SLOT_EPOCHS,
        STABILITY_WINDOW,
        (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true,
        2160);
  }

  @Test
  void checkpointsTheSettledTipEtaEqualToAContiguousFold(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      List<byte[]> ns8s = fill(db, BASE_HASH);
      Path file = dir.resolve("praos-nonce");

      SettledNonceCheckpointer checkpointer =
          new SettledNonceCheckpointer(
              seed(),
              0L,
              new HashMap<>(),
              BASE_HASH,
              Long.MIN_VALUE,
              TEN_SLOT_EPOCHS,
              STABILITY_WINDOW,
              file);
      checkpointer.advance(db);

      // The settled tip is the block below the volatile tip (k=1): the last-but-one block.
      long settledTipSlot = db.settledTip().orElseThrow().slotNo();
      int settledCount = 0;
      for (long s : SLOTS) {
        if (s <= settledTipSlot) {
          settledCount++;
        }
      }

      // Reference η: fold exactly the settled headers through the same seed.
      PeerHeaderValidator reference = referenceValidator();
      List<BlockHeader> settledHeaders = new ArrayList<>();
      for (int i = 0; i < settledCount; i++) {
        settledHeaders.add(BlockHeader.decode(ns8s.get(i)));
      }
      reference.fastForwardThrough(settledHeaders);

      PraosNonceCheckpoint written =
          PraosNonceCheckpoint.readFrom(file)
              .orElseThrow(() -> new AssertionError("no checkpoint"));
      assertEquals(settledTipSlot, written.slot(), "checkpoint is at the settled tip");
      assertArrayEquals(
          reference.epochNonce(),
          written.nonces().epoch().value(),
          "the checkpointed η equals a contiguous fold of the settled chain");
      assertEquals(reference.currentEpoch(), written.epoch());
    }
  }

  @Test
  void writesNoCheckpointWhenTheSettledChainDoesNotDescendFromTheSeed(@TempDir Path dir) {
    // The stale-db seed gap: the store's earliest block's prev-hash != the seed point. The
    // checkpointer must NOT fold a wrong η — it writes nothing, so the resume falls back to the
    // snapshot seed under the MultiPeerFollower seed-gap guard (fail loud, not a silent wedge).
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      fill(db, BASE_HASH); // block 0's prev-hash == BASE_HASH
      Path file = dir.resolve("praos-nonce");

      byte[] wrongSeedPoint = filled(32, 0xCC); // NOT block 0's parent → a gap
      SettledNonceCheckpointer checkpointer =
          new SettledNonceCheckpointer(
              seed(),
              0L,
              new HashMap<>(),
              wrongSeedPoint,
              Long.MIN_VALUE,
              TEN_SLOT_EPOCHS,
              STABILITY_WINDOW,
              file);
      checkpointer.advance(db);

      assertEquals(
          Optional.empty(),
          PraosNonceCheckpoint.readFrom(file),
          "no checkpoint is written across a seed gap (a bogus η is never persisted)");
    }
  }

  @Test
  void anAbandonedSealWorkerDoesNotRewriteEtaAfterTheTimeout(@TempDir Path dir) throws Exception {
    // Round-2 A: the shutdown runner interrupts a seal worker it times out on the 30 s bound,
    // and an interrupt does not free a worker parked on this monitor entry — so it can acquire
    // the monitor only after the overlay/ledger steps already ran past it. It must then abandon
    // its late η write instead of moving the third file alone (which would refuse the next boot's
    // TRUST resume). The interrupt flag is the runner's abandonment signal.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      List<byte[]> ns8s = fill(db, BASE_HASH);
      Path file = dir.resolve("praos-nonce");
      SettledNonceCheckpointer checkpointer =
          new SettledNonceCheckpointer(
              seed(),
              0L,
              new HashMap<>(),
              BASE_HASH,
              Long.MIN_VALUE,
              TEN_SLOT_EPOCHS,
              STABILITY_WINDOW,
              file);
      checkpointer.advance(db); // the periodic cadence writes η at the settled tip
      long settledSlot = db.settledTip().orElseThrow().slotNo();
      assertEquals(
          settledSlot,
          PraosNonceCheckpoint.readFrom(file).orElseThrow().slot(),
          "the cadence checkpoint is at the settled tip");
      byte[] etaBefore = Files.readAllBytes(file);

      // More blocks settle: a late seal would advance η and rewrite the file.
      byte[] prev = BlockHeader.decode(ns8s.get(ns8s.size() - 1)).headerHash();
      long[] moreSlots = {35, 45, 55};
      for (int i = 0; i < moreSlots.length; i++) {
        byte[] h = hdr(6 + i, moreSlots[i], prev, 0x30 + 6 + i);
        BlockHeader decoded = BlockHeader.decode(h);
        assertTrue(
            db.addBlock(
                new ChainDb.Block(6 + i, moreSlots[i], decoded.headerHash(), prev, h,
                    new byte[] {0x01})),
            "block " + (6 + i) + " appended");
        prev = decoded.headerHash();
      }
      db.awaitSettled();
      assertTrue(
          db.settledTip().orElseThrow().slotNo() > settledSlot, "the settled tip moved on");

      // A periodic pass mid-fold holds the monitor; the seal worker parks on its entry.
      AtomicReference<Optional<ImmutableDb.StoredBlock>> result = new AtomicReference<>();
      Thread worker =
          new Thread(
              () -> result.set(checkpointer.sealAtSettledTip(db, Long.MAX_VALUE)), "test-late-seal");
      worker.setDaemon(true);
      synchronized (checkpointer) {
        worker.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (worker.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
          Thread.sleep(10);
        }
        assertEquals(
            Thread.State.BLOCKED,
            worker.getState(),
            "the seal worker parks on the checkpointer monitor");
        worker.interrupt(); // exactly what the bounded runner does on a timeout
      } // releasing the monitor lets the abandoned worker acquire it
      worker.join(TimeUnit.SECONDS.toMillis(10));
      assertEquals(
          Optional.empty(), result.get(), "the abandoned seal seals nothing and writes nothing");
      assertTrue(
          Arrays.equals(etaBefore, Files.readAllBytes(file)),
          "the late η write is abandoned: the file still names the cadence point");
      assertEquals(
          settledSlot,
          checkpointer.latestCheckpoint().orElseThrow().slot(),
          "the in-memory checkpoint still names the cadence point");
      // The seal window is still over: even the nonce thread's final flush writes nothing now.
      checkpointer.advance(db);
      assertTrue(
          Arrays.equals(etaBefore, Files.readAllBytes(file)),
          "sealed stays set, so nothing moves η afterwards");
    }
  }

  @Test
  void aSealWorkerInterruptedMidWalkWritesNoEtaAndSealsNothing(@TempDir Path dir) throws Exception {
    // Interrupt case 1(b): the shutdown runner interrupts the seal worker while it is already
    // inside the real sealAtSettledTip — mid-walk, not parked on the monitor entry (that is
    // anAbandonedSealWorkerDoesNotRewriteEtaAfterTheTimeout). The in-progress
    // PraosNonceCheckpoint.writeTo then fails on its interruptible FileChannel
    // (ClosedByInterruptException), advance swallows the best-effort failure, and the seal must
    // abandon: an empty result with no η write, exactly as in the parked-entry case.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      List<byte[]> ns8s = fill(db, BASE_HASH);
      Path file = dir.resolve("praos-nonce");
      SettledNonceCheckpointer checkpointer =
          new SettledNonceCheckpointer(
              seed(),
              0L,
              new HashMap<>(),
              BASE_HASH,
              Long.MIN_VALUE,
              TEN_SLOT_EPOCHS,
              STABILITY_WINDOW,
              file);
      checkpointer.advance(db); // the periodic cadence writes η at the settled tip
      long settledSlot = db.settledTip().orElseThrow().slotNo();
      byte[] etaBefore = Files.readAllBytes(file);

      // Settle a long tail so the seal fold is still walking when the interrupt lands. The
      // interrupt flag persists through the CPU-only fold, so any interrupt that arrives before
      // writeTo's channel write fails the write; only an interrupt after the whole seal would
      // seal, which the tail length rules out.
      byte[] prev = BlockHeader.decode(ns8s.get(ns8s.size() - 1)).headerHash();
      long slot = SLOTS[SLOTS.length - 1];
      int tailBlocks = 8_000;
      for (int i = 0; i < tailBlocks; i++) {
        slot += 10;
        byte[] h = hdr(6 + i, slot, prev, (0x30 + i) & 0xFF);
        BlockHeader decoded = BlockHeader.decode(h);
        assertTrue(
            db.addBlock(
                new ChainDb.Block(
                    6 + i, slot, decoded.headerHash(), prev, h, new byte[] {0x01})),
            "block " + (6 + i) + " appended");
        prev = decoded.headerHash();
      }
      db.awaitSettled();

      AtomicReference<Optional<ImmutableDb.StoredBlock>> result = new AtomicReference<>();
      Thread worker =
          new Thread(
              () -> result.set(checkpointer.sealAtSettledTip(db, Long.MAX_VALUE)),
              "test-mid-walk-seal");
      worker.setDaemon(true);
      worker.start();
      Thread.sleep(10); // the worker is inside the fold: nothing else contends the monitor
      worker.interrupt(); // exactly what the bounded runner does on a timeout
      worker.join(TimeUnit.SECONDS.toMillis(60));
      assertEquals(
          Optional.empty(), result.get(), "the mid-walk interrupt abandons the seal");
      assertTrue(
          Arrays.equals(etaBefore, Files.readAllBytes(file)),
          "the interrupted η write never reaches the file: it still names the cadence point");
      assertEquals(
          settledSlot,
          checkpointer.latestCheckpoint().orElseThrow().slot(),
          "the in-memory checkpoint still names the cadence point");
      // The seal window is still over: even the nonce thread's final flush writes nothing now.
      checkpointer.advance(db);
      assertTrue(
          Arrays.equals(etaBefore, Files.readAllBytes(file)),
          "sealed stays set, so nothing moves η afterwards");
    }
  }
}
