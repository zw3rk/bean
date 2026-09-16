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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: a UTxO created in the window the follow re-applies after a restart was silently
 * dropped from {@code query utxo}.
 *
 * <p>Root-caused on a live magic-164 node (2026-06-25). bean's off-heap LSM overlay persisted its
 * applied point further than the durable chain-store tip: a clean exit checkpoints the overlay at
 * its <b>live</b> tip Y (slot 2341791 in the field), while the chain store's durable tip lagged at
 * X (slot 2296694) because the volatile (&lt;k) blocks above X were lost on the restart. On resume
 * {@link com.zw3rk.bean.node.NodeFollower} correctly re-follows from the EARLIER point X and
 * re-fetches/re-applies the blocks in (X, Y] — but {@link SnapshotUtxoLsm#apply}'s idempotency
 * guard ({@code point.slot() <= currentPoint.slot() -> skip}) saw the overlay already at Y and
 * <b>skipped every re-applied block in the window</b>. A real 10,000-ADA funding UTxO that landed
 * in (X, Y] was therefore never (re-)added to the overlay and was permanently missing from {@code
 * query utxo}, even though a stock cardano-node at the same tip showed it.
 *
 * <p>The fix realigns the overlay's applied point back to the resume point before the re-follow, so
 * the re-applied window is genuinely re-applied (LSM puts/tombstones are idempotent), and never
 * lets the persisted overlay point exceed the durable chain-store tip.
 */
final class Regression_overlay_resume_gap_skips_window {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  /** A Conway ada-only TxOut {@code {0: address, 1: coin}}. */
  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] txInQuery(byte[] txid, long ix) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txid)
        .writeUInt(ix)
        .toByteArray();
  }

  private static int mapSize(byte[] utxoMapCbor) {
    return (int) new CborReader(MemorySegment.ofArray(utxoMapCbor)).readMapHeader();
  }

  /** A block: one valid tx spending {@code (spendTxid, 0)} and creating {@code newTxOut}. */
  private static ConwayBlockBody spendAndCreate(byte[] spendTxid, byte[] newTxOut) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxid)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxid, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  private static byte[] bodyTxId(ConwayBlockBody block) {
    return ConwayTx.txId(block.transactions().get(0).bodyBytes());
  }

  private static LedgerPoint at(long slot) {
    return new LedgerPoint(slot, new byte[] {(byte) slot, (byte) (slot >>> 8)});
  }

  /**
   * The field scenario, minimised and faithful: on restart the overlay's applied point is already
   * at slot Y (its prior-run checkpoint) while the funding UTxO created in the window (X, Y] is
   * <b>absent</b> from this overlay — the prior run's volatile state that held it was lost, while
   * the checkpoint persisted past it. The follow re-fetches the window from the EARLIER chain-store
   * tip X and re-applies the funding block. Before the fix {@link SnapshotUtxoLsm#apply} SKIPS it
   * ({@code fundPoint.slot() ≤ currentPoint Y}), so the funding UTxO stays missing — a permanent gap
   * in {@code query utxo}. After the fix, {@link SnapshotUtxoLsm#realignTo} rewinds the applied
   * point to X first, so re-applying the window re-creates the output.
   *
   * <p>The funding output is created ONLY by the re-applied window block (never applied to this
   * overlay before the "restart"), so its presence afterward is the load-bearing discriminator
   * between the broken (skip) and fixed (realign + re-apply) behaviour.
   */
  @Test
  void reapplyingTheWindowAfterAResumeRecreatesItsOutputs(@TempDir Path dir) throws Exception {
    byte[] addrFund = enterpriseAddr(0xF0);
    byte[] seedTxId = txId(0x01); // the input the window's funding tx spends (seeded in the base)
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(seedTxId, 0, conwayTxOut(enterpriseAddr(0x01), 50)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint resumePoint = at(2_296_694L); // X — the chain store's durable tip after restart
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, at(2_296_000L), 2160, null);

      // Simulate the restart state: the overlay's applied point raced ahead to Y, but WITHOUT the
      // funding output (the volatile state that held it was lost on the restart). A single unrelated
      // block at Y advances currentPoint to Y while touching nothing the test reads.
      ConwayBlockBody unrelated = spendAndCreate(txId(0x99), conwayTxOut(enterpriseAddr(0x02), 1));
      utxo.apply(at(2_341_791L), unrelated); // Y — the overlay's (ahead) live tip after the restart
      assertEquals(2_341_791L, utxo.currentPoint().slot(), "overlay applied point is ahead at Y");

      // The funding block lives in the window (X, Y] and creates the 10,000-ADA UTxO. It was NEVER
      // applied to this overlay (its create is absent), so the re-follow must re-apply it.
      byte[] fundTxOut = conwayTxOut(addrFund, 10_000_000_000L);
      ConwayBlockBody fundBlock = spendAndCreate(seedTxId, fundTxOut);
      byte[] fundTxId = bodyTxId(fundBlock);
      LedgerPoint fundPoint = at(2_300_000L); // X < fundPoint < Y
      assertEquals(
          0, mapSize(utxo.byTxIn(txInQuery(fundTxId, 0))), "funding UTxO absent on the gapped overlay");

      // Re-follow WITHOUT realigning first. This is the field bug: the window block is at a slot
      // ≤ currentPoint Y, so the guard treated it as re-delivery and skipped it, and the funding
      // UTxO stayed missing. It is now caught instead of silently dropped — this overlay never
      // applied fundPoint, so it is novel, not re-delivery (see
      // Regression_novel_earlier_slot_block_is_not_silently_dropped). The legitimate resume path
      // realigns first, below, and is unaffected.
      assertThrows(
          IllegalStateException.class,
          () -> utxo.apply(fundPoint, fundBlock),
          "re-applying a window without realigning first must fail loud, not gap query utxo");

      // The fix: realign the overlay's applied point back to the resume point X, then re-apply.
      assertTrue(utxo.realignTo(resumePoint), "the ahead overlay must report it had to rewind");
      assertEquals(
          resumePoint.slot(), utxo.currentPoint().slot(), "overlay rewound to the resume point");
      utxo.apply(fundPoint, fundBlock); // now slot > currentPoint X, so NOT skipped

      assertEquals(
          1,
          mapSize(utxo.byTxIn(txInQuery(fundTxId, 0))),
          "the 10,000-ADA funding UTxO must be re-created by the re-applied window block — it was"
              + " silently skipped before the fix (point.slot() <= currentPoint), gapping query"
              + " utxo");
    }
  }

  /**
   * The invariant the fix enforces: {@link SnapshotUtxoLsm#realignTo} must never advance the
   * applied point forward (that would create the gap it exists to close). Realigning to a point at
   * or above the current tip is a no-op.
   */
  @Test
  void realignNeverAdvancesTheAppliedPoint(@TempDir Path dir) throws Exception {
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, at(100L), 2160, null);
      utxo.apply(at(200L), spendAndCreate(txId(0x10), conwayTxOut(enterpriseAddr(0x10), 5)));
      assertEquals(200L, utxo.currentPoint().slot());

      utxo.realignTo(at(300L)); // ahead of the tip — must not advance
      assertEquals(200L, utxo.currentPoint().slot(), "realign must never move the point forward");
      assertTrue(utxo.currentPoint().slot() <= 200L);
    }
  }
}
