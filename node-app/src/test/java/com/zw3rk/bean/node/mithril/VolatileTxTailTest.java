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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link VolatileTxTail} — the CardanoTransactions tail reader (plan §5 MW3, REVIEW M4/L3). Covers
 * the <b>is_valid=false regression</b> gate (REVIEW L3: pallas enumerates every transaction body
 * regardless of phase-2 validity, so this class must too), the exact leaf ordering (lexicographic
 * by hex tx hash within a block — <b>not</b> in-block position, draft §3.2), and the
 * fork-consistent backward walk (M4) over a real {@link ChainDb}.
 */
final class VolatileTxTailTest {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  private static byte[] minimalTxBody(int marker) {
    // {0: inputs=[], 1: outputs=[], 2: fee}. A syntactically valid-enough Conway tx-body map; the
    // marker only needs to make distinct calls produce distinct bodyBytes (hence distinct txIds).
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(marker)
        .toByteArray();
  }

  private static byte[] emptyWitnessSet() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /** A Conway block carrying {@code txBodies}, with {@code invalidIdx} marked phase-2-invalid. */
  private static byte[] conwayBlockRaw(
      long blockNo,
      long slot,
      byte[] prevHash,
      int vrfByte,
      List<byte[]> txBodies,
      Set<Integer> invalidIdx) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0))
            .writeArrayHeader(txBodies.size());
    for (byte[] b : txBodies) {
      w.writeEncoded(b);
    }
    w.writeArrayHeader(txBodies.size());
    for (int i = 0; i < txBodies.size(); i++) {
      w.writeEncoded(emptyWitnessSet());
    }
    w.writeMapHeader(0); // auxiliary data
    w.writeArrayHeader(invalidIdx.size());
    for (int i : invalidIdx) {
      w.writeUInt(i);
    }
    return w.toByteArray();
  }

  private static ChainDb.Block toChainDbBlock(byte[] rawBlock) {
    BlockHeader header = BlockView.decode(rawBlock).header();
    byte[] storedHeader =
        SyntheticConwayChain.ns8Header(
            header.blockNo(),
            header.slot(),
            header.prevHash(),
            (int) header.vrfOutput()[0],
            ISSUER,
            header.opcertCounter());
    return new ChainDb.Block(
        header.blockNo(),
        header.slot(),
        header.headerHash(),
        header.prevHash(),
        storedHeader,
        rawBlock);
  }

  private static ImmutableDb.StoredBlock asStoredBlock(byte[] rawBlock) {
    ChainDb.Block b = toChainDbBlock(rawBlock);
    return new ImmutableDb.StoredBlock(b.blockNo(), b.slotNo(), b.hash(), b.header(), b.body());
  }

  // ---- decodeBlockSource / is_valid=false regression (REVIEW L3) --------------------------

  @Test
  void decodeBlockSourceIncludesPhase2InvalidTransactionHashes() {
    byte[] validBody = minimalTxBody(1);
    byte[] invalidBody = minimalTxBody(2);
    byte[] raw =
        conwayBlockRaw(
            5,
            500,
            SyntheticConwayChain.filled(32, 0x01),
            7,
            List.of(validBody, invalidBody),
            Set.of(1));

    BlockSource decoded = VolatileTxTail.decodeBlockSource(asStoredBlock(raw));

    byte[] validTxId = ConwayTx.txId(validBody);
    byte[] invalidTxId = ConwayTx.txId(invalidBody);
    assertEquals(2, decoded.txHashes().size());
    assertTrue(containsHash(decoded.txHashes(), validTxId), "the valid tx's hash must be present");
    assertTrue(
        containsHash(decoded.txHashes(), invalidTxId),
        "REVIEW L3: an is_valid=false tx's hash must still be present — Mithril signs over every "
            + "transaction body regardless of phase-2 outcome");
  }

  @Test
  void decodeBlockSourceCarriesBlockNoSlotAndPrevHash() {
    byte[] prevHash = SyntheticConwayChain.filled(32, 0x09);
    byte[] raw = conwayBlockRaw(42, 9999, prevHash, 3, List.of(), Set.of());
    BlockSource decoded = VolatileTxTail.decodeBlockSource(asStoredBlock(raw));
    assertEquals(42, decoded.blockNo());
    assertEquals(9999, decoded.slot());
    assertArrayEquals(prevHash, decoded.prevHash());
    assertTrue(decoded.txHashes().isEmpty());
  }

  private static boolean containsHash(List<byte[]> hashes, byte[] target) {
    for (byte[] h : hashes) {
      if (java.util.Arrays.equals(h, target)) {
        return true;
      }
    }
    return false;
  }

  // ---- leavesFor ordering (draft §3.2: block_number, then tx_hash LEXICOGRAPHICALLY) -------

  @Test
  void leavesForOrdersByBlockNumberThenHexStringNotInsertionOrder() {
    // Two tx hashes in the SAME block, inserted in an order whose hex strings sort the opposite
    // way.
    byte[] hiHex = HexFormat.of().parseHex("ff".repeat(32)); // hex "ff...ff" — sorts LAST
    byte[] loHex = HexFormat.of().parseHex("00".repeat(32)); // hex "00...00" — sorts FIRST
    BlockSource block =
        new BlockSource(
            10,
            100,
            SyntheticConwayChain.filled(32, 1),
            SyntheticConwayChain.filled(32, 2),
            List.of(hiHex, loHex), // inserted hi-then-lo
            new byte[] {1});

    List<byte[]> leaves = VolatileTxTail.leavesFor(List.of(block));

    assertEquals(2, leaves.size());
    assertArrayEquals(
        "00".repeat(32).getBytes(java.nio.charset.StandardCharsets.US_ASCII), leaves.get(0));
    assertArrayEquals(
        "ff".repeat(32).getBytes(java.nio.charset.StandardCharsets.US_ASCII), leaves.get(1));
  }

  @Test
  void leavesForOrdersAcrossBlocksByBlockNumberFirst() {
    byte[] loBlockHiHash = HexFormat.of().parseHex("ff".repeat(32));
    byte[] hiBlockLoHash = HexFormat.of().parseHex("00".repeat(32));
    BlockSource block1 =
        new BlockSource(
            1,
            10,
            SyntheticConwayChain.filled(32, 1),
            new byte[0],
            List.of(loBlockHiHash),
            new byte[] {1});
    BlockSource block2 =
        new BlockSource(
            2,
            20,
            SyntheticConwayChain.filled(32, 2),
            SyntheticConwayChain.filled(32, 1),
            List.of(hiBlockLoHash),
            new byte[] {2});

    // block1's hash sorts lexicographically AFTER block2's, but block1's number is lower — the
    // block-number key must dominate.
    List<byte[]> leaves = VolatileTxTail.leavesFor(List.of(block2, block1));
    assertArrayEquals(
        "ff".repeat(32).getBytes(java.nio.charset.StandardCharsets.US_ASCII), leaves.get(0));
    assertArrayEquals(
        "00".repeat(32).getBytes(java.nio.charset.StandardCharsets.US_ASCII), leaves.get(1));
  }

  // ---- tail(): fork-consistent walk over a real ChainDb ------------------------------------

  private ChainDb newChainDb(@TempDir java.nio.file.Path dir) throws IOException {
    ImmutableDb immutableDb = new ImmutableDb(dir.resolve("immutable"));
    return new ChainDb(immutableDb, 2000); // large k: this test's whole chain stays volatile
  }

  /** The fixture chain's per-block tx bodies and the resulting block hashes, in block order. */
  private record BuiltChain(List<byte[]> txBodiesByBlock, List<byte[]> hashesByBlock) {}

  /** Append a {@code blockCount}-block chain (0..N-1), block i carrying one tx encoding i. */
  private BuiltChain appendChain(ChainDb chainDb, int blockCount) {
    List<byte[]> txBodiesByBlock = new ArrayList<>();
    List<byte[]> hashesByBlock = new ArrayList<>();
    byte[] prevHash = new byte[0];
    for (int i = 0; i < blockCount; i++) {
      byte[] txBody = minimalTxBody(1000 + i);
      txBodiesByBlock.add(txBody);
      byte[] raw = conwayBlockRaw(i, 100L + i, prevHash, i + 1, List.of(txBody), Set.of());
      ChainDb.Block block = toChainDbBlock(raw);
      assertTrue(chainDb.addBlock(block), "block " + i + " must be accepted");
      prevHash = block.hash();
      hashesByBlock.add(prevHash);
    }
    return new BuiltChain(txBodiesByBlock, hashesByBlock);
  }

  private static byte[] expectedRangeRoot(long start, List<byte[]> txBodiesByBlock) {
    record Keyed(long blockNo, String hex) {}
    List<Keyed> keyed = new ArrayList<>();
    HexFormat hex = HexFormat.of();
    for (long b = start; b < start + TxRangeRootStore.BLOCK_RANGE_LENGTH; b++) {
      byte[] txId = ConwayTx.txId(txBodiesByBlock.get((int) b));
      keyed.add(new Keyed(b, hex.formatHex(txId)));
    }
    keyed.sort(Comparator.comparingLong(Keyed::blockNo).thenComparing(Keyed::hex));
    List<byte[]> leaves = new ArrayList<>();
    for (Keyed k : keyed) {
      leaves.add(k.hex().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }
    return MithrilMmr.computeRoot(leaves);
  }

  @Test
  void tailProducesTheExpectedRangeRootsForTwoFullRanges(@TempDir java.nio.file.Path dir)
      throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      List<byte[]> txBodies = appendChain(chainDb, 32).txBodiesByBlock();

      List<TxRangeRootStore.RangeRoot> tail = VolatileTxTail.tail(chainDb, 0, 29);

      assertEquals(2, tail.size());
      assertEquals(0L, tail.get(0).start());
      assertArrayEquals(expectedRangeRoot(0, txBodies), tail.get(0).root());
      assertEquals(15L, tail.get(1).start());
      assertArrayEquals(expectedRangeRoot(15, txBodies), tail.get(1).root());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void tailSkipsRangesAlreadyCoveredBySettledEnd(@TempDir java.nio.file.Path dir)
      throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      List<byte[]> txBodies = appendChain(chainDb, 32).txBodiesByBlock();
      List<TxRangeRootStore.RangeRoot> tail = VolatileTxTail.tail(chainDb, 15, 29);
      assertEquals(1, tail.size());
      assertEquals(15L, tail.get(0).start());
      assertArrayEquals(expectedRangeRoot(15, txBodies), tail.get(0).root());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void tailReturnsEmptyWhenAlreadyFullyCoveredByTheStore(@TempDir java.nio.file.Path dir)
      throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      appendChain(chainDb, 32);
      assertEquals(List.of(), VolatileTxTail.tail(chainDb, 30, 29));
    } finally {
      chainDb.close();
    }
  }

  @Test
  void tailRejectsAnUnalignedSettledEnd(@TempDir java.nio.file.Path dir) throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      appendChain(chainDb, 32);
      assertThrows(IllegalArgumentException.class, () -> VolatileTxTail.tail(chainDb, 7, 29));
    } finally {
      chainDb.close();
    }
  }

  @Test
  void tailThrowsWhenTheChainHasNotYetReachedTheRequestedBlock(@TempDir java.nio.file.Path dir)
      throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      appendChain(chainDb, 10); // only blocks 0..9 exist
      assertThrows(IOException.class, () -> VolatileTxTail.tail(chainDb, 0, 29));
    } finally {
      chainDb.close();
    }
  }

  @Test
  void tailThrowsWhenTheChainIsEmpty(@TempDir java.nio.file.Path dir) throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      assertThrows(IOException.class, () -> VolatileTxTail.tail(chainDb, 0, 14));
    } finally {
      chainDb.close();
    }
  }

  @Test
  void tailRefusesRatherThanWalkAnUnboundedSpan(@TempDir java.nio.file.Path dir)
      throws IOException {
    // Round-2 findings (Medium): a settled frontier stuck far behind the beacon must never be
    // walked/retained without bound. The cap check happens before any chain access, so an empty
    // chain is enough to exercise it.
    ChainDb chainDb = newChainDb(dir);
    try {
      long bn = VolatileTxTail.MAX_TAIL_BLOCKS + 100; // comfortably over the bound either way
      IOException e = assertThrows(IOException.class, () -> VolatileTxTail.tail(chainDb, 0, bn));
      assertTrue(e.getMessage().contains("exceeding"), e.getMessage());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void tailRefusesWhenTheLiveTipIsTooFarAheadOfTheBeaconsTopBlock(@TempDir java.nio.file.Path dir)
      throws IOException {
    // Supervisor review (Info/non-blocking (d)): the FIRST walk -- from the live tip down to
    // topBlockNo, BEFORE the settled-to-topBlockNo walk the Medium finding above already bounds --
    // had no bound of its own. An old shadow beacon replayed while the in-node appender is stalled
    // far behind the LIVE tip pays an unbounded CPU cost walking all the way down from the current
    // tip, even though nothing from that span is ever retained. MAX_TAIL_BLOCKS now bounds this
    // walk too.
    int blockCount = (int) VolatileTxTail.MAX_TAIL_BLOCKS + 100;
    // k large enough that the WHOLE chain stays volatile (this test is about the live-tip walk,
    // not immutable/volatile handover).
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), blockCount + 10);
    try {
      // No transactions per block (cheap): only the walk DISTANCE matters for this bound, not the
      // chain's content.
      byte[] prevHash = new byte[0];
      for (int i = 0; i < blockCount; i++) {
        byte[] raw = conwayBlockRaw(i, 100L + i, prevHash, i + 1, List.of(), Set.of());
        ChainDb.Block block = toChainDbBlock(raw);
        assertTrue(chainDb.addBlock(block), "block " + i + " must be accepted");
        prevHash = block.hash();
      }
      // bn=14 -> topBlockNo=14, settledEnd=0: well within MAX_TAIL_BLOCKS of settledEnd (the
      // Medium-finding cap above), but the live tip (blockCount-1) is MAX_TAIL_BLOCKS blocks ahead
      // of topBlockNo.
      IOException e = assertThrows(IOException.class, () -> VolatileTxTail.tail(chainDb, 0, 14));
      assertTrue(e.getMessage().contains("ahead"), e.getMessage());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void tailFollowsTheNewForkAfterASwitch(@TempDir java.nio.file.Path dir) throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      BuiltChain original = appendChain(chainDb, 16); // blocks 0..15, one range [0,15) complete

      // Fork at block 14 (keep 0..14 as the common ancestor), replace block 15 with a new tx.
      byte[] ancestorHash = original.hashesByBlock().get(14);
      byte[] forkedTxBody = minimalTxBody(9999);
      byte[] forkedRaw =
          conwayBlockRaw(15, 9150, ancestorHash, 50, List.of(forkedTxBody), Set.of());
      ChainDb.Block forkedBlock = toChainDbBlock(forkedRaw);
      assertTrue(
          chainDb.switchToFork(ancestorHash, List.of(forkedBlock)),
          "the single-block replacement fork must be accepted");

      List<TxRangeRootStore.RangeRoot> tail = VolatileTxTail.tail(chainDb, 0, 14);
      assertEquals(1, tail.size());

      List<byte[]> forkedBodies = new ArrayList<>(original.txBodiesByBlock().subList(0, 15));
      forkedBodies.add(forkedTxBody);
      assertArrayEquals(
          expectedRangeRoot(0, forkedBodies),
          tail.get(0).root(),
          "the tail must reflect the NEW fork's block 15, not the original one");
    } finally {
      chainDb.close();
    }
  }

  @Test
  void tailFollowsAForkThatReplacesBlocksInsideTheAssertedRange(@TempDir java.nio.file.Path dir)
      throws IOException {
    // M4: unlike the single-block test above (whose asserted range [0,15) never reads block 15),
    // this fork replaces blocks 10..14 INSIDE [0,15) with different transactions, so the range
    // root differs between the two forks and only a fork-consistent tail can pass.
    ChainDb chainDb = newChainDb(dir);
    try {
      BuiltChain original = appendChain(chainDb, 16); // blocks 0..15
      List<TxRangeRootStore.RangeRoot> before = VolatileTxTail.tail(chainDb, 0, 14);

      byte[] prev = original.hashesByBlock().get(9); // common ancestor: block 9
      List<byte[]> forkedBodies = new ArrayList<>(original.txBodiesByBlock().subList(0, 10));
      List<ChainDb.Block> forkBlocks = new ArrayList<>();
      for (int b = 10; b <= 15; b++) {
        byte[] body = minimalTxBody(8800 + b);
        forkedBodies.add(body);
        ChainDb.Block blk =
            toChainDbBlock(conwayBlockRaw(b, 9100L + b, prev, 60 + b, List.of(body), Set.of()));
        forkBlocks.add(blk);
        prev = blk.hash();
      }
      assertTrue(
          chainDb.switchToFork(original.hashesByBlock().get(9), forkBlocks),
          "the six-block replacement fork must be accepted");

      List<TxRangeRootStore.RangeRoot> after = VolatileTxTail.tail(chainDb, 0, 14);
      assertEquals(1, after.size());
      assertArrayEquals(
          expectedRangeRoot(0, forkedBodies),
          after.get(0).root(),
          "the tail must reflect the NEW fork's blocks 10..14");
      assertFalse(
          java.util.Arrays.equals(before.get(0).root(), after.get(0).root()),
          "non-vacuous: the fork must change the range root");
    } finally {
      chainDb.close();
    }
  }
}
