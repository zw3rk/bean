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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.ledger.conway.RawTx;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (M-PACKQ): {@code BlockPacker.pack} re-encoded the <b>whole body</b> —
 * {@code BlockForge.body(selectedRaw).size()} — once per candidate, with no early exit once the
 * block is full. Past the fill point every remaining candidate still appended, re-encoded ~88 KiB,
 * failed the limit and was removed again: {@code O(N × maxBlockBodySize)} per forge tick, and
 * {@code ProducerWiring.packForForgeRechecked} can run it twice.
 *
 * <p><b>Measured before assuming (the house rule).</b> {@code BlockPackerBench} (JMH,
 * {@code gc.alloc.rate.norm}, deployed maxBlockBodySize 90112, ~330-byte payments):
 *
 * <pre>
 *   mempool depth   allocated per pack
 *             250            44.0 MB
 *            1000           373.2 MB
 *          10 000             4.35 GB
 *          50 000            22.0 GB
 * </pre>
 *
 * A 250-transaction mempool fills the body, so every one of those rows produces the SAME ~88 KiB
 * block. Wall time on a loaded box tracked it (≈14 ms → ≈1.0 s → ≈8.4 s per pack) against a 1 s
 * slot. The finding is confirmed, not retracted.
 *
 * <p><b>The fix is a conservative pre-filter, not a re-implementation.</b> Appending a transaction
 * grows the body by at least its own bytes (the segments splice them verbatim and every CBOR
 * header only grows), so a candidate whose own bytes already overflow the remaining room cannot
 * possibly fit and needs no re-encode to reject. Candidates that pass the pre-filter still take
 * the exact re-encode, so the selected set, the byte count and both drop counters are unchanged —
 * which the first test below pins directly.
 *
 * <p>This test measures <b>allocated bytes</b>, not wall time: it is the quantity the profile
 * showed was quadratic, it is stable under a loaded machine, and the before/after gap is two
 * orders of magnitude, so the bound needs no tuning.
 */
final class Regression_m_packq_packer_cost_is_not_quadratic_in_mempool_depth {

  /** Conway's deployed maxBlockBodySize on preview, preprod and mainnet. */
  private static final long MAX_BLOCK_BODY_SIZE = 90_112L;

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

  private static byte[] addr(int fill) {
    byte[] a = new byte[57];
    java.util.Arrays.fill(a, 1, a.length, (byte) fill);
    return a;
  }

  /** A ~330-byte one-input / two-output payment with one vkey witness, distinct per {@code i}. */
  private static RawTx paymentTx(int i) {
    byte[] txId = new byte[32];
    txId[0] = (byte) (i >>> 24);
    txId[1] = (byte) (i >>> 16);
    txId[2] = (byte) (i >>> 8);
    txId[3] = (byte) i;
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr(0x11))
            .writeUInt(1)
            .writeUInt(1_500_000L)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr(0x22))
            .writeUInt(1)
            .writeUInt(2_500_000L)
            .writeUInt(2)
            .writeUInt(170_000L)
            .writeUInt(3)
            .writeUInt(100_000_000L + i)
            .toByteArray();
    byte[] witnessSet =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32])
            .writeBytes(new byte[64])
            .toByteArray();
    return new RawTx(body, witnessSet, null, true);
  }

  private static List<RawTx> mempool(int n) {
    List<RawTx> txs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      txs.add(paymentTx(i));
    }
    return List.copyOf(txs);
  }

  private static final BlockPacker.Limits LIMITS =
      new BlockPacker.Limits(MAX_BLOCK_BODY_SIZE, 0, 0);

  private static long allocatedByPacking(List<RawTx> snapshot) {
    long before = THREADS.getCurrentThreadAllocatedBytes();
    BlockPacker.Packed<RawTx> packed = BlockPacker.packRaw(snapshot, LIMITS);
    long after = THREADS.getCurrentThreadAllocatedBytes();
    if (packed.selected().isEmpty()) {
      throw new IllegalStateException("the fixture must fill a block");
    }
    return after - before;
  }

  /**
   * (+) The fix must be observationally invisible: a deeper mempool over the same limit selects the
   * same prefix, reports the same body size, and counts the same drops. Pinned first, because a
   * cheaper packer that packs a DIFFERENT body is a forge bug, not an optimisation.
   */
  @Test
  void aDeeperMempoolPacksExactlyTheSameBlock() {
    BlockPacker.Packed<RawTx> shallow = BlockPacker.packRaw(mempool(400), LIMITS);
    BlockPacker.Packed<RawTx> deep = BlockPacker.packRaw(mempool(4_000), LIMITS);

    assertTrue(shallow.selected().size() > 1, "the fixture must actually fill a block");
    assertEquals(
        shallow.selected().size(),
        deep.selected().size(),
        "the same transactions fit whatever follows them in the snapshot");
    assertEquals(shallow.bodySize(), deep.bodySize(), "and the body is byte-for-byte the same size");
    assertEquals(0, shallow.droppedForExUnits());
    assertEquals(0, deep.droppedForExUnits());
    assertEquals(
        400 - shallow.selected().size(),
        shallow.droppedForSize(),
        "every unselected candidate is counted as dropped for size");
    assertEquals(4_000 - deep.selected().size(), deep.droppedForSize());
  }

  /**
   * (+) The load-bearing packing rule survives: a candidate too big for the remaining room is
   * skipped, and a LATER, smaller candidate that still fits is taken. The pre-filter must reject
   * only what genuinely cannot fit, never short-circuit the scan.
   */
  @Test
  void aLaterSmallerCandidateStillFitsAfterAnOversizedOneIsSkipped() {
    RawTx small = paymentTx(1);
    byte[] hugeBody = new byte[4_000];
    hugeBody[0] = (byte) 0xA0; // a well-formed-enough placeholder; the packer only measures bytes
    RawTx huge = new RawTx(hugeBody, small.witnessSet(), null, true);

    // Room for the small transaction but not the huge one.
    long limit = BlockPacker.packRaw(List.of(small, small), LIMITS).bodySize();
    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(List.of(small, huge, small), new BlockPacker.Limits(limit, 0, 0));

    assertEquals(2, packed.selected().size(), "the two small transactions are packed");
    assertEquals(1, packed.droppedForSize(), "the oversized one is skipped, not a stop signal");
  }

  /**
   * (−) The defect: the cost of a pack must not scale with mempool depth once the block is full.
   * Measured as allocated bytes — the quantity the JMH profile showed running away (44 MB at 250
   * candidates, 4.35 GB at 10 000, for the identical 88 KiB block).
   */
  @Test
  void packingADeepMempoolMustNotCostOrdersOfMagnitudeMoreThanAFullBlock() {
    List<RawTx> full = mempool(250); // ≈ one full body, nothing wasted
    List<RawTx> deep = mempool(10_000); // the same body, 9 750 candidates that cannot fit

    // Warm the paths so JIT compilation is not charged to whichever runs first.
    allocatedByPacking(full);
    allocatedByPacking(deep);

    long atFull = allocatedByPacking(full);
    long atDepth = allocatedByPacking(deep);

    assertTrue(
        atDepth < 4 * atFull,
        () ->
            "packing a 10 000-candidate mempool allocated "
                + atDepth / 1_048_576
                + " MiB against "
                + atFull / 1_048_576
                + " MiB for the same full block from 250 candidates ("
                + (atFull == 0 ? "n/a" : String.valueOf(atDepth / atFull))
                + "×) — the body is re-encoded for candidates that cannot fit");
  }
}
