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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.FullNodeRecoveryValidationTestSupport;
import com.zw3rk.bean.node.FullNodeSettledVerificationTestSupport;
import com.zw3rk.bean.node.SettledSinkReplay;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.StorageException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression — <b>S-IMM-CRC</b>: the settled block store had no content integrity. The stored block
 * hash was never checked against the bytes it names, so a media-decay / torn-write bit flip inside
 * a settled {@code TxOut} was handed back verbatim by {@link ImmutableDb#atNumber} — folded into
 * the live UTxO by the restart replay ({@code SettledSinkReplay}), flushed into a run, served over
 * N2C, and spendable by the producer.
 *
 * <p><b>Fault model:</b> media decay / a torn write, not an attacker. Every sibling store already
 * verifies content on the way out (snapshot base SHA-256 on open, the volatile-fragment sidecar's
 * SHA-256 plus its per-block validator, {@code EbTxStore}'s CRC-32, the checkpoint's SHA-256) and
 * the reference ImmutableDB carries per-block CRCs; the settled store was the one that did not.
 *
 * <p><b>What is pinned.</b> {@link ImmutableDb} now takes the same shape of caller-supplied,
 * era-aware verifier {@link com.zw3rk.bean.storage.ChainDb} already takes for the volatile
 * sidecar, and applies it to every materialised read. The production verifier is
 * {@code FullNodeMain::verifySettledBlockContent}, which binds the record's claimed identity to the
 * decoded header and then runs the shared {@code FetchedBlockVerifier} — so the block's own
 * {@code body_hash} covers the body, which {@code blake2b-256(header)} alone does not.
 *
 * <ul>
 *   <li><b>(−)</b> one flipped byte inside a settled {@code TxOut} — still perfectly valid CBOR,
 *       identity prefix and record lengths untouched, so the open-time scan cannot see it — must be
 *       REFUSED, not returned.
 *   <li><b>(+)</b> the intact block reads back byte-identically, with no behaviour change.
 *   <li><b>harm chain</b> the restart replay stops at the refused block instead of folding it into
 *       the live UTxO — and does not wedge the boot;
 *   <li><b>control</b> an open with NO verifier (the diagnostics/tooling posture) still returns the
 *       corrupt bytes — the exact defect, kept as the characterisation of why production must wire
 *       the verifier.
 * </ul>
 */
final class Regression_s_imm_crc_settled_block_content_verified {

  /**
   * Base coin of the one output each block plants; block {@code n} pays {@code BASE_COIN + n}, so
   * its 4-byte uint encoding is a unique needle for that block in the segment file.
   */
  private static final long BASE_COIN = 2_000_000L;

  @Test
  void aFlippedByteInASettledTxOutIsRefusedOnRead(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    StoredChainBlock block = settleOneBlock(store);
    flipOneTxOutByteInTheSegment(store);

    try (ImmutableDb db = openVerified(store)) {
      StorageException refused =
          assertThrows(
              StorageException.class,
              () -> db.atNumber(0),
              "a settled block whose stored bytes no longer hash to the identity they are indexed"
                  + " under must be REFUSED, never returned (S-IMM-CRC)");
      assertTrue(
          refused.getMessage().contains("content verification"),
          "the refusal must name content verification, not a generic IO failure: "
              + refused.getMessage());
      assertThrows(
          StorageException.class,
          () -> db.get(block.hash()),
          "the by-hash lookup must refuse the same corrupt record");
      assertThrows(
          StorageException.class, db::tip, "so must the tip read that the follow path takes");
    }
  }

  @Test
  void anIntactSettledBlockReadsBackByteIdenticallyThroughTheVerifier(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    StoredChainBlock block = settleOneBlock(store);

    try (ImmutableDb db = openVerified(store)) {
      Optional<ImmutableDb.StoredBlock> read = db.atNumber(0);
      assertTrue(read.isPresent(), "an intact settled block must still be served");
      assertEquals(block.blockNo(), read.get().blockNo());
      assertEquals(block.slotNo(), read.get().slotNo());
      assertArrayEquals(block.hash(), read.get().hash(), "identity is byte-identical");
      assertArrayEquals(block.header(), read.get().header(), "header bytes are byte-identical");
      assertArrayEquals(block.body(), read.get().body(), "body bytes are byte-identical");
      assertArrayEquals(
          block.body(), db.tip().orElseThrow().body(), "and so is the tip materialisation");
    }
  }

  /**
   * Control / characterisation: opened WITHOUT a verifier — the bounded-diagnostics and offline
   * tooling posture — the store still hands the corrupt bytes back. This is the defect exactly as
   * S-IMM-CRC records it, and the reason the production open must supply the verifier.
   */
  @Test
  void anUnverifiedOpenStillReturnsTheCorruptBytes(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    StoredChainBlock block = settleOneBlock(store);
    flipOneTxOutByteInTheSegment(store);

    try (ImmutableDb db = new ImmutableDb(store)) {
      ImmutableDb.StoredBlock served = db.atNumber(0).orElseThrow();
      assertArrayEquals(
          block.hash(), served.hash(), "the index still names the block by its ORIGINAL hash");
      assertTrue(
          served.body().length == block.body().length
              && !java.util.Arrays.equals(block.body(), served.body()),
          "…while the bytes it serves under that hash are the corrupted ones");
      assertNotNull(
          BlockView.decode(served.body()), "and they are still perfectly decodable CBOR");
    }
  }

  /**
   * The harm chain the finding names: the restart replay ({@code SettledSinkReplay}) folds the local
   * settled chain straight into the live UTxO, so a rotted {@code TxOut} used to be applied, flushed
   * into a run, served over N2C and spent. The refusal must cut the replay short at the bad block —
   * and must NOT wedge the boot: the follow re-fetches forward from the last good point.
   */
  @Test
  void theRestartReplayStopsAtTheCorruptBlockInsteadOfFoldingIt(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    List<StoredChainBlock> chain = linkedChain(3);
    try (ImmutableDb db = new ImmutableDb(store)) {
      for (StoredChainBlock b : chain) {
        db.append(b.blockNo(), b.slotNo(), b.hash(), b.header(), b.body());
      }
    }
    flipOneTxOutByteInTheSegment(store, 1);

    RecordingSink sink = new RecordingSink();
    try (ChainDb chainDb =
        new ChainDb(
            new ImmutableDb(store, FullNodeSettledVerificationTestSupport.verifier()),
            1,
            dir.resolve("volatile-fragment"),
            FullNodeRecoveryValidationTestSupport.validator())) {
      long folded = SettledSinkReplay.rebuild(chainDb, sink, new LedgerPoint(0L, new byte[32]));
      assertEquals(1L, folded, "the replay folds the good prefix and stops at the refused block");
    }
    assertEquals(1, sink.applied.size(), "only the intact block reached the live UTxO");
    assertArrayEquals(chain.get(0).body(), sink.applied.get(0), "and byte-identically so");
  }

  /** A minimal {@link BlockSink} that records the raw bytes each fold was handed. */
  private static final class RecordingSink implements BlockSink {
    private final List<byte[]> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(rawBlock.clone());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      throw new UnsupportedOperationException("the replay never rolls back");
    }
  }

  // ---- wiring -----------------------------------------------------------------------------------

  /** The production open: the same era-aware content verifier {@code FullNodeMain} wires. */
  private static ImmutableDb openVerified(Path store) {
    return new ImmutableDb(store, FullNodeSettledVerificationTestSupport.verifier());
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  private record StoredChainBlock(
      long blockNo, long slotNo, byte[] hash, byte[] header, byte[] body) {}

  /** Append one real Conway block (with a spendable output) to a fresh settled store and close. */
  private static StoredChainBlock settleOneBlock(Path store) {
    StoredChainBlock block = conwayBlockWithOneOutput(0);
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(block.blockNo(), block.slotNo(), block.hash(), block.header(), block.body());
    }
    return block;
  }

  private static List<StoredChainBlock> linkedChain(int count) {
    List<StoredChainBlock> chain = new ArrayList<>(count);
    for (int n = 0; n < count; n++) {
      chain.add(conwayBlockWithOneOutput(n));
    }
    return List.copyOf(chain);
  }

  private static void flipOneTxOutByteInTheSegment(Path store) throws IOException {
    flipOneTxOutByteInTheSegment(store, 0);
  }

  /**
   * Flip exactly one byte of block {@code blockNo}'s planted output coin inside the segment file:
   * the record's identity prefix, its hash and every length field are untouched, and the result is
   * still valid CBOR — precisely the media-decay shape the open-time scan cannot see.
   */
  private static void flipOneTxOutByteInTheSegment(Path store, int blockNo) throws IOException {
    Path segment = store.resolve("seg-00000000.dat");
    byte[] bytes = Files.readAllBytes(segment);
    byte[] needle = coinCbor(blockNo);
    int at = indexOfOnly(bytes, needle);
    bytes[at + needle.length - 1] ^= 0x40; // still a 4-byte uint, a different coin
    Files.write(segment, bytes);
  }

  /** The canonical 4-byte-uint CBOR of block {@code n}'s coin, as the body carries it. */
  private static byte[] coinCbor(int blockNo) {
    long coin = BASE_COIN + blockNo;
    return new byte[] {
      0x1a, (byte) (coin >>> 24), (byte) (coin >>> 16), (byte) (coin >>> 8), (byte) coin
    };
  }

  private static int indexOfOnly(byte[] haystack, byte[] needle) {
    int found = -1;
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      if (found >= 0) {
        throw new IllegalStateException("the flip needle is not unique in the segment");
      }
      found = i;
    }
    if (found < 0) {
      throw new IllegalStateException("the flip needle is absent from the segment");
    }
    return found;
  }

  /** A Conway block whose single transaction pays {@code BASE_COIN + blockNo} to one address. */
  private static StoredChainBlock conwayBlockWithOneOutput(int blockNo) {
    byte[] txBodies =
        new CborWriter().writeArrayHeader(1).writeEncoded(txBody(blockNo)).toByteArray();
    byte[] witnessSets = new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray();
    byte[] auxiliaryData = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] invalidTransactions = new CborWriter().writeArrayHeader(0).toByteArray();
    List<byte[]> bodySegments = List.of(txBodies, witnessSets, auxiliaryData, invalidTransactions);
    int bodySize = bodySegments.stream().mapToInt(segment -> segment.length).sum();

    byte[] bareHeader = bareHeader(blockNo, 101L + blockNo, bodySize, bodyHash(bodySegments));
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.CONWAY.telescopeIndex())
            .writeCborInCbor(bareHeader)
            .toByteArray();
    CborWriter block =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + bodySegments.size())
            .writeEncoded(bareHeader);
    bodySegments.forEach(block::writeEncoded);

    BlockHeader decoded = BlockHeader.decode(ns8Header);
    return new StoredChainBlock(
        decoded.blockNo(), decoded.slot(), decoded.headerHash(), ns8Header, block.toByteArray());
  }

  /** {@code transaction_body { 0: [], 1: [[addr, coin]] }} — one output, one coin to flip. */
  private static byte[] txBody(int blockNo) {
    byte[] address = new byte[29];
    address[0] = 0x60; // a plain enterprise-address discriminant; the bytes are inert here
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(address)
        .writeUInt(BASE_COIN + blockNo)
        .toByteArray();
  }

  private static byte[] bodyHash(List<byte[]> bodySegments) {
    byte[] concatenated = new byte[bodySegments.size() * 32];
    for (int i = 0; i < bodySegments.size(); i++) {
      System.arraycopy(Blake2b.hash256(bodySegments.get(i)), 0, concatenated, i * 32, 32);
    }
    return Blake2b.hash256(concatenated);
  }

  private static byte[] bareHeader(long blockNo, long slot, long bodySize, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(bodySize)
        .writeBytes(bodyHash)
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
}
