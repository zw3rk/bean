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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link OffHeapIndex} is proven equivalent to the (well-tested) on-heap {@link InMemoryIndex} by a
 * <b>differential test</b>: fold the same real chain blocks into both and assert every query
 * agrees. This is the genesis-scale off-heap backing for {@code --from-genesis} (#115) — so its
 * projection must match the on-heap index byte-for-byte (it does; the matches round-trip through
 * {@code MatchCodec}). A spend test covers the spend-side store (#130 — a spend is recorded in a
 * separate map, never rewriting the create record), and a scale test folds many synthetic outputs
 * to show the off-heap store holds far more than a small heap could.
 */
final class OffHeapIndexTest {

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in = OffHeapIndexTest.class.getResourceAsStream("/blocks/" + name)) {
      return in.readAllBytes();
    }
  }

  private static List<BlockTransaction> txs(String fixture) throws IOException {
    return MultiEraBlockDecoder.transactions(fixture(fixture)).orElseThrow();
  }

  @Test
  void matchesTheOnHeapIndexOnRealBlocks(@TempDir Path dir) throws IOException {
    InMemoryIndex heap = new InMemoryIndex();
    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      // Two real blocks (Byron + Alonzo) folded identically into both indices.
      apply(heap, off, 100, 1, txs("mainnet-byron-block-1tx.cbor"));
      apply(heap, off, 200, 2, txs("preview-alonzo-head.cbor"));
      assertSameIndex(heap, off);
    }
  }

  @Test
  void spendMarksAMatchSpentViaTheSideMapLikeTheOnHeapIndex(@TempDir Path dir) throws IOException {
    InMemoryIndex heap = new InMemoryIndex();
    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      // Block 1 creates an output; block 2 spends it. The spend goes to the spend-side store
      // (#130),
      // NOT a rewrite of the create record — both indices must still agree the match is now spent.
      byte[] t1 = filled((byte) 0x11);
      byte[] addr = new byte[29]; // a Shelley payment-key-hash address (0x61 header + 28-byte hash)
      addr[0] = 0x61;
      for (int i = 1; i < 29; i++) {
        addr[i] = (byte) 0xab;
      }
      Transaction.Output out =
          new Transaction.Output(
              addr,
              new Transaction.Value(
                  5_000_000L, com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY));
      Transaction create = new Transaction(t1, List.of(), List.of(out), 0L);
      apply(heap, off, 300, 3, List.of(btx(create, true)));

      byte[] t2 = filled((byte) 0x22);
      Transaction spend = new Transaction(t2, List.of(new Transaction.Input(t1, 0)), List.of(), 0L);
      apply(heap, off, 400, 4, List.of(btx(spend, true)));

      OutputRef ref = new OutputRef(t1, 0);
      assertFalse(off.getMatch(ref).orElseThrow().isUnspent(), "the output is spent off-heap");
      assertEquals(heap.getMatch(ref), off.getMatch(ref), "spent match agrees with on-heap");
      assertEquals(asSet(heap.spentBy(t2)), asSet(off.spentBy(t2)), "spentBy agrees");
      // The create record + the spend-side store must also merge correctly through a SECONDARY
      // query
      // (resolve -> decodeMatch -> spentAt), not just getMatch by ref.
      assertEquals(
          asSet(heap.matchesByAddress(addr)),
          asSet(off.matchesByAddress(addr)),
          "spent output still resolves by address (create record + spent-side merge)");
      assertFalse(
          off.matchesByAddress(addr).get(0).isUnspent(), "and resolves as spent via the secondary");
      assertSameIndex(heap, off);
    }
  }

  @Test
  void holdsManySyntheticOutputsOffHeap(@TempDir Path dir) throws IOException {
    int n = 20_000;
    try (OffHeapIndex off = new OffHeapIndex(dir, n * 2L)) {
      for (int i = 0; i < n; i++) {
        byte[] txId = new byte[32];
        txId[0] = (byte) i;
        txId[1] = (byte) (i >>> 8);
        byte[] addr = new byte[29];
        addr[0] = 0x61;
        addr[1] = (byte) i;
        addr[2] = (byte) (i >>> 8);
        Transaction.Output out =
            new Transaction.Output(
                addr,
                new Transaction.Value(
                    1_000L + i, com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY));
        Transaction t = new Transaction(txId, List.of(), List.of(out), 0L);
        off.apply(new IngestBlock(new IndexPoint(1000L + i, txId), i, List.of(btx(t, true))));
      }
      // Every output is retrievable from the off-heap store.
      for (int i = 0; i < n; i += 137) {
        byte[] txId = new byte[32];
        txId[0] = (byte) i;
        txId[1] = (byte) (i >>> 8);
        assertTrue(off.getMatch(new OutputRef(txId, 0)).isPresent(), "output " + i);
      }
      assertEquals(n, off.allMatches().size());
    }
  }

  @Test
  void tablesStaySmallUntilKeysArriveRatherThanPreallocatingTheHint(@TempDir Path dir)
      throws IOException {
    // Regression (#145): the tables GROW on demand, so an index sized (hint) for 10M outputs but
    // fed
    // only tens of thousands keeps its tables grown for the ACTUAL keys — never a 10M-slot (~256 MB
    // each) pre-allocation. That dense growth is the whole point: a hash table is probed at random,
    // so pre-sizing it for the final count scatters the early keys across a multi-GB table and
    // page-faults on every probe. Growing from small keeps the fold's working set proportional to
    // progress.
    int n = 60_000;
    try (OffHeapIndex off = new OffHeapIndex(dir, 10_000_000)) {
      for (int i = 0; i < n; i++) {
        byte[] txId = new byte[32];
        txId[0] = (byte) i;
        txId[1] = (byte) (i >>> 8);
        txId[2] = (byte) (i >>> 16);
        byte[] addr = new byte[29];
        addr[0] = 0x61;
        addr[1] = (byte) i;
        addr[2] = (byte) (i >>> 8);
        Transaction.Output out =
            new Transaction.Output(
                addr,
                new Transaction.Value(
                    1_000L + i, com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY));
        Transaction t = new Transaction(txId, List.of(), List.of(out), 0L);
        off.apply(new IngestBlock(new IndexPoint(1000L + i, txId), i, List.of(btx(t, true))));
      }
      // A 10M-slot pre-allocation is ~256 MB per table; grown for 60k keys each table is a few MB.
      for (String map : List.of("matches", "byAddress", "byCreatingTx", "txById")) {
        long sz = tableSize(dir, map);
        assertTrue(
            sz < 16L << 20, map + " grew dense for the keys, not pre-allocated to 10M: " + sz);
      }
      assertEquals(n, off.allMatches().size(), "every output is still indexed after the grows");
    }
  }

  private static long tableSize(Path dir, String map) throws IOException {
    return java.nio.file.Files.size(dir.resolve(map).resolve("map.tbl"));
  }

  // -------------------------------------------------------------------- helpers

  private static void apply(
      InMemoryIndex heap, OffHeapIndex off, long slot, long blockNo, List<BlockTransaction> txs) {
    IndexPoint point = new IndexPoint(slot, hashOf(slot));
    heap.apply(new IngestBlock(point, blockNo, txs));
    off.apply(new IngestBlock(point, blockNo, txs));
  }

  /** Compare the full query surface of the two indices (order-independent). */
  private static void assertSameIndex(InMemoryIndex heap, OffHeapIndex off) {
    assertEquals(heap.tip(), off.tip(), "tip");
    Set<Match> heapMatches = asSet(heap.allMatches());
    assertEquals(heapMatches, asSet(off.allMatches()), "allMatches");
    for (Match m : heap.allMatches()) {
      assertEquals(heap.getMatch(m.ref()), off.getMatch(m.ref()), "getMatch " + m.ref());
      assertEquals(
          asSet(heap.matchesByAddress(m.address())),
          asSet(off.matchesByAddress(m.address())),
          "byAddress");
      assertEquals(
          asSet(heap.createdBy(m.ref().txId())), asSet(off.createdBy(m.ref().txId())), "createdBy");
      for (var asset : m.assets().quantities().keySet()) {
        assertEquals(
            asSet(heap.matchesByAsset(asset)), asSet(off.matchesByAsset(asset)), "byAsset");
        assertEquals(
            asSet(heap.matchesByPolicy(asset.policyId())),
            asSet(off.matchesByPolicy(asset.policyId())),
            "byPolicy");
      }
    }
  }

  private static Set<Match> asSet(List<Match> ms) {
    return new HashSet<>(ms);
  }

  private static BlockTransaction btx(Transaction tx, boolean valid) {
    WitnessSet empty = ConwayTx.decodeWitnessSet(new byte[] {(byte) 0xA0}); // empty map
    return new BlockTransaction(tx, new byte[0], empty, new byte[] {(byte) 0xA0}, null, valid);
  }

  private static byte[] filled(byte b) {
    byte[] x = new byte[32];
    java.util.Arrays.fill(x, b);
    return x;
  }

  private static byte[] hashOf(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    h[1] = (byte) (slot >>> 8);
    return h;
  }
}
