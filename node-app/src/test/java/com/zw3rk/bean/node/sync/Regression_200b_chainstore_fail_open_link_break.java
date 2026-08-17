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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A-HIGH-07 (2026-08-17 pre-publication catalogue) — the from-genesis {@link ChainStore} was
 * <b>fail-open</b>: a chain-link break was counted and logged as {@code [CLINK]} and the
 * non-linking block was {@code db.append(...)}ed <b>anyway</b>, into the permanent resumable
 * {@link ImmutableDb}. One bad peer therefore poisons the store and the next run
 * {@linkplain ChainStore#resumePoint() resumes from the poisoned tip} — while the class doc claims
 * "a break is counted, never silently accepted".
 *
 * <p>The #200 fix had been applied only to the residue path ({@code
 * ResidueLedgerStore.applyAndStore} halts on the identical condition); this brings the from-genesis
 * store to the same posture: the batch is refused BEFORE any ledger fold or append, so the durable
 * artifact only ever contains a continuously-linked chain and the next run resumes from the last
 * good block.
 *
 * <p>Refusal is atomic per batch on purpose: {@link MultiEraReplay#applyBlocks} folds the whole
 * batch in one pass and cannot be partially undone, so appending a linking prefix of a batch whose
 * fold covered more blocks would leave the durable store and the ledger fold inconsistent.
 */
final class Regression_200b_chainstore_fail_open_link_break {

  private static List<byte[]> alonzoBlocks() throws IOException {
    try (InputStream in =
        Regression_200b_chainstore_fail_open_link_break.class.getResourceAsStream(
            "/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      List<byte[]> blocks = new ArrayList<>();
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(in.readAllBytes())) {
        blocks.add(b.raw());
      }
      return blocks;
    }
  }

  /** The header hash of an era-tagged block: Blake2b-256 of its header CBOR. */
  private static byte[] headerHash(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    r.readUInt(); // arm
    r.readArrayHeader(); // eraBlock
    return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  // ------------------------------------------------------------- the defect (RED before the fix)

  @Test
  void aChainLinkBreakInsideTheBatchIsRefusedNotStored(@TempDir Path dir) throws IOException {
    List<byte[]> blocks = alonzoBlocks();
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);

      // Block 2's prev_hash names block 1, which this batch omits — exactly the shape a peer that
      // serves a partial/misaligned range (or sits on a fork) delivers.
      ProtocolException halted =
          assertThrows(
              ProtocolException.class,
              () -> store.applyAndStore(List.of(blocks.get(0), blocks.get(2))),
              "a chain-link break must HALT the sync, never be accepted into the permanent store");
      assertTrue(
          halted.getMessage().contains("chain-link"),
          "the halt names the condition: " + halted.getMessage());
      assertEquals(1, store.chainLinkViolations(), "the break is counted");
      assertEquals(0, db.size(), "NOTHING was appended — the durable store is not poisoned");
      assertTrue(db.tip().isEmpty(), "no resumable tip was created from a broken batch");
      assertEquals(0, store.storedBlocks(), "no block counted as stored");
    }
  }

  @Test
  void aBatchThatDoesNotLinkOntoTheResumedTipIsRefused(@TempDir Path dir) throws IOException {
    List<byte[]> blocks = alonzoBlocks();
    Path file = dir.resolve("chain.db");
    try (ImmutableDb db = new ImmutableDb(file)) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      store.applyAndStore(List.of(blocks.get(0)));
      assertEquals(1, db.size(), "precondition: block 0 stored");

      // A second batch starting at block 2 — its prev_hash does not link onto the stored tip (block
      // 0). Storing it would leave a gap the next resume then builds on.
      assertThrows(
          ProtocolException.class,
          () -> store.applyAndStore(List.of(blocks.get(2))),
          "a batch that does not link onto the stored tip must be refused");
      assertEquals(1, db.size(), "the store still holds only the good prefix");
      assertArrayEquals(
          headerHash(blocks.get(0)),
          db.tip().orElseThrow().hash(),
          "the resumable tip is unchanged — the next run resumes from the last good block");
    }
  }

  // ------------------------------------------------------------------- the good path is unchanged

  @Test
  void aLinkedBatchStillStoresAndAResumedLinkedBatchStillStores(@TempDir Path dir)
      throws IOException {
    List<byte[]> blocks = alonzoBlocks();
    Path file = dir.resolve("chain.db");
    try (ImmutableDb db = new ImmutableDb(file)) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      store.applyAndStore(List.of(blocks.get(0), blocks.get(1)));
      assertEquals(2, db.size(), "a cleanly linked batch stores");
      assertEquals(0, store.chainLinkViolations(), "no violation on a clean chain");
    }
    // Reopen and continue: the up-front link check must accept a batch that links onto the RESUMED
    // tip (the check must not false-reject the whole resume path).
    try (ImmutableDb db = new ImmutableDb(file)) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      store.applyAndStore(List.of(blocks.get(2)));
      assertEquals(3, db.size(), "the resumed batch links onto the stored tip and stores");
      assertEquals(0, store.chainLinkViolations(), "no violation across the resume");
      assertArrayEquals(headerHash(blocks.get(2)), db.tip().orElseThrow().hash());
    }
  }

  @Test
  void headerHashOfMatchesTheBlockIdentityBlockFetchPointsName() throws IOException {
    // The binding the fetch worker uses to check a served range against the points it asked for
    // (A-HIGH-07's "fetched blocks are never verified against the requested header points").
    for (byte[] block : alonzoBlocks()) {
      assertArrayEquals(
          headerHash(block),
          ChainStore.headerHashOf(block),
          "headerHashOf is the same identity the chain store keys blocks by");
    }
  }
}
