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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.MempoolPruneBlockSink;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Adopt-throughput under sustained tx-flood load (lode/plan/leios-adopt-throughput-under-load.md).
 *
 * <p><b>The gap.</b> With the enforce veto blocking ahead-forging, the leios producer's tip
 * advances <em>only</em> by adopting network blocks. Each adopted block ran a mempool revalidate
 * that re-scans the WHOLE mempool ({@code O(mempool)}), unconditionally, and doubled ({@code
 * MempoolPruneBlockSink} did {@code remove(ids)} → a full {@code rebuildWorkingOverlay} THEN an
 * unconditional {@code revalidate()} → a second fresh overlay). Under a tx flood the mempool grows
 * to thousands of txs, so the per-block adopt cost explodes and adopt throughput drops below the
 * network rate — the tip lags (live-confirmed 2026-07-22: an 18k-tx mempool froze the tip ~11 min).
 *
 * <p><b>The fix (this is the RED-before / GREEN-after gate).</b>
 *
 * <ul>
 *   <li><b>Fix A</b> — batch the prune to <em>once per adopted chunk</em> via {@code
 *       BlockSink.beginReorgBatch()/endReorgBatch()}: {@link MempoolPruneBlockSink} accumulates the
 *       confirmed tx-ids across the chunk's blocks and prunes/revalidates <em>once</em> at
 *       chunk-end, against the fully-folded live UTxO — {@code O(blocks × mempool)} → {@code
 *       O(chunks × mempool)}.
 *   <li><b>Fix B</b> — {@link Mempool#pruneConfirmed} does a <em>single</em> overlay rebuild
 *       handling both the confirmed-tx removal and the revalidate, instead of {@code remove}'s
 *       rebuild followed by {@code revalidate}'s second rebuild.
 * </ul>
 *
 * <p><b>Synthetic ground truth (no oracle, no network, deterministic).</b> A hand-minted 2000-tx
 * full-validation mempool over a synthetic base UTxO, adopting a 512-block branch through the REAL
 * {@link CompositeBlockSink} + a real in-heap UTxO fold sink + the real {@link
 * MempoolPruneBlockSink}. Because we mint the UTxO and the txs, every drain is known by
 * construction.
 *
 * <p>Acceptance predicates (from the plan, Part 3):
 *
 * <ol>
 *   <li><b>P1</b> — the instrumented {@link Mempool#revalidationPasses()} counter is {@code
 *       O(chunks)}, not {@code O(blocks)} — <b>RED</b> before Fix A (≈ blocks), <b>GREEN</b> after
 *       (== chunks).
 *   <li><b>P2</b> — batched == per-block final mempool held set (byte-identical ids + order) — the
 *       correctness guard: batching changes only the number of passes, never the result.
 *   <li><b>P3</b> — a throughput bound: the batched path does ≥ 8× fewer revalidation passes.
 * </ol>
 */
final class Regression_leios_adopt_throughput_under_load {

  private static final int N_TXS = 2000; // the observed flood mempool depth
  private static final int K_BLOCKS = 512; // a catch-up branch exercising the chunk path
  private static final int CHUNK = 16; // the effective leios adopt chunk (8 MiB / 512 KiB, §1.3)
  private static final long MAX_BYTES = 1L << 30; // budget well above N_TXS synthetic txs
  private static final HexFormat HEX = HexFormat.of();
  private static final WitnessSet NO_WITS = new WitnessSet(List.of());

  // ------------------------------------------------------------- synthetic scenario

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A distinct 32-byte id for tx/base index {@code n} (little-endian in the first 4 bytes). */
  private static byte[] id32(int n) {
    byte[] a = new byte[32];
    a[0] = (byte) n;
    a[1] = (byte) (n >>> 8);
    a[2] = (byte) (n >>> 16);
    a[3] = (byte) (n >>> 24);
    return a;
  }

  private static byte[] hash32(long slot) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (slot >>> (8 * i));
    }
    h[31] = (byte) 0xB1; // keep block hashes distinct from the base-input ids
    return h;
  }

  /** The synthetic base input tx index {@code i} spends (a distinct on-chain UTxO). */
  private static Transaction.Input baseIn(int i) {
    return new Transaction.Input(id32(i), 0);
  }

  /** A no-credential (0x80) bootstrap output — spendable with no vkey witness (matches PERF-8). */
  private static Transaction.Output out(long coin) {
    return new Transaction.Output(filled(29, 0x80), Transaction.Value.ada(coin));
  }

  /** A Conway tx body ({@code {0:[inputs], 1:[outputs]}}) spending {@code baseIn(i)}. */
  private static byte[] body(int i) {
    byte[] outEnc =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(enterpriseAddr(i))
            .writeUInt(1)
            .writeUInt(1000)
            .toByteArray();
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(baseIn(i).txId())
            .writeUInt(baseIn(i).index());
    w.writeUInt(1).writeArrayHeader(1).writeEncoded(outEnc);
    w.writeUInt(2).writeUInt(0); // a zero fee: a body without one does not decode
    return w.toByteArray();
  }

  private static byte[] enterpriseAddr(int i) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    a[1] = (byte) i;
    a[2] = (byte) (i >>> 8);
    return a;
  }

  /** The mempool key for tx {@code i} — Blake2b of its body, exactly as a block-decoded tx id. */
  private static byte[] txId(int i) {
    return ConwayTx.txId(body(i));
  }

  /** A minimal but structurally valid bare Conway header {@code [header_body(10), kes(448)]}. */
  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  /** A raw era-tagged Conway block {@code [7,[header, bodies, wits, aux{}, invalid[]]]}. */
  private static byte[] conwayBlock(List<byte[]> bodies) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bareHeader());
    w.writeArrayHeader(bodies.size());
    for (byte[] b : bodies) {
      w.writeEncoded(b);
    }
    w.writeArrayHeader(bodies.size());
    for (int i = 0; i < bodies.size(); i++) {
      w.writeMapHeader(0); // one empty witness set per body
    }
    w.writeMapHeader(0); // auxiliary_data_set
    w.writeArrayHeader(0); // invalid_transactions
    return w.toByteArray();
  }

  /** One adopted block: its raw bytes, its point, and the tx index it confirms (-1 ⇒ empty RB). */
  private record SynthBlock(byte[] raw, LedgerPoint point, int confirms) {}

  /**
   * The catch-up branch: one confirming block at the head of each 16-block chunk, the rest empty.
   */
  private static List<SynthBlock> branch() {
    List<SynthBlock> out = new ArrayList<>(K_BLOCKS);
    for (int b = 0; b < K_BLOCKS; b++) {
      int confirms = (b % CHUNK == 0 && b / CHUNK < N_TXS) ? b / CHUNK : -1;
      byte[] raw = confirms >= 0 ? conwayBlock(List.of(body(confirms))) : conwayBlock(List.of());
      out.add(new SynthBlock(raw, new LedgerPoint(1000L + b, hash32(1000L + b)), confirms));
    }
    return out;
  }

  /** A real in-heap UTxO fold sink: folds each block's spends/produces into the live base map. */
  private static final class FoldUtxoSink implements BlockSink {
    private final Map<Transaction.Input, UtxoEntry> live;

    FoldUtxoSink(Map<Transaction.Input, UtxoEntry> live) {
      this.live = live;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      BlockView v = BlockView.decode(rawBlock);
      if (!v.isParsed()) {
        return;
      }
      for (ConwayBlockBody.BlockTransaction bt : ConwayShapedBody.of(v).transactions()) {
        Transaction tx = bt.tx();
        for (Transaction.Input in : tx.inputs()) {
          live.remove(in);
        }
        List<Transaction.Output> outs = tx.outputs();
        for (int i = 0; i < outs.size(); i++) {
          live.put(new Transaction.Input(tx.txId(), i), UtxoEntry.ofCoin(1000));
        }
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      // The forward-only main scenario never rolls back; the negative test drives the mempool sink
      // directly (no fold), so a no-op here is sufficient.
    }
  }

  private record RunResult(long passes, List<String> heldIds) {}

  /** Admit N txs, then adopt the branch — per-block (no bracket) or batched (chunk brackets). */
  private static RunResult run(boolean batched) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    for (int i = 0; i < N_TXS; i++) {
      live.put(baseIn(i), UtxoEntry.ofCoin(1000));
    }
    Mempool mempool = new Mempool(live, null, -1, MAX_BYTES);
    mempool.setCurrentSlot(0);
    for (int i = 0; i < N_TXS; i++) {
      Transaction t = new Transaction(txId(i), List.of(baseIn(i)), List.of(out(1000)), 0);
      assertTrue(
          mempool.add(new Mempool.Tx(t, NO_WITS, Math.max(1, body(i).length))), "admit tx " + i);
    }
    assertEquals(N_TXS, mempool.size(), "the flood mempool is seeded");

    BlockSink composite =
        new CompositeBlockSink(List.of(new FoldUtxoSink(live), new MempoolPruneBlockSink(mempool)));
    List<SynthBlock> branch = branch();
    long before = mempool.revalidationPasses();
    if (batched) {
      for (int start = 0; start < branch.size(); start += CHUNK) {
        composite.beginReorgBatch();
        for (int b = start; b < Math.min(start + CHUNK, branch.size()); b++) {
          composite.applyBlock(branch.get(b).point(), branch.get(b).raw());
        }
        composite.endReorgBatch();
      }
    } else {
      for (SynthBlock sb : branch) {
        composite.applyBlock(sb.point(), sb.raw());
      }
    }
    List<String> held = new ArrayList<>(mempool.size());
    for (Mempool.Tx tx : mempool.snapshot()) {
      held.add(HEX.formatHex(tx.transaction().txId()));
    }
    return new RunResult(mempool.revalidationPasses() - before, held);
  }

  // ------------------------------------------------------------- P1 + P2 + P3

  @Test
  void batchedPruneIsOChunksAndByteEquivalentToPerBlock() {
    RunResult perBlock = run(false);
    RunResult batched = run(true);
    int chunks = (K_BLOCKS + CHUNK - 1) / CHUNK; // 32

    // P2 — equivalence: batching must NOT change the final mempool contents (ids + arrival order).
    assertEquals(
        perBlock.heldIds(), batched.heldIds(), "batched prune yields the identical final mempool");
    assertEquals(
        N_TXS - chunks,
        batched.heldIds().size(),
        "exactly the confirmed txs (one per chunk) drained; the rest survive");

    // P1 — the batched revalidation-pass count is O(chunks), not O(blocks).
    assertTrue(
        perBlock.passes() >= K_BLOCKS,
        "per-block adopt scales with blocks: passes=" + perBlock.passes() + " blocks=" + K_BLOCKS);
    assertTrue(
        batched.passes() <= 3L * chunks,
        "batched adopt is O(chunks): passes=" + batched.passes() + " chunks=" + chunks);

    // P3 — a throughput bound: at least an 8× reduction in whole-mempool passes.
    assertTrue(
        batched.passes() * 8 <= perBlock.passes(),
        "batched does >=8x fewer passes: batched="
            + batched.passes()
            + " perBlock="
            + perBlock.passes());
  }

  // ------------------------------------------------------------- negative: buffer clears on
  // rollback

  /**
   * Guard #1 (plan §Piece A): a mid-chunk rollback must clear the deferred confirmed-id buffer so
   * no stale id leaks into a later flush. Positive contrast: {@code begin → applyBlock(confirming)
   * → end} drains the tx (the batch flushed); Negative: {@code begin → applyBlock(confirming) →
   * rollbackTo → end} leaves the tx held (the batch was discarded), because the abandoned block's
   * confirmation must not survive the rollback.
   */
  @Test
  void deferredBatchIsDiscardedByAMidChunkRollback() {
    // Positive: a completed batch drains the confirmed tx.
    {
      Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
      live.put(baseIn(0), UtxoEntry.ofCoin(1000));
      Mempool mempool = new Mempool(live, null, -1, MAX_BYTES);
      mempool.setCurrentSlot(0);
      Transaction t = new Transaction(txId(0), List.of(baseIn(0)), List.of(out(1000)), 0);
      assertTrue(mempool.add(new Mempool.Tx(t, NO_WITS, 100)));

      MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
      LedgerPoint p = new LedgerPoint(1000, hash32(1000));
      sink.beginReorgBatch();
      sink.applyBlock(p, conwayBlock(List.of(body(0))));
      assertEquals(1, mempool.size(), "deferred: the confirmed tx is NOT drained mid-batch");
      sink.endReorgBatch();
      assertEquals(0, mempool.size(), "the completed batch flushes the drain");
    }

    // Negative: a rollback mid-batch discards the accumulation — the tx stays held.
    {
      Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
      live.put(baseIn(0), UtxoEntry.ofCoin(1000));
      Mempool mempool = new Mempool(live, null, -1, MAX_BYTES);
      mempool.setCurrentSlot(0);
      Transaction t = new Transaction(txId(0), List.of(baseIn(0)), List.of(out(1000)), 0);
      assertTrue(mempool.add(new Mempool.Tx(t, NO_WITS, 100)));

      MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
      LedgerPoint p = new LedgerPoint(1000, hash32(1000));
      sink.beginReorgBatch();
      sink.applyBlock(p, conwayBlock(List.of(body(0))));
      sink.rollbackTo(new LedgerPoint(0, hash32(0))); // abandons the block — clears the buffer
      sink.endReorgBatch(); // no stale-id leak: nothing to flush
      assertEquals(
          1, mempool.size(), "a mid-batch rollback discards the deferred drain (guard #1)");
      assertTrue(
          mempool.hasTx(txId(0)), "the abandoned block's confirmed tx returns to the mempool");
    }
  }
}
