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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2s;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code CardanoTransactions} additive frontier: bootstrap from certified roots, per-block
 * append with chain checks, exact 15-block sub-tree roots and MKMap digests (re-derived here from
 * the documented rule, not from the class under test), persistence round-trips, and rollback.
 */
final class CardanoTransactionsFrontierTest {

  @TempDir Path dir;

  static final int MAGIC = 764_824_073;

  // ------------------------------------------------------------------ fixtures ---

  /** Deterministic 32-byte txid / block hash from one int. */
  static byte[] hashOf(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < 32; i++) {
      h[i] = (byte) (seed * 31 + i * 7 + 1);
    }
    return h;
  }

  /** Chain hashes: block n's hash is hashOf(1000 + n). */
  static byte[] blockHash(long blockNo) {
    return hashOf(1000 + (int) blockNo);
  }

  /**
   * Feed {@code count} blocks from {@code first} (chain-linked) with {@code txsPerBlock} txids
   * each (txid {@code hashOf(blockNo * 100 + i)}), then seal up to the last fed block.
   */
  static CardanoTransactionsFrontier.Sealed feedAndSeal(
      CardanoTransactionsFrontier frontier, long first, int count, int txsPerBlock)
      throws IOException {
    for (int i = 0; i < count; i++) {
      long blockNo = first + i;
      byte[] parent = blockNo == 0 ? new byte[0] : blockHash(blockNo - 1);
      List<byte[]> txids = new ArrayList<>();
      for (int t = 0; t < txsPerBlock; t++) {
        txids.add(hashOf((int) blockNo * 100 + t));
      }
      frontier.appendBlock(blockNo, parent, blockHash(blockNo), txids);
    }
    return frontier.sealUpTo(first + count - 1);
  }

  /** The txids {@link #feedAndSeal} assigns, as blockNo -> txids. */
  static Map<Long, List<byte[]>> fedTxids(long first, int count, int txsPerBlock) {
    Map<Long, List<byte[]>> out = new TreeMap<>();
    for (int i = 0; i < count; i++) {
      long blockNo = first + i;
      List<byte[]> txids = new ArrayList<>();
      for (int t = 0; t < txsPerBlock; t++) {
        txids.add(hashOf((int) blockNo * 100 + t));
      }
      out.put(blockNo, txids);
    }
    return out;
  }

  /**
   * The independent oracle: the MKMap root over the given windows, re-derived here from the
   * documented rule (sorted {@code (blockNo, hex)} UTF-8 leaves, {@link MithrilMmr} sub-trees,
   * {@code Blake2s("{start}-{end}" || subRoot)} master leaves, right-to-left bag) — sharing only
   * the {@link MithrilMmr}/{@link Blake2s} primitives with the class under test, never its
   * orchestration (windowing, sealing, master-key format).
   */
  static byte[] oracleRoot(Map<Long, List<byte[]>> txByBlock, long from, long toExclusive) {
    List<MithrilMmr.Peak> peaks = List.of();
    for (long s = from; s < toExclusive; s += TxRangeRootStore.BLOCK_RANGE_LENGTH) {
      long e = s + TxRangeRootStore.BLOCK_RANGE_LENGTH;
      record Keyed(long blockNo, String hex) {}
      List<Keyed> keyed = new ArrayList<>();
      HexFormat hex = HexFormat.of();
      for (long b = s; b < e; b++) {
        for (byte[] txid : txByBlock.getOrDefault(b, List.of())) {
          keyed.add(new Keyed(b, hex.formatHex(txid)));
        }
      }
      if (keyed.isEmpty()) {
        continue; // empty windows are not leaves, as upstream
      }
      keyed.sort(Comparator.comparingLong(Keyed::blockNo).thenComparing(Keyed::hex));
      List<byte[]> leaves = new ArrayList<>(keyed.size());
      for (Keyed k : keyed) {
        leaves.add(k.hex().getBytes(StandardCharsets.US_ASCII));
      }
      byte[] subRoot = MithrilMmr.computeRoot(leaves);
      byte[] key = (s + "-" + e).getBytes(StandardCharsets.US_ASCII);
      peaks = MithrilMmr.appendLeaves(peaks, List.of(Blake2s.hash256(key, subRoot)));
    }
    return MithrilMmr.bag(peaks);
  }

  static CardanoTransactionsFrontier freshAtZero(Path dir) throws IOException {
    return CardanoTransactionsFrontier.bootstrap(dir, MAGIC, 0, List.of());
  }

  // ------------------------------------------------------------------ bootstrap ---

  @Test
  void bootstrapAtZeroStartsEmpty() throws IOException {
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      assertEquals(0, f.baseBlock());
      assertTrue(f.basePeaks().isEmpty());
      assertEquals(0, f.settledEnd());
      assertTrue(CardanoTransactionsFrontier.exists(dir));
    }
  }

  @Test
  void bootstrapRejectsBadBases() {
    assertThrows(
        IllegalArgumentException.class,
        () -> CardanoTransactionsFrontier.bootstrap(dir, MAGIC, 7, List.of()),
        "base must be grid-aligned");
    assertThrows(
        IllegalArgumentException.class,
        () -> CardanoTransactionsFrontier.bootstrap(dir.resolve("a"), MAGIC, 0,
            List.of(new MithrilMmr.Peak(0, new byte[32]))),
        "base 0 takes no base peaks");
    assertThrows(
        IllegalArgumentException.class,
        () -> CardanoTransactionsFrontier.bootstrap(dir.resolve("b"), MAGIC, 30, List.of()),
        "a base above zero needs the certified peaks");
  }

  @Test
  void bootstrapRefusesToOverwrite() throws IOException {
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      assertEquals(0, f.settledEnd());
    }
    assertThrows(
        IOException.class,
        () -> CardanoTransactionsFrontier.bootstrap(dir, MAGIC, 0, List.of()),
        "an existing frontier is never overwritten — delete it explicitly");
  }

  @Test
  void openMissingDirFailsClosed() {
    assertFalse(CardanoTransactionsFrontier.exists(dir.resolve("nope")));
    assertThrows(
        IOException.class, () -> CardanoTransactionsFrontier.open(dir.resolve("nope"), MAGIC));
  }

  // ------------------------------------------------------------------ sealing ---

  @Test
  void sealCommitsCompleteWindowsAndStopsAtTheUnfedOne() throws IOException {
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      // 20 blocks: window [0,15) seals, [15,30) waits for its last 10 blocks.
      var sealed = feedAndSeal(f, 0, 20, 2);
      assertEquals(new CardanoTransactionsFrontier.Sealed(1, 0), sealed);
      assertEquals(15, f.settledEnd());

      // feedAndSeal seals up to the last fed block, so [15,30) commits inside this call.
      sealed = feedAndSeal(f, 20, 10, 2);
      assertEquals(new CardanoTransactionsFrontier.Sealed(1, 0), sealed);
      assertEquals(30, f.settledEnd());

      assertEquals(new CardanoTransactionsFrontier.Sealed(0, 0), f.sealUpTo(10_000),
          "nothing new fed: sealing past the buffer is a no-op, not an error");
    }
  }

  @Test
  void emptyWindowsAdvanceWithoutLeaves() throws IOException {
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      var sealed = feedAndSeal(f, 0, 15, 0);
      assertEquals(new CardanoTransactionsFrontier.Sealed(0, 1), sealed);
      assertEquals(15, f.settledEnd());
      assertEquals(List.of(), f.peaks(), "an empty window contributes no MMR leaf");
      assertThrows(IllegalStateException.class, f::settledRoot, "no leaves, no root");
    }
  }

  @Test
  void singleTxWindowKeepsTheRaw64ByteRoot() throws IOException {
    // One transaction in the whole window: the MKTree has no merge step, so the sub-root is the
    // raw 64-byte leaf (v2 RAW_SINGLE_LEAF_SIZE) — and the master leaf hashes those exact bytes.
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      List<byte[]> one = List.of(hashOf(4242));
      f.appendBlock(0, new byte[0], blockHash(0), one); // block 0: the single transaction
      feedAndSeal(f, 1, 14, 0); // blocks 1..14: empty
      f.sealUpTo(14);

      byte[] leaf = HexFormat.of().formatHex(one.get(0)).getBytes(StandardCharsets.US_ASCII);
      assertEquals(64, leaf.length);
      assertArrayEquals(
          leaf, MithrilMmr.computeRoot(List.of(leaf)), "a single leaf is its own MKTree root");
      byte[] master =
          Blake2s.hash256("0-15".getBytes(StandardCharsets.US_ASCII), leaf);
      assertArrayEquals(
          MithrilMmr.bag(MithrilMmr.appendLeaves(List.of(), List.of(master))),
          f.settledRoot());
      assertEquals(15, f.settledEnd());
    }
  }

  // ------------------------------------------------------------------ exact digests ---

  @Test
  void settledRootMatchesTheIndependentOracle() throws IOException {
    Map<Long, List<byte[]>> txByBlock = fedTxids(0, 45, 3);
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      for (var e : txByBlock.entrySet()) {
        long b = e.getKey();
        f.appendBlock(b, b == 0 ? new byte[0] : blockHash(b - 1), blockHash(b), e.getValue());
      }
      var sealed = f.sealUpTo(44);
      assertEquals(new CardanoTransactionsFrontier.Sealed(3, 0), sealed);
      assertArrayEquals(oracleRoot(txByBlock, 0, 45), f.settledRoot());
      assertArrayEquals(oracleRoot(txByBlock, 0, 45), f.rootWithTail(List.of()));
    }
  }

  @Test
  void subtreeRootsMatchVolatileTxTailLeafOrder() throws IOException {
    // The same blocks through VolatileTxTail.leavesFor (the production tail path) must give the
    // same sub-tree root the frontier sealed — one leaf order everywhere.
    List<BlockSource> window = new ArrayList<>();
    for (long b = 0; b < 15; b++) {
      List<byte[]> txids = List.of(hashOf((int) b * 100 + 1), hashOf((int) b * 100 + 0));
      window.add(new BlockSource(b, b, blockHash(b),
          b == 0 ? new byte[0] : blockHash(b - 1), txids, new byte[] {1}));
    }
    byte[] tailSubRoot = MithrilMmr.computeRoot(VolatileTxTail.leavesFor(window));
    byte[] master =
        Blake2s.hash256("0-15".getBytes(StandardCharsets.US_ASCII), tailSubRoot);
    byte[] expected = MithrilMmr.bag(MithrilMmr.appendLeaves(List.of(), List.of(master)));

    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      for (BlockSource b : window) {
        f.appendBlock(b.blockNo(), b.prevHash(), b.hash(), b.txHashes());
      }
      f.sealUpTo(14);
      assertArrayEquals(expected, f.settledRoot());
    }
  }

  @Test
  void certifiedBaseChainsOffGenesisPeaksExactly() throws IOException {
    // The additive trust model: fold windows [0,15),[15,30) into certified peaks, bootstrap at
    // B0=30, append [30,45) from own blocks — the root equals the full from-genesis fold.
    Map<Long, List<byte[]>> first = fedTxids(0, 30, 2);
    List<MithrilMmr.Peak> basePeaks = List.of();
    for (long s = 0; s < 30; s += 15) {
      byte[] sub = MithrilMmr.computeRoot(oracleLeaves(first, s, s + 15));
      basePeaks =
          MithrilMmr.appendLeaves(
              basePeaks,
              List.of(Blake2s.hash256((s + "-" + (s + 15)).getBytes(StandardCharsets.US_ASCII),
                  sub)));
    }
    Path add = dir.resolve("additive");
    Map<Long, List<byte[]>> rest = fedTxids(30, 15, 2);
    try (CardanoTransactionsFrontier f =
        CardanoTransactionsFrontier.bootstrap(add, MAGIC, 30, basePeaks)) {
      assertEquals(30, f.baseBlock());
      assertEquals(30, f.settledEnd());
      for (var e : rest.entrySet()) {
        long b = e.getKey();
        f.appendBlock(b, blockHash(b - 1), blockHash(b), e.getValue());
      }
      f.sealUpTo(44);
      Map<Long, List<byte[]>> all = new TreeMap<>(first);
      all.putAll(rest);
      assertArrayEquals(oracleRoot(all, 0, 45), f.settledRoot());
    }
    // ... and the base survives a restart.
    try (CardanoTransactionsFrontier f = CardanoTransactionsFrontier.open(add, MAGIC)) {
      assertEquals(30, f.baseBlock());
      assertEquals(basePeaks, f.basePeaks());
      assertEquals(45, f.settledEnd());
      Map<Long, List<byte[]>> all = new TreeMap<>(first);
      all.putAll(rest);
      assertArrayEquals(oracleRoot(all, 0, 45), f.settledRoot());
    }
  }

  /** Oracle leaves for one window (sorted UTF-8 hex), shared with the base-peak fold above. */
  static List<byte[]> oracleLeaves(Map<Long, List<byte[]>> txByBlock, long s, long e) {
    record Keyed(long blockNo, String hex) {}
    List<Keyed> keyed = new ArrayList<>();
    HexFormat hex = HexFormat.of();
    for (long b = s; b < e; b++) {
      for (byte[] txid : txByBlock.getOrDefault(b, List.of())) {
        keyed.add(new Keyed(b, hex.formatHex(txid)));
      }
    }
    keyed.sort(Comparator.comparingLong(Keyed::blockNo).thenComparing(Keyed::hex));
    List<byte[]> leaves = new ArrayList<>(keyed.size());
    for (Keyed k : keyed) {
      leaves.add(k.hex().getBytes(StandardCharsets.US_ASCII));
    }
    return leaves;
  }

  @Test
  void frontierAgreesWithTheFromGenesisStoreWindowForWindow() throws IOException {
    // The frontier IS a TxRangeRootStore: the same window appends on a file store must give the
    // same peaks, rebuilds and tails — this is what CtxMessageBuilder relies on in both modes.
    Map<Long, List<byte[]>> txByBlock = fedTxids(0, 45, 2);
    List<TxRangeRootStore.RangeRoot> roots = new ArrayList<>();
    for (long s = 0; s < 45; s += 15) {
      roots.add(
          new TxRangeRootStore.RangeRoot(
              s, MithrilMmr.computeRoot(oracleLeaves(txByBlock, s, s + 15))));
    }
    Path genDir = dir.resolve("genesis");
    Path froDir = dir.resolve("frontier");
    Files.createDirectories(genDir);
    try (TxRangeRootStoreFile genesis = TxRangeRootStoreFile.open(genDir, MAGIC);
        CardanoTransactionsFrontier f = freshAtZero(froDir)) {
      for (TxRangeRootStore.RangeRoot r : roots) {
        genesis.append(r.start(), r.root());
        f.append(r.start(), r.root());
      }
      assertEquals(genesis.settledEnd(), f.settledEnd());
      assertEquals(genesis.peaks(), f.peaks());
      assertArrayEquals(
          genesis.rootWithTail(List.of()), f.rootWithTail(List.of()), "same settled root");
      assertEquals(
          genesis.rebuildPeaksAt(30), f.rebuildPeaksAt(30), "same past-beacon replay");
      TxRangeRootStore.RangeRoot tailRoot =
          new TxRangeRootStore.RangeRoot(
              45, MithrilMmr.computeRoot(oracleLeaves(txByBlock, 45 - 15, 45)));
      List<TxRangeRootStore.RangeRoot> tail = List.of(tailRoot);
      assertArrayEquals(
          genesis.rootWithTail(tail), f.rootWithTail(tail), "same volatile-tail extension");
    }
    // ... and the file store's own appendEmpty path matches the frontier's too.
    try (TxRangeRootStoreFile genesis = TxRangeRootStoreFile.open(genDir, MAGIC);
        CardanoTransactionsFrontier f = CardanoTransactionsFrontier.open(froDir, MAGIC)) {
      genesis.appendEmpty(45);
      f.appendEmpty(45);
      assertEquals(genesis.settledEnd(), f.settledEnd());
      assertEquals(genesis.peaks(), f.peaks());
    }
  }

  // ------------------------------------------------------------------ persistence ---

  @Test
  void persistenceRoundTrip() throws IOException {
    Map<Long, List<byte[]>> txByBlock = fedTxids(0, 30, 2);
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      for (var e : txByBlock.entrySet()) {
        long b = e.getKey();
        f.appendBlock(b, b == 0 ? new byte[0] : blockHash(b - 1), blockHash(b), e.getValue());
      }
      f.sealUpTo(29);
    }
    byte[] expected = oracleRoot(txByBlock, 0, 30);
    try (CardanoTransactionsFrontier f = CardanoTransactionsFrontier.open(dir, MAGIC)) {
      assertEquals(30, f.settledEnd());
      assertArrayEquals(expected, f.settledRoot());
      // The store keeps working after a restart.
      Map<Long, List<byte[]>> more = fedTxids(30, 15, 1);
      for (var e : more.entrySet()) {
        long b = e.getKey();
        f.appendBlock(b, blockHash(b - 1), blockHash(b), e.getValue());
      }
      f.sealUpTo(44);
      Map<Long, List<byte[]>> all = new TreeMap<>(txByBlock);
      all.putAll(more);
      assertArrayEquals(oracleRoot(all, 0, 45), f.settledRoot());
    }
  }

  @Test
  void bootstrapFromRootsWithACertifiedEmptyGap() throws IOException {
    Map<Long, List<byte[]>> txByBlock = fedTxids(0, 15, 2);
    // Windows [0,15) and [30,45) non-empty; [15,30) certified-empty (no record, as upstream).
    List<TxRangeRootStore.RangeRoot> roots = List.of(
        new TxRangeRootStore.RangeRoot(0, MithrilMmr.computeRoot(oracleLeaves(txByBlock, 0, 15))),
        new TxRangeRootStore.RangeRoot(30, MithrilMmr.computeRoot(oracleLeaves(txByBlock, 0, 15))));
    Path from = dir.resolve("from-roots");
    try (CardanoTransactionsFrontier f =
        CardanoTransactionsFrontier.bootstrapFromRoots(from, MAGIC, roots)) {
      assertEquals(0, f.baseBlock());
      assertEquals(45, f.settledEnd());
      // The gap contributes no leaf: the root covers [0,15) and [30,45) only.
      byte[] sub = MithrilMmr.computeRoot(oracleLeaves(txByBlock, 0, 15));
      List<MithrilMmr.Peak> peaks =
          MithrilMmr.appendLeaves(
              List.of(), List.of(Blake2s.hash256("0-15".getBytes(StandardCharsets.US_ASCII), sub)));
      peaks =
          MithrilMmr.appendLeaves(
              peaks, List.of(Blake2s.hash256("30-45".getBytes(StandardCharsets.US_ASCII), sub)));
      assertArrayEquals(MithrilMmr.bag(peaks), f.settledRoot());
    }
    try (CardanoTransactionsFrontier f = CardanoTransactionsFrontier.open(from, MAGIC)) {
      assertEquals(45, f.settledEnd());
    }
  }

  @Test
  void corruptCheckpointIsRefused() throws IOException {
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      feedAndSeal(f, 0, 15, 1);
    }
    Path ckpt =
        Files.list(dir).filter(p -> p.getFileName().toString().endsWith(".ckpt")).findFirst()
            .orElseThrow();
    byte[] bytes = Files.readAllBytes(ckpt);
    bytes[bytes.length - 5] ^= 0xFF; // break the CRC / peaks
    Files.write(ckpt, bytes);
    assertThrows(IOException.class, () -> CardanoTransactionsFrontier.open(dir, MAGIC));
  }

  @Test
  void wrongNetworkMagicIsRefused() throws IOException {
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      feedAndSeal(f, 0, 15, 1);
    }
    assertThrows(IOException.class, () -> CardanoTransactionsFrontier.open(dir, 1));
  }

  // ------------------------------------------------------------------ rollback ---

  @Test
  void truncateToRollsBackCommittedWindowsAndKeepsSealing() throws IOException {
    Map<Long, List<byte[]>> txByBlock = fedTxids(0, 45, 2);
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      for (var e : txByBlock.entrySet()) {
        long b = e.getKey();
        f.appendBlock(b, b == 0 ? new byte[0] : blockHash(b - 1), blockHash(b), e.getValue());
      }
      f.sealUpTo(44);
      assertEquals(45, f.settledEnd());

      f.truncateTo(15);
      assertEquals(15, f.settledEnd());
      assertArrayEquals(oracleRoot(txByBlock, 0, 15), f.settledRoot());

      // Re-feed the rolled-back span: the root comes back byte-identical.
      for (long b = 15; b < 45; b++) {
        f.appendBlock(b, blockHash(b - 1), blockHash(b), txByBlock.get(b));
      }
      f.sealUpTo(44);
      assertEquals(45, f.settledEnd());
      assertArrayEquals(oracleRoot(txByBlock, 0, 45), f.settledRoot());
    }
  }

  @Test
  void truncateToIsGridBoundedAndNeverCrossesTheBase() throws IOException {
    Map<Long, List<byte[]>> txByBlock = fedTxids(0, 30, 1);
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      for (var e : txByBlock.entrySet()) {
        long b = e.getKey();
        f.appendBlock(b, b == 0 ? new byte[0] : blockHash(b - 1), blockHash(b), e.getValue());
      }
      f.sealUpTo(29);
      assertThrows(IllegalArgumentException.class, () -> f.truncateTo(7), "not grid-aligned");
      f.truncateTo(30); // buffer-only: settledEnd untouched
      assertEquals(30, f.settledEnd());
      f.truncateTo(0);
      assertEquals(0, f.settledEnd());
      assertThrows(IllegalStateException.class, f::settledRoot, "no leaves left");
    }
    // A frontier based at 30 cannot roll back to 15.
    List<MithrilMmr.Peak> base =
        MithrilMmr.appendLeaves(
            List.of(), List.of(Blake2s.hash256("0-15".getBytes(StandardCharsets.US_ASCII),
                MithrilMmr.computeRoot(oracleLeaves(txByBlock, 0, 15)))));
    Path add = dir.resolve("additive");
    try (CardanoTransactionsFrontier f =
        CardanoTransactionsFrontier.bootstrap(add, MAGIC, 15, base)) {
      assertThrows(IllegalArgumentException.class, () -> f.truncateTo(0),
          "the certified trust anchor cannot be rolled back");
    }
  }

  @Test
  void reorgInsideTheBufferTruncatesToTheFork() throws IOException {
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      feedAndSeal(f, 0, 10, 2); // blocks 0..9 buffered, nothing sealed yet
      // A competing block 5 (parent = block 4's hash, different content): the buffer rewinds.
      byte[] forkHash = hashOf(9005);
      f.appendBlock(5, blockHash(4), forkHash, List.of(hashOf(500)));
      // The fork continues with its own parent links; sealing works over the forked window.
      byte[] prev = forkHash;
      for (long b = 6; b < 15; b++) {
        f.appendBlock(b, prev, blockHash(b), List.of());
        prev = blockHash(b);
      }
      var sealed = f.sealUpTo(14);
      assertEquals(new CardanoTransactionsFrontier.Sealed(1, 0), sealed);
      assertEquals(15, f.settledEnd());
    }
  }

  @Test
  void unknownParentOutsideTheBufferIsRefused() throws IOException {
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      feedAndSeal(f, 0, 5, 1);
      assertThrows(
          IllegalArgumentException.class,
          () -> f.appendBlock(5, hashOf(12345), blockHash(5), List.of(hashOf(1))),
          "a parent that is neither the tip nor buffered is a deeper reorg — truncateTo first");
    }
  }

  @Test
  void holeInASealedWindowFailsClosed() throws IOException {
    // A fresh bootstrap trusts the first block's continuity once (the tip hash is unknown): feed
    // blocks 30..44 while settledEnd is still 0, and the [0,15) seal must refuse — a skipped
    // window can never seal into a partial tree.
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      for (long b = 30; b < 45; b++) {
        f.appendBlock(b, blockHash(b - 1), blockHash(b), List.of(hashOf((int) b)));
      }
      assertThrows(IllegalStateException.class, () -> f.sealUpTo(44));
      assertEquals(0, f.settledEnd(), "nothing was committed by the refused seal");
    }
  }

  @Test
  void skippedWindowNeverEntersTheBuffer() throws IOException {
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      for (long b = 0; b < 14; b++) {
        f.appendBlock(b, b == 0 ? new byte[0] : blockHash(b - 1), blockHash(b),
            List.of(hashOf((int) b)));
      }
      // Skip block 14: the chain check refuses the jump at ingest, before any seal is attempted.
      assertThrows(
          IllegalArgumentException.class,
          () -> f.appendBlock(15, blockHash(14), blockHash(15), List.of(hashOf(15))));
      assertEquals(0, f.settledEnd());
    }
  }

  @Test
  void rebuildPeaksAtReplaysPrefixes() throws IOException {
    Map<Long, List<byte[]>> txByBlock = fedTxids(0, 45, 2);
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      for (var e : txByBlock.entrySet()) {
        long b = e.getKey();
        f.appendBlock(b, b == 0 ? new byte[0] : blockHash(b - 1), blockHash(b), e.getValue());
      }
      f.sealUpTo(44);
      assertArrayEquals(
          oracleRoot(txByBlock, 0, 30),
          TxRangeRootStoreFile.bag(f.rebuildPeaksAt(30)),
          "a past beacon replays from the retained prefix, like the genesis store");
      assertArrayEquals(
          oracleRoot(txByBlock, 0, 45),
          TxRangeRootStoreFile.bag(f.rebuildPeaksAt(45)),
          "rebuilding at the frontier replays everything");
    }
  }

  @Test
  void rebuildPeaksAtRefusesBelowTheBase() throws IOException {
    Map<Long, List<byte[]>> txByBlock = fedTxids(0, 15, 2);
    byte[] sub = MithrilMmr.computeRoot(oracleLeaves(txByBlock, 0, 15));
    List<MithrilMmr.Peak> base =
        MithrilMmr.appendLeaves(
            List.of(),
            List.of(Blake2s.hash256("0-15".getBytes(StandardCharsets.US_ASCII), sub)));
    Path add = dir.resolve("additive");
    try (CardanoTransactionsFrontier f =
        CardanoTransactionsFrontier.bootstrap(add, MAGIC, 15, base)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> f.rebuildPeaksAt(0),
          "nothing is retained below the certified base");
      assertEquals(
          f.basePeaks().stream()
              .map(p -> new TxRangeRootStore.Peak(p.height(), p.node()))
              .toList(),
          f.rebuildPeaksAt(15),
          "rebuilding exactly at the base replays the certified peaks");
    }
  }

  // ------------------------------------------------------------------ guards ---

  @Test
  void failClosedGuards() throws IOException {
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      assertThrows(IllegalArgumentException.class, () -> f.append(7, new byte[32]));
      assertThrows(IllegalArgumentException.class, () -> f.appendEmpty(7));
      assertThrows(
          IllegalArgumentException.class,
          () -> f.appendBlock(-1, new byte[0], blockHash(0), List.of()));
      assertThrows(
          IllegalArgumentException.class,
          () -> f.appendBlock(0, new byte[0], blockHash(0), List.of(new byte[31])),
          "txids must be canonical 32-byte hashes");
      assertThrows(
          IllegalArgumentException.class,
          () -> f.appendBlock(0, new byte[0], blockHash(0), null),
          "null txids are refused");
      assertThrows(IllegalArgumentException.class, () -> f.rootWithTail(null));
      f.appendBlock(0, new byte[0], blockHash(0), List.of(hashOf(1)));
      assertThrows(
          IllegalStateException.class,
          () -> f.append(0, new byte[32]),
          "one feed path per boot: drain the buffer first");
      assertThrows(
          IllegalArgumentException.class,
          () -> f.appendBlock(-2, new byte[0], blockHash(0), List.of()),
          "a block below settledEnd is already committed — truncateTo to revisit it");
      for (long b = 1; b < 15; b++) {
        f.appendBlock(b, blockHash(b - 1), blockHash(b), List.of(hashOf((int) b)));
      }
      f.sealUpTo(14);
      assertEquals(15, f.settledEnd());
      assertThrows(
          IllegalArgumentException.class,
          () -> f.rootWithTail(List.of(new TxRangeRootStore.RangeRoot(0, new byte[32]))),
          "a tail below settledEnd double-counts — refused");
      f.close();
      assertThrows(IllegalStateException.class, f::settledEnd, "closed stays closed");
    }
  }

  @Test
  void windowFeedCommitsThroughTheStoreInterface() throws IOException {
    // The SettledRangeAppender path: append/appendEmpty drive the frontier like a file store.
    Map<Long, List<byte[]>> txByBlock = fedTxids(0, 30, 1);
    try (CardanoTransactionsFrontier f = freshAtZero(dir)) {
      f.append(0, MithrilMmr.computeRoot(oracleLeaves(txByBlock, 0, 15)));
      f.appendEmpty(15);
      assertEquals(30, f.settledEnd());
      assertArrayEquals(oracleRoot(txByBlock, 0, 15), f.settledRoot());
    }
  }
}
