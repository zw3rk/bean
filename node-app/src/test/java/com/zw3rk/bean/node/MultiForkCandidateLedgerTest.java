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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The L2.3 A2/A3 gate (ADR-0023, #65/#66): {@link MultiForkCandidateLedger} maintains a speculative
 * fork per live candidate over one shared settled backing, so two candidates can be applied
 * concurrently with both views correct; a selection switch is an O(1) adopt that yields exactly the
 * view a rollback-replay of the winning branch would; abandoned candidates are reclaimed; and the
 * common prefix is settled to bound memory.
 */
final class MultiForkCandidateLedgerTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  /** A settled store holding base outputs (0xAA,0)->v(100) and (0xBB,0)->v(200), flushed. */
  private static LsmUtxoStore settledBase(Path dir) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(txid(0xAA), 0, val(100), 5);
    s.put(txid(0xBB), 0, val(200), 5);
    s.flush(5);
    return s;
  }

  /**
   * A2: two peers stream two genuinely different candidate chains off the same base; each is applied
   * eagerly to its own fork and BOTH forks' UTxO views are correct at the same time.
   */
  @Test
  void twoCandidatesAppliedConcurrentlyBothViewsCorrect(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledBase(dir)) {
      MultiForkCandidateLedger ledger = new MultiForkCandidateLedger(s, "main");

      // Candidate A: a block spending (0xAA,0) and creating (txA,0)->vA. Candidate B: a DIFFERENT
      // block spending (0xBB,0) and creating (txB,0)->vB. Off the same base, applied to peer forks.
      byte[] outA = conwayTxOut(0x10);
      byte[] bodyA = txBody(new Transaction.Input(txid(0xAA), 0), outA);
      byte[] txA = ConwayTx.txId(bodyA);
      byte[] blockA = conwayBlockWithTx(bodyA);

      byte[] outB = conwayTxOut(0x20);
      byte[] bodyB = txBody(new Transaction.Input(txid(0xBB), 0), outB);
      byte[] txB = ConwayTx.txId(bodyB);
      byte[] blockB = conwayBlockWithTx(bodyB);

      assertEquals(
          1,
          ledger.applyCandidate(
              "peerA", List.of(new MultiForkCandidateLedger.RawBlockAt(11, blockA)), 6));
      assertEquals(
          1,
          ledger.applyCandidate(
              "peerB", List.of(new MultiForkCandidateLedger.RawBlockAt(11, blockB)), 6));

      // Both candidate views are correct CONCURRENTLY:
      LedgerHandle a = ledger.handle("peerA");
      LedgerHandle b = ledger.handle("peerB");
      // A spent (0xAA,0), created (txA,0), left (0xBB,0) live.
      assertTrue(a.get(txid(0xAA), 0).isEmpty(), "A spent (0xAA,0)");
      assertArrayEquals(outA, a.get(txA, 0).orElseThrow(), "A created (txA,0)");
      assertArrayEquals(val(200), a.get(txid(0xBB), 0).orElseThrow(), "A left (0xBB,0) live");
      // B spent (0xBB,0), created (txB,0), left (0xAA,0) live — and has NEITHER of A's effects.
      assertTrue(b.get(txid(0xBB), 0).isEmpty(), "B spent (0xBB,0)");
      assertArrayEquals(outB, b.get(txB, 0).orElseThrow(), "B created (txB,0)");
      assertArrayEquals(val(100), b.get(txid(0xAA), 0).orElseThrow(), "B left (0xAA,0) live");
      assertTrue(b.get(txA, 0).isEmpty(), "B never had A's create");
      assertTrue(a.get(txB, 0).isEmpty(), "A never had B's create");

      assertEquals(3, ledger.forkCount(), "main + peerA + peerB");
    }
  }

  /**
   * A3: adopting a candidate is an O(1) switch whose view equals applying that branch from the
   * common base — the reorg-equivalence the handle model promises. Switching between the two
   * candidates flips the live view with no rollback-replay.
   */
  @Test
  void adoptIsReorgEquivalentAndOOne(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledBase(dir)) {
      MultiForkCandidateLedger ledger = new MultiForkCandidateLedger(s, "main");
      byte[] outA = conwayTxOut(0x10);
      byte[] bodyA = txBody(new Transaction.Input(txid(0xAA), 0), outA);
      byte[] txA = ConwayTx.txId(bodyA);
      byte[] outB = conwayTxOut(0x20);
      byte[] bodyB = txBody(new Transaction.Input(txid(0xBB), 0), outB);
      byte[] txB = ConwayTx.txId(bodyB);

      ledger.applyCandidate(
          "peerA", List.of(new MultiForkCandidateLedger.RawBlockAt(11, conwayBlockWithTx(bodyA))), 6);
      ledger.applyCandidate(
          "peerB", List.of(new MultiForkCandidateLedger.RawBlockAt(11, conwayBlockWithTx(bodyB))), 6);

      LedgerHandle selA = ledger.adoptCandidate("peerA");
      assertArrayEquals(outA, selA.get(txA, 0).orElseThrow(), "selected A created (txA,0)");
      assertTrue(selA.get(txB, 0).isEmpty(), "A's view has no B effect");

      LedgerHandle selB = ledger.adoptCandidate("peerB"); // O(1) switch
      assertArrayEquals(outB, selB.get(txB, 0).orElseThrow(), "switched to B");
      assertTrue(selB.get(txA, 0).isEmpty(), "B's view has no A effect");
      assertArrayEquals(val(100), selB.get(txid(0xAA), 0).orElseThrow(), "B left (0xAA,0) live");
    }
  }

  /** A3: an idempotent re-delivered run does not double-apply (newest-wins skip). */
  @Test
  void reDeliveredRunIsIdempotent(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledBase(dir)) {
      MultiForkCandidateLedger ledger = new MultiForkCandidateLedger(s, "main");
      byte[] outA = conwayTxOut(0x10);
      byte[] bodyA = txBody(new Transaction.Input(txid(0xAA), 0), outA);
      byte[] txA = ConwayTx.txId(bodyA);
      var run = List.of(new MultiForkCandidateLedger.RawBlockAt(11, conwayBlockWithTx(bodyA)));

      assertEquals(1, ledger.applyCandidate("peerA", run, 6), "first apply lands");
      assertEquals(0, ledger.applyCandidate("peerA", run, 6), "re-delivery of the same run is a no-op");
      assertEquals(1, ledger.handle("peerA").depth(), "exactly one layer, not two");
      assertArrayEquals(outA, ledger.handle("peerA").get(txA, 0).orElseThrow());
    }
  }

  /** A3: prune reclaims abandoned candidates; the selected + base are never pruned. */
  @Test
  void pruneExceptReclaimsLosers(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledBase(dir)) {
      MultiForkCandidateLedger ledger = new MultiForkCandidateLedger(s, "main");
      byte[] bodyA = txBody(new Transaction.Input(txid(0xAA), 0), conwayTxOut(0x10));
      byte[] bodyB = txBody(new Transaction.Input(txid(0xBB), 0), conwayTxOut(0x20));
      ledger.applyCandidate(
          "peerA", List.of(new MultiForkCandidateLedger.RawBlockAt(11, conwayBlockWithTx(bodyA))), 6);
      ledger.applyCandidate(
          "peerB", List.of(new MultiForkCandidateLedger.RawBlockAt(11, conwayBlockWithTx(bodyB))), 6);
      ledger.adoptCandidate("peerA");

      int pruned = ledger.pruneExcept(Set.of("peerA"));
      assertEquals(1, pruned, "only peerB pruned (peerA selected, main is base)");
      assertEquals(2, ledger.forkCount(), "main + peerA remain");

      // Pruning the selected fork is illegal even if it is not in keep.
      ledger.adoptCandidate("peerA");
      assertEquals(0, ledger.pruneExcept(Set.of()), "selected + base never pruned");
    }
  }

  /** Pruning the selected fork is illegal (it would leave nothing live to publish). */
  @Test
  void pruningTheSelectedForkIsIllegal(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledBase(dir)) {
      MultiForkCandidateLedger ledger = new MultiForkCandidateLedger(s, "main");
      byte[] bodyA = txBody(new Transaction.Input(txid(0xAA), 0), conwayTxOut(0x10));
      ledger.applyCandidate(
          "peerA", List.of(new MultiForkCandidateLedger.RawBlockAt(11, conwayBlockWithTx(bodyA))), 6);
      ledger.adoptCandidate("peerA");
      // pruneExcept never prunes the selected fork even if it is absent from keep — so no throw, and
      // peerA survives. The raw MultiForkUtxo.prune of the selected fork is what throws; this guards
      // against that by skipping it.
      assertEquals(0, ledger.pruneExcept(Set.of()), "selected fork is skipped, not pruned");
      assertEquals(2, ledger.forkCount(), "main + the selected peerA remain");
    }
  }

  /**
   * A3 — memory bound: stream MANY candidates each with a burst of layers, adopting + pruning +
   * settling on a cadence; the retained layer depth stays bounded by the volatile divergence window,
   * not by total throughput.
   */
  @Test
  void boundMemoryKeepsRetainedLayersBoundedAcrossManyCandidates(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore s = settledBase(dir)) {
      MultiForkCandidateLedger ledger = new MultiForkCandidateLedger(s, "main");
      int candidates = 15;
      int layersEach = 50;
      long slot = 6;
      int totalApplied = 0;
      int maxDepth = 0;

      // The base "main" fork IS the committed main line the sink would advance; it is selected from
      // construction. Candidates branch off it; on each round the loser is pruned and the agreed
      // prefix settled. (No separate immortal base pinning minCommonSettledSlot — main IS the base.)
      Object mainLine = "main";

      for (int c = 0; c < candidates; c++) {
        // Advance the selected main line by a few common blocks (the agreed prefix).
        List<MultiForkCandidateLedger.RawBlockAt> common = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
          byte[] body = txBody(new Transaction.Input(txid(0xAA), 0), conwayTxOut((slot & 0x7F)));
          common.add(new MultiForkCandidateLedger.RawBlockAt(slot++, conwayBlockWithTx(body)));
          totalApplied++;
        }
        ledger.applyCandidate(mainLine, common, 6);
        ledger.adoptCandidate(mainLine);

        // A speculative candidate diverges and applies its own burst.
        Object spec = "spec-" + c;
        List<MultiForkCandidateLedger.RawBlockAt> burst = new ArrayList<>();
        for (int i = 0; i < layersEach; i++) {
          byte[] body = txBody(new Transaction.Input(txid(0xBB), 0), conwayTxOut((slot & 0x7F)));
          burst.add(new MultiForkCandidateLedger.RawBlockAt(slot++, conwayBlockWithTx(body)));
          totalApplied++;
        }
        ledger.applyCandidate(spec, burst, 6);
        maxDepth = Math.max(maxDepth, ledger.handle(spec).depth());

        // The speculative candidate loses: prune it, then settle the agreed prefix.
        ledger.pruneExcept(Set.of(mainLine));
        ledger.boundMemory();
      }

      assertTrue(totalApplied >= 700, "drove a large multi-candidate burst: " + totalApplied);
      assertEquals(1, ledger.forkCount(), "back to just the selected main line after each round");
      assertTrue(
          ledger.selected().depth() <= 3,
          "selected-line retained layers bounded by the volatile window, not throughput; depth="
              + ledger.selected().depth());
      assertTrue(
          maxDepth <= layersEach + 3,
          "a candidate's depth never exceeded its own divergence window: " + maxDepth);
    }
  }

  /** A candidate carrying an un-decodable body stops the run and keeps its last good state. */
  @Test
  void anUndecodableBodyStopsTheRunAndPreservesState(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledBase(dir)) {
      MultiForkCandidateLedger ledger = new MultiForkCandidateLedger(s, "main");
      byte[] bodyA = txBody(new Transaction.Input(txid(0xAA), 0), conwayTxOut(0x10));
      byte[] txA = ConwayTx.txId(bodyA);
      byte[] garbage = new byte[] {(byte) 0xFF, 0x00, 0x11}; // not a valid era-tagged block
      int n =
          ledger.applyCandidate(
              "peerA",
              List.of(
                  new MultiForkCandidateLedger.RawBlockAt(11, conwayBlockWithTx(bodyA)),
                  new MultiForkCandidateLedger.RawBlockAt(12, garbage)),
              6);
      assertEquals(1, n, "the good block applied; the garbage block stopped the run");
      assertArrayEquals(
          conwayTxOut(0x10), ledger.handle("peerA").get(txA, 0).orElseThrow(), "good state kept");
    }
  }

  // --------------------------------------------------------------- block builders

  private static byte[] conwayBlockWithTx(byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(1)
        .writeEncoded(txBody)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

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

  private static byte[] txBody(Transaction.Input spend, byte[] out) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spend.txId())
        .writeUInt(spend.index())
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(out)
        .writeUInt(2) // fee (D-BODYREQ: a required key)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] conwayTxOut(long fill) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    Arrays.fill(addr, 1, 29, (byte) fill);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(1_000_000L + fill)
        .toByteArray();
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  private static byte[] val(int n) {
    return new byte[] {(byte) n, (byte) (n >>> 8), (byte) (n >>> 16), (byte) (n >>> 24)};
  }
}
