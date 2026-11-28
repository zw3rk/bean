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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R6/F2 (R7/N1): the tag-13 settled-lag guard ({@link MultiPeerFollowBoot#tipAlignedNonces}).
 * The settled checkpointer folds only to the settled tip — k blocks behind — so for the first k
 * blocks of each epoch it still serves η<sub>N</sub> while GetEpochNo (read off the live tip)
 * already says N+1, and {@code cardano-cli --current} then prints a WRONG slot list. The guard
 * serves the settled nonces only while the settled epoch matches the chain tip's epoch — the
 * same {@code epochOf(chainDb tip slot)} quantity GetEpochNo computes — else {@code null}
 * (NeutralNonce ⇒ the CLI refuses, the pre-binding safe behaviour).
 */
final class TipAlignedNoncesTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces nonces(int tag) {
    return new PraosNonces(
        new Nonce(filled(32, tag)),
        new Nonce(filled(32, tag + 1)),
        new Nonce(filled(32, tag + 2)),
        new Nonce(filled(32, tag + 3)),
        new Nonce(filled(32, tag + 4)));
  }

  @Test
  void servesTheSettledNoncesWhileTheEpochsAgree() {
    PraosNonces settled = nonces(0x10);
    Supplier<PraosNonces> guarded =
        MultiPeerFollowBoot.tipAlignedNonces(() -> settled, () -> 669L, () -> 669L);
    assertSame(settled, guarded.get(), "matching epochs serve the settled nonces");
  }

  @Test
  void refusesWhenTheTipMovedOn() {
    PraosNonces settled = nonces(0x10);
    Supplier<PraosNonces> guarded =
        MultiPeerFollowBoot.tipAlignedNonces(() -> settled, () -> 669L, () -> 670L);
    assertNull(
        guarded.get(),
        "settled 669 vs tip 670: a stale η must not reach the CLI (it would print a wrong list)");
  }

  @Test
  void refusesWhenTipEpochUnknown() {
    // R7/N1: the MIN_VALUE serve arm is gone. An unreadable tip (empty store) refuses
    // fail-closed instead of serving the settled η against an unknown GetEpochNo — the old
    // arm served here, reopening the stage-12→first-adoption window.
    PraosNonces settled = nonces(0x10);
    Supplier<PraosNonces> guarded =
        MultiPeerFollowBoot.tipAlignedNonces(() -> settled, () -> 669L, () -> Long.MIN_VALUE);
    assertNull(guarded.get(), "an unknown tip epoch refuses, never serves a stale η");
  }

  // ---- boundary-lag fixture: a real settled fold in epoch 0, tip published in epoch 1 --------

  private static final byte[] BASE_HASH = filled(32, 0xB0);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static byte[] blockBytes(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(
            new CborWriter()
                .writeArrayHeader(2)
                .writeArrayHeader(10)
                .writeUInt(blockNo)
                .writeUInt(slot)
                .writeBytes(prevHash)
                .writeBytes(filled(32, 0xA0))
                .writeBytes(filled(32, 0x22))
                .writeArrayHeader(2)
                .writeBytes(filled(64, 0x33))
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
                .toByteArray())
        .toByteArray();
  }

  private static byte[] appendBlock(ChainDb db, long blockNo, long slot, byte[] prevHash) {
    byte[] b = blockBytes(blockNo, slot, prevHash);
    BlockHeader h = BlockHeader.decode(b);
    assertTrue(
        db.addBlock(new ChainDb.Block(blockNo, slot, h.headerHash(), prevHash, b, new byte[] {0x01})),
        "block " + blockNo + " appended");
    return h.headerHash();
  }

  @Test
  void boundaryLagFixtureRefusesTheStaleEta(@TempDir Path dir) {
    // R7/N1: the stage-12→first-adoption window through the real chain tip (the production
    // supplier: epochOf(chainDb tip slot), what GetEpochNo computes). Blocks at slots 5 and 15
    // (10-slot epochs, k=1) settle the first, so the settled fold sits in epoch 0 while the tip
    // is already in epoch 1 — tag-13 refuses. A third block at slot 18 (still epoch 1) settles
    // the slot-15 block, the epochs realign, and the settled nonces serve again.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      byte[] h0 = appendBlock(db, 0, 5, BASE_HASH);
      byte[] h1 = appendBlock(db, 1, 15, h0);
      db.awaitSettled();

      SettledNonceCheckpointer checkpointer =
          new SettledNonceCheckpointer(
              nonces(0x01),
              0L,
              new HashMap<>(),
              BASE_HASH,
              Long.MIN_VALUE,
              TEN_SLOT_EPOCHS,
              2L,
              dir.resolve("praos-nonce"));
      checkpointer.advance(db);
      assertEquals(
          5L,
          db.settledTip().orElseThrow().slotNo(),
          "k=1 settles all but the tip: the settled tip is the slot-5 block");
      assertEquals(0L, checkpointer.settledEpoch(), "the settled fold sits in epoch 0");

      Supplier<PraosNonces> guarded =
          MultiPeerFollowBoot.tipAlignedNonces(
              checkpointer::praosNoncesSnapshot,
              checkpointer::settledEpoch,
              () ->
                  db.tip()
                      .map(t -> TEN_SLOT_EPOCHS.epochOf(t.slotNo()))
                      .orElse(Long.MIN_VALUE));
      assertNull(
          guarded.get(),
          "settled epoch 0 vs tip epoch 1 (a restart in the first k blocks of the epoch,"
              + " volatile suffix in N+1): tag-13 must refuse, not serve η(0) against"
              + " GetEpochNo == 1");

      appendBlock(db, 2, 18, h1);
      db.awaitSettled();
      checkpointer.advance(db);
      assertEquals(
          15L,
          db.settledTip().orElseThrow().slotNo(),
          "k=1 settles all but the tip: the settled tip is now the slot-15 block");
      assertEquals(1L, checkpointer.settledEpoch(), "the settled fold reached epoch 1");
      assertSame(
          checkpointer.praosNoncesSnapshot(),
          guarded.get(),
          "epochs realigned at the tip: the settled nonces are served again");
    }
  }

  @Test
  void settledEpochTracksTheFoldAcrossTheBoundary(@TempDir Path dir) {
    // The guard's settled side is only meaningful if it follows the fold: three linked blocks
    // (slots 5, 15, 25) settle the first two (k=1), so the fold — and the epoch — reach epoch 2.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      byte[] prev = BASE_HASH;
      long[] slots = {5, 15, 25};
      for (int i = 0; i < slots.length; i++) {
        byte[] b = blockBytes(i, slots[i], prev);
        BlockHeader h = BlockHeader.decode(b);
        assertTrue(
            db.addBlock(new ChainDb.Block(i, slots[i], h.headerHash(), prev, b, new byte[] {0x01})),
            "block " + i + " appended");
        prev = h.headerHash();
      }
      db.awaitSettled();

      SettledNonceCheckpointer checkpointer =
          new SettledNonceCheckpointer(
              nonces(0x01),
              0L,
              new HashMap<>(),
              BASE_HASH,
              Long.MIN_VALUE,
              TEN_SLOT_EPOCHS,
              2L,
              dir.resolve("praos-nonce"));
      assertEquals(0L, checkpointer.settledEpoch(), "the seed epoch before the fold");
      checkpointer.advance(db);
      assertEquals(
          db.settledTip().orElseThrow().slotNo(),
          15L,
          "k=1 settles all but the tip: the settled tip is the slot-15 block");
      assertEquals(1L, checkpointer.settledEpoch(), "the settled fold sits in epoch 1");
    }
  }
}
