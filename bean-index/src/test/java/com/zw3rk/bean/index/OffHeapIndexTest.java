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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.cnt.Cip67;
import com.zw3rk.bean.index.cnt.Cip68;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.kalxas.adapter.LedgerAddressAdapter;
import com.zw3rk.bean.kalxas.model.Credential;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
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

  private static List<LedgerIndexingProjection.IndexingView> txs(String fixture)
      throws IOException {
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
      List<Match> streamedSpent = new ArrayList<>();
      off.forEachSpentBy(t2, streamedSpent::add);
      assertEquals(asSet(off.spentBy(t2)), asSet(streamedSpent), "streamed spentBy agrees");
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
  void spendOfAnUncreatedOutputStaysInvisible(@TempDir Path dir) throws IOException {
    // #154 RCA: spendOutput dropped its matches.containsKey guard (on the LSM it random-read the
    // matches runs PER SPEND, saturating the HDD and stalling the build). A spend whose output was
    // never created — impossible from genesis, but the guard is gone — must not surface a bogus
    // match: every read resolves through matches.get, which skips an absent create.
    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      byte[] t1 = filled((byte) 0x11); // an output that is NEVER created
      byte[] t2 = filled((byte) 0x22);
      Transaction spend = new Transaction(t2, List.of(new Transaction.Input(t1, 0)), List.of(), 0L);
      off.apply(new IngestBlock(new IndexPoint(100, hashOf(100)), 1, List.of(btx(spend, true))));
      assertTrue(
          off.getMatch(new OutputRef(t1, 0)).isEmpty(), "no bogus match for the uncreated ref");
      assertTrue(off.spentBy(t2).isEmpty(), "the orphan spend does not surface via spentBy");
      List<Match> streamedSpent = new ArrayList<>();
      off.forEachSpentBy(t2, streamedSpent::add);
      assertTrue(streamedSpent.isEmpty(), "the orphan spend does not stream via spentBy");
      assertEquals(0, off.allMatches().size(), "no matches at all");
    }
  }

  @Test
  void streamsMatchesByAssetKeyPrefix(@TempDir Path dir) throws IOException {
    byte[] policy = new byte[28];
    java.util.Arrays.fill(policy, (byte) 0x42);
    byte[] txId = filled((byte) 0x33);
    byte[] addr = new byte[29];
    addr[0] = 0x61;
    addr[1] = 0x01;
    Transaction.Output matchingA =
        assetOutput(
            addr, new AssetId(policy, bytes("pool-a")), new AssetId(policy, bytes("pool-aa")));
    Transaction.Output wrongSamePolicy = assetOutput(addr, new AssetId(policy, bytes("other")));
    Transaction.Output matchingB = assetOutput(addr, new AssetId(policy, bytes("pool-b")));
    Transaction.Output wrongAdjacentPrefix =
        assetOutput(addr, new AssetId(policy, bytes("poolish")));
    Transaction tx =
        new Transaction(
            txId,
            List.of(),
            List.of(matchingA, wrongSamePolicy, matchingB, wrongAdjacentPrefix),
            0L);
    byte[] spendTxId = filled((byte) 0x44);
    Transaction spend =
        new Transaction(spendTxId, List.of(new Transaction.Input(txId, 0)), List.of(), 0L);

    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      off.apply(new IngestBlock(new IndexPoint(100, hashOf(100)), 1, List.of(btx(tx, true))));
      off.apply(new IngestBlock(new IndexPoint(200, hashOf(200)), 2, List.of(btx(spend, true))));
      off.compact();

      List<Match> matches = new ArrayList<>();
      off.forEachMatchByAssetPrefix(assetKeyPrefix(policy, bytes("pool-")), matches::add);

      Set<OutputRef> refs = new HashSet<>();
      matches.forEach(match -> refs.add(match.ref()));
      assertEquals(Set.of(new OutputRef(txId, 0), new OutputRef(txId, 2)), refs);
      assertFalse(
          matches.stream()
              .filter(match -> match.ref().equals(new OutputRef(txId, 0)))
              .findFirst()
              .orElseThrow()
              .isUnspent(),
          "batched prefix stream merges spend-side records");
    }
  }

  @Test
  void streamsManyAssetPrefixMatchesWithSequentialJoin(@TempDir Path dir) throws IOException {
    byte[] policy = new byte[28];
    java.util.Arrays.fill(policy, (byte) 0x55);
    byte[] txId = filled((byte) 0x66);
    byte[] addr = new byte[29];
    addr[0] = 0x61;
    addr[1] = 0x02;
    int n = 1_025;
    List<Transaction.Output> outputs = new ArrayList<>(n + 1);
    for (int i = 0; i < n; i++) {
      outputs.add(assetOutput(addr, new AssetId(policy, bytes("pool-" + i))));
    }
    outputs.add(assetOutput(addr, new AssetId(policy, bytes("poolish"))));
    Transaction tx = new Transaction(txId, List.of(), outputs, 0L);

    try (OffHeapIndex off = new OffHeapIndex(dir, 32 * 1024, 10)) {
      off.apply(new IngestBlock(new IndexPoint(100, hashOf(100)), 1, List.of(btx(tx, true))));
      off.compact();

      List<Match> matches = new ArrayList<>();
      off.forEachMatchByAssetPrefix(assetKeyPrefix(policy, bytes("pool-")), matches::add);

      Set<OutputRef> refs = new HashSet<>();
      matches.forEach(match -> refs.add(match.ref()));
      assertEquals(n, refs.size(), "all prefixed outputs stream from the sequential join");
      assertFalse(refs.contains(new OutputRef(txId, n)), "adjacent non-prefix asset is excluded");
    }
  }

  @Test
  void streamsMatchesByRefsWithSequentialJoin(@TempDir Path dir) throws IOException {
    byte[] policy = new byte[28];
    java.util.Arrays.fill(policy, (byte) 0x56);
    byte[] txId = filled((byte) 0x67);
    byte[] addr = new byte[29];
    addr[0] = 0x61;
    addr[1] = 0x03;
    Transaction tx =
        new Transaction(
            txId,
            List.of(),
            List.of(
                assetOutput(addr, new AssetId(policy, bytes("a"))),
                assetOutput(addr, new AssetId(policy, bytes("b"))),
                assetOutput(addr, new AssetId(policy, bytes("c")))),
            0L);
    byte[] spendTxId = filled((byte) 0x68);
    Transaction spend =
        new Transaction(spendTxId, List.of(new Transaction.Input(txId, 1)), List.of(), 0L);

    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      off.apply(new IngestBlock(new IndexPoint(100, hashOf(100)), 1, List.of(btx(tx, true))));
      off.apply(new IngestBlock(new IndexPoint(200, hashOf(200)), 2, List.of(btx(spend, true))));
      off.compact();

      List<Match> matches = new ArrayList<>();
      off.forEachMatchByRefs(
          Set.of(
              new OutputRef(txId, 1),
              new OutputRef(txId, 2),
              new OutputRef(filled((byte) 0x69), 0)),
          matches::add);

      Set<OutputRef> refs = new HashSet<>();
      matches.forEach(match -> refs.add(match.ref()));
      assertEquals(Set.of(new OutputRef(txId, 1), new OutputRef(txId, 2)), refs);
      assertFalse(
          matches.stream()
              .filter(match -> match.ref().equals(new OutputRef(txId, 1)))
              .findFirst()
              .orElseThrow()
              .isUnspent(),
          "bulk ref stream merges spend-side records");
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
  void lsmFlushAndCompactionMatchTheOnHeapIndex(@TempDir Path dir) throws IOException {
    // ADR-0025 (replaces the #145 hash-table sizing test — the LSM backing has no probed table, so
    // that "don't scatter early keys" concern is structurally gone). A tiny flush budget spills
    // each
    // map to many on-disk runs (the real mainnet path), so this exercises read-across-runs AND
    // compaction through the differential oracle: every query must match the on-heap index, both
    // before compaction (memtable + many runs) and after (each map a single run).
    InMemoryIndex heap = new InMemoryIndex();
    try (OffHeapIndex off = new OffHeapIndex(dir, 32 * 1024, 10)) { // 32 KB budget ⇒ many runs
      int n = 2000;
      for (int i = 0; i < n; i++) {
        byte[] txId = new byte[32];
        txId[0] = (byte) i;
        txId[1] = (byte) (i >>> 8);
        txId[2] = (byte) (i >>> 16);
        byte[] addr = new byte[29];
        addr[0] = 0x61;
        addr[1] = (byte) (i % 50); // 50 addresses ⇒ byAddress is a real multimap spread over runs
        Transaction.Output out =
            new Transaction.Output(
                addr,
                new Transaction.Value(
                    1_000L + i, com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY));
        Transaction t = new Transaction(txId, List.of(), List.of(out), 0L);
        IngestBlock blk =
            new IngestBlock(new IndexPoint(1000L + i, txId), i, List.of(btx(t, true)));
        heap.apply(blk);
        off.apply(blk);
      }
      assertSameIndex(heap, off); // reads gather across the memtable + many runs
      off.compact();
      assertSameIndex(heap, off); // each map is now a single run
      assertEquals(n, off.allMatches().size());
    }
  }

  @Test
  void reopenExistingServesTheBuiltIndexWithoutRebuilding(@TempDir Path dir) throws IOException {
    // #157: build → compact → close, then openExisting() reopens (no fold, no rebuild) and every
    // query + the restored tip still match the on-heap oracle. This is the serve path for the
    // 488 GB mainnet index (built once, served without a ~4.5 h recompaction).
    InMemoryIndex heap = new InMemoryIndex();
    IndexPoint lastPoint = null;
    try (OffHeapIndex off = new OffHeapIndex(dir, 32 * 1024, 10)) {
      int n = 1500;
      for (int i = 0; i < n; i++) {
        byte[] txId = new byte[32];
        txId[0] = (byte) i;
        txId[1] = (byte) (i >>> 8);
        txId[2] = (byte) (i >>> 16);
        byte[] addr = new byte[29];
        addr[0] = 0x61;
        addr[1] = (byte) (i % 40);
        Transaction.Output out =
            new Transaction.Output(
                addr,
                new Transaction.Value(
                    1_000L + i, com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY));
        Transaction t = new Transaction(txId, List.of(), List.of(out), 0L);
        lastPoint = new IndexPoint(1000L + i, txId);
        IngestBlock blk = new IngestBlock(lastPoint, i, List.of(btx(t, true)));
        heap.apply(blk);
        off.apply(blk);
      }
      off.compact(); // collapses runs + persists the tip
    } // close — the build is now on disk only
    try (OffHeapIndex reopened = OffHeapIndex.openExisting(dir)) {
      assertEquals(lastPoint, reopened.tip().orElseThrow(), "tip restored from disk, not origin");
      assertSameIndex(heap, reopened); // every query matches without re-folding
      assertEquals(1500, reopened.allMatches().size());
    }
  }

  @Test
  void reopenQueriesAssetStoredUnderPinnedLegacyPolicyThenNameKey(@TempDir Path dir)
      throws IOException {
    byte[] legacyKey =
        HexFormat.of()
            .parseHex("0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a" + "4245414e");
    com.zw3rk.bean.kalxas.model.AssetId legacyAsset = IndexCodecs.assetIdFromKey(legacyKey);
    AssetId rawLegacyAsset = new AssetId(legacyAsset.policyId(), legacyAsset.assetName());
    assertArrayEquals(legacyKey, IndexCodecs.assetKey(legacyAsset));
    IngestBlock block =
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x55,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(
                                Fixtures.baseAddress(0x01, 0x02),
                                2_000_000L,
                                Fixtures.oneAsset(rawLegacyAsset, 7))),
                        Fixtures.oneAsset(rawLegacyAsset, 7)))));

    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      off.apply(block);
      off.compact();
    }

    try (OffHeapIndex reopened = OffHeapIndex.openExisting(dir)) {
      assertEquals(BigInteger.valueOf(7), reopened.assetSupply(legacyAsset));
      assertEquals(1, reopened.matchesByAsset(legacyAsset).size());
      assertEquals(
          legacyAsset,
          reopened
              .matchesByAsset(legacyAsset)
              .getFirst()
              .assets()
              .quantities()
              .keySet()
              .iterator()
              .next());
    }
  }

  @Test
  void forEachCip68ReferenceMatchSelectsSameWinnerAsMatchesByAsset(@TempDir Path dir)
      throws IOException {
    // The sort-merge CIP-68 join must select the identical winner as the random matchesByAsset →
    // Cip68 point path. Adversarial fixture: the reference NFT is held by TWO live UTxOs in one tx
    // —
    // output 0 (lower refKey) has an UNPARSEABLE inline datum, output 1 (higher refKey) a parseable
    // one. The point path skips output 0 (parse fails) and resolves output 1; the sort-merge must
    // too — which requires Level A to gather BOTH holders (forEachValueBySortedKeys would drop one)
    // and Level B's accept test to include parseability (first-unspent-INLINE alone would pick 0).
    byte[] policy = fill28(0xAB);
    byte[] inner = "Bean".getBytes(StandardCharsets.UTF_8);
    AssetId refNft = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, inner));
    com.zw3rk.bean.kalxas.model.AssetId indexedRefNft = KalxasFixtures.asset(refNft);
    Transaction tx =
        Fixtures.txMint(
            0x50,
            List.of(),
            List.of(
                refOutput(refNft, new byte[] {0x00}, 0x12), // out 0: garbage datum ⇒ unparseable
                refOutput(refNft, cip68Datum("Bean Real", "ipfs://Q"), 0x14)), // out 1: parseable
            Fixtures.oneAsset(refNft, 2));

    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      off.apply(new IngestBlock(new IndexPoint(100, hashOf(100)), 1, List.of(btx(tx, true))));
      off.compact();

      // Oracle: matchesByAsset (ascending refKey) → first Cip68.resolvedFrom that is present.
      Cip68.Resolved oracle =
          off.matchesByAsset(indexedRefNft).stream()
              .map(Cip68::resolvedFrom)
              .filter(java.util.Optional::isPresent)
              .map(java.util.Optional::get)
              .findFirst()
              .orElseThrow();
      assertEquals("Bean Real", oracle.metadata().name());
      assertEquals(1L, oracle.referenceIndex(), "output 1 (higher refKey, parseable) wins");

      // Sort-merge join must produce the identical winner + provenance.
      Map<com.zw3rk.bean.kalxas.model.AssetId, Cip68.Resolved> table = new HashMap<>();
      off.forEachCip68ReferenceMatch(
          List.of(indexedRefNft),
          m -> Cip68.resolvedFrom(m).isPresent(),
          (ref, match) -> table.put(ref, Cip68.resolvedFrom(match).orElseThrow()));
      assertEquals(1, table.size(), "one reference resolved");
      assertEquals("Bean Real", table.get(indexedRefNft).metadata().name());
      assertEquals(oracle.referenceIndex(), table.get(indexedRefNft).referenceIndex());
      assertArrayEquals(oracle.referenceTxId(), table.get(indexedRefNft).referenceTxId());
    }
  }

  @Test
  void forEachCip68ReferenceMatchSkipsSpentOnlyAndAbsentReferences(@TempDir Path dir)
      throws IOException {
    // A reference NFT whose only live UTxO has been SPENT resolves to nothing (the point path skips
    // spent matches), and an absent reference NFT is simply not found — both yield no table entry.
    byte[] policy = fill28(0xCD);
    AssetId spentRef =
        new AssetId(
            policy,
            Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, "Spent".getBytes(StandardCharsets.UTF_8)));
    AssetId absentRef =
        new AssetId(
            policy,
            Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, "Absent".getBytes(StandardCharsets.UTF_8)));
    com.zw3rk.bean.kalxas.model.AssetId indexedSpentRef = KalxasFixtures.asset(spentRef);
    com.zw3rk.bean.kalxas.model.AssetId indexedAbsentRef = KalxasFixtures.asset(absentRef);
    Transaction mint =
        Fixtures.txMint(
            0x60,
            List.of(),
            List.of(refOutput(spentRef, cip68Datum("Spent Name", "ipfs://Q"), 0x16)),
            Fixtures.oneAsset(spentRef, 1));
    Transaction spend =
        Fixtures.tx(0x61, List.of(new Transaction.Input(Fixtures.txId(0x60), 0)), List.of());

    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      off.apply(new IngestBlock(new IndexPoint(100, hashOf(100)), 1, List.of(btx(mint, true))));
      off.apply(new IngestBlock(new IndexPoint(200, hashOf(200)), 2, List.of(btx(spend, true))));
      off.compact();

      // Oracle: matchesByAsset(spentRef) is now spent ⇒ no resolvable metadata.
      assertTrue(
          off.matchesByAsset(indexedSpentRef).stream()
              .noneMatch(m -> Cip68.resolvedFrom(m).isPresent()),
          "the only holder is spent");

      Map<com.zw3rk.bean.kalxas.model.AssetId, Cip68.Resolved> table = new HashMap<>();
      off.forEachCip68ReferenceMatch(
          List.of(indexedAbsentRef, indexedSpentRef),
          // Deliberately unsorted — the method sorts internally.
          m -> Cip68.resolvedFrom(m).isPresent(),
          (ref, match) -> table.put(ref, Cip68.resolvedFrom(match).orElseThrow()));
      assertTrue(table.isEmpty(), "spent-only + absent references resolve to nothing");
    }
  }

  // -------------------------------------------------------------------- helpers

  private static byte[] fill28(int b) {
    byte[] x = new byte[28];
    java.util.Arrays.fill(x, (byte) b);
    return x;
  }

  private static Transaction.Output refOutput(AssetId refNft, byte[] datum, int addrFill) {
    return new Transaction.Output(
        Fixtures.baseAddress(addrFill, addrFill + 1),
        new Transaction.Value(2_000_000L, new MultiAsset(Map.of(refNft, BigInteger.ONE))),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, datum));
  }

  private static byte[] cip68Datum(String name, String image) {
    return new CborWriter()
        .writeTag(121)
        .writeArrayHeader(3)
        .writeMapHeader(2)
        .writeBytes("name".getBytes(StandardCharsets.UTF_8))
        .writeBytes(name.getBytes(StandardCharsets.UTF_8))
        .writeBytes("image".getBytes(StandardCharsets.UTF_8))
        .writeBytes(image.getBytes(StandardCharsets.UTF_8))
        .writeUInt(1)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static void apply(
      InMemoryIndex heap,
      OffHeapIndex off,
      long slot,
      long blockNo,
      Collection<? extends LedgerIndexingProjection.ProjectableTransaction> txs) {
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
      Credential payment = LedgerAddressAdapter.paymentCredentialOf(m.address());
      if (payment != null) {
        List<Match> streamedPaymentMatches = new ArrayList<>();
        off.forEachMatchByPaymentCredential(payment, streamedPaymentMatches::add);
        assertEquals(
            asSet(heap.matchesByPaymentCredential(payment)),
            asSet(off.matchesByPaymentCredential(payment)),
            "byPaymentCred");
        assertEquals(
            asSet(heap.matchesByPaymentCredential(payment)),
            asSet(streamedPaymentMatches),
            "streamed byPaymentCred");
      }
      for (var asset : m.assets().quantities().keySet()) {
        List<Match> streamedPolicyMatches = new ArrayList<>();
        off.forEachMatchByPolicy(asset.policyId(), streamedPolicyMatches::add);
        assertEquals(
            asSet(heap.matchesByAsset(asset)), asSet(off.matchesByAsset(asset)), "byAsset");
        assertEquals(
            asSet(heap.matchesByPolicy(asset.policyId())),
            asSet(off.matchesByPolicy(asset.policyId())),
            "byPolicy");
        assertEquals(
            asSet(heap.matchesByPolicy(asset.policyId())),
            asSet(streamedPolicyMatches),
            "streamed byPolicy");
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

  private static byte[] bytes(String s) {
    return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  private static byte[] assetKeyPrefix(byte[] policy, byte[] namePrefix) {
    byte[] prefix = new byte[policy.length + namePrefix.length];
    System.arraycopy(policy, 0, prefix, 0, policy.length);
    System.arraycopy(namePrefix, 0, prefix, policy.length, namePrefix.length);
    return prefix;
  }

  private static Transaction.Output assetOutput(byte[] address, AssetId... assets) {
    Map<AssetId, BigInteger> quantities = new java.util.LinkedHashMap<>();
    for (AssetId asset : assets) {
      quantities.put(asset, BigInteger.ONE);
    }
    return new Transaction.Output(
        address, new Transaction.Value(2_000_000L, new MultiAsset(quantities)));
  }

  private static byte[] hashOf(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    h[1] = (byte) (slot >>> 8);
    return h;
  }
}
