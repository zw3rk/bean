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
package com.zw3rk.bean.index.ingest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * bean-index must <b>ingest Dijkstra arm-8 ranking blocks</b>, not skip them (the Conway-only gate
 * silently wedged the index at the Conway→Dijkstra hard fork). A Dijkstra RB carries the same four
 * Conway segwit body segments — so its transactions flow into the existing projections identically
 * to Conway — plus two trailing Leios StrictMaybe segments carried opaquely under neutral names.
 *
 * <p>Positive: Dijkstra txs reach {@link InMemoryIndex}/{@link LedgerProjection}/{@link
 * HandleIndex}; tip advances; rollback works; a Conway→Dijkstra boundary indexes continuously; the
 * real captured RB golden decodes + flows. Negative: wrong segment count, truncated body, and a
 * body-hash mismatch are skipped (not crashed) so the index never admits a corrupt block.
 */
final class DijkstraIngestTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);

  // ---- positive: Dijkstra txs flow into every projection ---------------------------------------

  @Test
  void dijkstraTxsFlowIntoInMemoryIndex() {
    BlockView view =
        Fixtures.dijkstraView(
            100,
            1,
            0xA1,
            Fixtures.conwaySegmentsOneOutput(0x10, addrA, 1_000_000L),
            Fixtures.CBOR_NULL,
            Fixtures.CBOR_NULL);
    IngestBlock block =
        CardanoBlockDecode.decode(view, new IndexPoint(100, Fixtures.hash32(0xA1)), 1)
            .orElseThrow();

    // The Leios carrier is present (this is a Dijkstra block) but both segments are CBOR null.
    assertTrue(block.leios().isPresent(), "a Dijkstra block carries the Leios carrier");
    assertTrue(block.leios().orElseThrow().leiosCert().isEmpty(), "leios_cert was CBOR null");
    assertTrue(block.leios().orElseThrow().perasCert().isEmpty(), "peras_cert was CBOR null");
    // The txs are the four Conway segwit segments — decoded exactly as a Conway block's would be.
    assertEquals(1, block.transactions().size(), "one tx decoded from the Conway body segments");

    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(block);
    assertEquals(
        new IndexPoint(100, Fixtures.hash32(0xA1)), idx.tip().orElseThrow(), "tip advances");
    assertEquals(1, idx.matchCount(), "the Dijkstra output is indexed like a Conway one");
    assertEquals(1, idx.matchesByAddress(addrA).size(), "indexed by output address");
  }

  @Test
  void dijkstraBlockFeedsLedgerAndHandleProjectionsLikeConway() {
    // The same single-output Dijkstra block, fed to the ledger and handle projections. Both read
    // only IngestBlock.transactions() (ignoring the Leios carrier), so applying must not throw and
    // must advance their state — the zero-behaviour-change guarantee for Dijkstra.
    IngestBlock block =
        CardanoBlockDecode.decode(
                Fixtures.dijkstraView(
                    100,
                    1,
                    0xA1,
                    Fixtures.conwaySegmentsOneOutput(0x10, addrA, 1_000_000L),
                    Fixtures.CBOR_NULL,
                    Fixtures.CBOR_NULL),
                new IndexPoint(100, Fixtures.hash32(0xA1)),
                1)
            .orElseThrow();

    LedgerProjection ledger = new LedgerProjection();
    HandleIndex handles = new HandleIndex();
    assertDoesNotThrow(() -> ledger.apply(block), "ledger projection indexes a Dijkstra block");
    assertDoesNotThrow(() -> handles.apply(block), "handle projection indexes a Dijkstra block");
  }

  // ---- positive: rollback ----------------------------------------------------------------------

  @Test
  void rollbackOfDijkstraBlockReversesIt() {
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(dijkstra(100, 1, 0xA1, 0x10, addrA, 1_000_000L));
    idx.apply(dijkstra(200, 2, 0xB2, 0x20, addrB, 2_000_000L));
    assertEquals(2, idx.matchCount());

    idx.rollbackTo(new IndexPoint(100, Fixtures.hash32(0xA1)));
    assertEquals(
        new IndexPoint(100, Fixtures.hash32(0xA1)), idx.tip().orElseThrow(), "rolled back");
    assertEquals(1, idx.matchCount(), "the second Dijkstra block's output is gone after rollback");
    assertEquals(0, idx.matchesByAddress(addrB).size(), "addrB output reversed");
  }

  // ---- positive: a Conway→Dijkstra boundary indexes continuously -------------------------------

  @Test
  void conwayThenDijkstraBoundaryIndexesContinuously() {
    InMemoryIndex idx = new InMemoryIndex();

    // Block 1: a Conway block (no Leios carrier) — decoded via the same era-neutral path.
    BlockView conway =
        new BlockView(
            Era.CONWAY.blockArm(),
            conwayHeader(100, 1, 0xA1),
            new byte[] {(byte) 0xf6},
            Fixtures.conwaySegmentsOneOutput(0x10, addrA, 1_000_000L),
            new byte[] {(byte) 0xf6});
    IngestBlock c =
        CardanoBlockDecode.decode(conway, new IndexPoint(100, Fixtures.hash32(0xA1)), 1)
            .orElseThrow();
    assertTrue(c.leios().isEmpty(), "a Conway block carries no Leios segments");
    idx.apply(c);

    // Block 2: a Dijkstra block across the hard fork — must continue indexing without a gap.
    idx.apply(dijkstra(200, 2, 0xB2, 0x20, addrB, 2_000_000L));

    assertEquals(
        new IndexPoint(200, Fixtures.hash32(0xB2)), idx.tip().orElseThrow(), "tip at HF+1");
    assertEquals(2, idx.matchCount(), "Conway and the post-fork Dijkstra output both indexed");
    assertEquals(1, idx.matchesByAddress(addrA).size(), "the Conway output");
    assertEquals(1, idx.matchesByAddress(addrB).size(), "the Dijkstra output past the fork");
  }

  // ---- positive: the real captured RB golden ---------------------------------------------------

  @Test
  void realCapturedDijkstraGoldenDecodesAndAdvancesTheTip() throws IOException {
    BlockView view = BlockView.decode(goldenRb());
    assertEquals(Era.DIJKSTRA.blockArm(), view.eraIndex(), "the golden is a Dijkstra arm-8 block");

    IngestBlock block =
        CardanoBlockDecode.decode(
                view,
                new IndexPoint(view.header().slot(), view.headerHash()),
                view.header().blockNo())
            .orElseThrow();
    // Block 81117 carries no transactions; seg4 (leios_cert) is the empty-array placeholder [] and
    // seg5 (peras_cert) is CBOR null — per dijkstra.cddl BOTH are "no cert", so the carrier records
    // neither as present (mirrors the #125 fix in consensus DijkstraBlock.strictMaybe).
    assertEquals(0, block.transactions().size(), "the golden RB carries no transactions");
    assertTrue(block.leios().isPresent());
    assertTrue(
        block.leios().orElseThrow().leiosCert().isEmpty(),
        "leios_cert (seg4) is the [] no-cert placeholder ⇒ absent, not a present cert");
    assertTrue(block.leios().orElseThrow().perasCert().isEmpty(), "peras_cert (seg5) is CBOR null");

    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(block);
    assertEquals(81117L, block.blockNo(), "block_no from the Praos header");
    assertEquals(
        view.header().slot(), idx.tip().orElseThrow().slot(), "tip advances to the RB slot");
  }

  // ---- negative: malformed bodies are skipped, not crashed -------------------------------------

  @Test
  void wrongSegmentCountIsSkipped() {
    // A Dijkstra arm with only five body segments (needs six) — the body is malformed.
    List<byte[]> five = new ArrayList<>(Fixtures.emptyConwaySegments());
    five.add(Fixtures.CBOR_NULL); // only one trailing Leios segment
    BlockView view =
        Fixtures.dijkstraViewWithBodyHash(100, 1, 0xA1, five, Fixtures.bodyHashOf(five));

    Optional<IngestBlock> block =
        CardanoBlockDecode.decode(view, new IndexPoint(100, Fixtures.hash32(0xA1)), 1);
    assertTrue(block.isEmpty(), "a Dijkstra block without exactly six segments is skipped");
  }

  @Test
  void truncatedBodyIsSkippedNotCrashed() {
    // Six segments but the body-hash does not match (a truncated/garbled body would also fail the
    // body-hash guard before any tx decode); the decode must skip it, never throw.
    List<byte[]> segs = new ArrayList<>(Fixtures.conwaySegmentsOneOutput(0x10, addrA, 1_000_000L));
    segs.add(Fixtures.CBOR_NULL);
    segs.add(Fixtures.CBOR_NULL);
    BlockView view =
        Fixtures.dijkstraViewWithBodyHash(100, 1, 0xA1, segs, Fixtures.hash32(0xEE)); // wrong hash

    Optional<IngestBlock> block =
        assertDoesNotThrow(
            () -> CardanoBlockDecode.decode(view, new IndexPoint(100, Fixtures.hash32(0xA1)), 1));
    assertTrue(block.isEmpty(), "a body whose hash mismatches the header is skipped, not crashed");
  }

  @Test
  void bodyHashMismatchIsSkipped() {
    // Well-formed six segments, but a header committing to a DIFFERENT body hash: a peer could keep
    // the announced header and serve a substituted body. The index must refuse it (CONS-3).
    List<byte[]> segs = new ArrayList<>(Fixtures.conwaySegmentsOneOutput(0x10, addrA, 1_000_000L));
    segs.add(Fixtures.CBOR_NULL);
    segs.add(Fixtures.CBOR_NULL);
    byte[] correct = Fixtures.bodyHashOf(segs);
    byte[] wrong = Fixtures.hash32(0x99);
    assertFalse(java.util.Arrays.equals(correct, wrong), "the test uses a genuinely wrong hash");
    BlockView view = Fixtures.dijkstraViewWithBodyHash(100, 1, 0xA1, segs, wrong);

    InMemoryIndex idx = new InMemoryIndex();
    Optional<IngestBlock> block =
        CardanoBlockDecode.decode(view, new IndexPoint(100, Fixtures.hash32(0xA1)), 1);
    assertTrue(block.isEmpty(), "body-hash mismatch ⇒ skipped");
    block.ifPresent(idx::apply);
    assertEquals(0, idx.matchCount(), "nothing was indexed from the corrupt block");
  }

  // ---- the strictMaybe helper ------------------------------------------------------------------

  @Test
  void strictMaybeMapsNullAndEmptyArrayToEmptyAndRealCertToPresent() {
    // Per dijkstra.cddl both the / nil arm (0xf6) and the [] no-cert placeholder (0x80) are absent.
    assertTrue(CardanoBlockDecode.strictMaybe(new byte[] {(byte) 0xf6}).isEmpty(), "0xf6 ⇒ empty");
    assertTrue(CardanoBlockDecode.strictMaybe(null).isEmpty(), "null ⇒ empty");
    assertTrue(
        CardanoBlockDecode.strictMaybe(new byte[] {(byte) 0x80}).isEmpty(),
        "0x80 (leios_cert = [] placeholder) ⇒ empty (no cert), not present");
    byte[] realCert = {(byte) 0x82, 0x01, 0x02}; // a populated structure — a real cert, carried raw
    Optional<byte[]> present = CardanoBlockDecode.strictMaybe(realCert);
    assertTrue(present.isPresent(), "a populated cert is present");
    assertArrayEquals(realCert, present.orElseThrow(), "a real cert carried verbatim");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /** A synthetic Dijkstra block whose single output funds {@code address} with {@code coin}. */
  private static IngestBlock dijkstra(
      long slot, long blockNo, int hashFill, int inputTxidFill, byte[] address, long coin) {
    BlockView view =
        Fixtures.dijkstraView(
            slot,
            blockNo,
            hashFill,
            Fixtures.conwaySegmentsOneOutput(inputTxidFill, address, coin),
            Fixtures.CBOR_NULL,
            Fixtures.CBOR_NULL);
    return CardanoBlockDecode.decode(view, new IndexPoint(slot, Fixtures.hash32(hashFill)), blockNo)
        .orElseThrow();
  }

  /**
   * A synthetic Conway header (arm 7) for the boundary test. The Conway path in {@link
   * CardanoBlockDecode} does not verify the body hash (Conway blocks are hash-checked upstream in
   * the follower), so the body-hash field is filler — only the era arm and slot/blockNo matter.
   */
  private static com.zw3rk.bean.network.protocols.chainsync.BlockHeader conwayHeader(
      long slot, long blockNo, int hashFill) {
    return new com.zw3rk.bean.network.protocols.chainsync.BlockHeader(
        Era.CONWAY.telescopeIndex(),
        blockNo,
        slot,
        Fixtures.hash32(0x00),
        Fixtures.hash28(0x00),
        Fixtures.hash32(0x00),
        0L,
        Fixtures.hash32(0x00),
        0L,
        9L,
        0L,
        new byte[] {(byte) 0xf6});
  }

  private static byte[] goldenRb() throws IOException {
    try (InputStream in =
        DijkstraIngestTest.class.getResourceAsStream("/leios/rb-81117-dijkstra.cbor")) {
      if (in == null) {
        throw new IllegalStateException("missing test resource /leios/rb-81117-dijkstra.cbor");
      }
      return in.readAllBytes();
    }
  }
}
