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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.analytics.JsonEachRowSinks;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TDD suite for {@link BlockVersionBackfill}: the header-only settled-store scan that populates
 * {@code sentry.block_version} for historical protocol-version analytics (task #70). Tests cover:
 *
 * <ul>
 *   <li>Header→row extraction: a known {@link IngestBlock} maps to a correct {@link
 *       BlockVersionRecord} with all columns.
 *   <li>JSON rendering: the JSONEachRow output matches the {@code sentry.block_version} column
 *       order and is well-formed.
 *   <li>Header-only decoder on a real Conway fixture: only the header is parsed — no body decode.
 *       The fixture's known {@code protocol_major = 11} is asserted.
 *   <li>Idempotent re-push: two runs over the same store produce identical rows (safe for
 *       ReplacingMergeTree replay).
 *   <li>Scan count: {@link BlockVersionBackfill#run} returns the number of rows pushed.
 *   <li>Byron EBB skip: the arm-0 sentinel is silently discarded.
 * </ul>
 *
 * <p><b>Run first as red tests, then implement to go green — do not flip.</b>
 */
final class BlockVersionBackfillTest {

  @TempDir Path dir;

  // ── row record ───────────────────────────────────────────────────────────────���───────────────

  @Test
  void fromIngestBlockExtractsAllColumns() {
    // A synthetic IngestBlock with known header fields → BlockVersionRecord must reflect them.
    byte[] issuer = Fixtures.hash28(0x42);
    byte[] hash = Fixtures.hash32(0xAB);
    IndexPoint point = new IndexPoint(999_001L, hash);
    IngestBlock block = new IngestBlock(point, 50_000L, List.of(), 9, 1, issuer);

    BlockVersionRecord row = BlockVersionRecord.from(block, "preview");

    assertEquals("preview", row.network());
    assertEquals(50_000L, row.blockNo());
    assertEquals(999_001L, row.slotNo());
    assertEquals(9, row.protocolMajor());
    assertEquals(1, row.protocolMinor());
    assertEquals(HexFormat.of().formatHex(issuer), row.issuerVkeyHash());
    assertEquals(HexFormat.of().formatHex(hash), row.blockHash());
  }

  @Test
  void toJsonRendersAllColumnsAsJSONEachRowObject() {
    byte[] issuer = Fixtures.hash28(0x11);
    byte[] hash = Fixtures.hash32(0x22);
    IngestBlock block = new IngestBlock(new IndexPoint(5000L, hash), 300L, List.of(), 9, 0, issuer);
    BlockVersionRecord row = BlockVersionRecord.from(block, "mainnet");

    String json = row.toJson();
    assertNotNull(json, "toJson must return non-null");
    assertTrue(json.startsWith("{") && json.endsWith("}"), "must be a JSON object: " + json);
    assertTrue(json.contains("\"network\":\"mainnet\""), json);
    assertTrue(json.contains("\"block_no\":300"), json);
    assertTrue(json.contains("\"slot_no\":5000"), json);
    assertTrue(json.contains("\"protocol_major\":9"), json);
    assertTrue(json.contains("\"protocol_minor\":0"), json);
    assertTrue(
        json.contains("\"issuer_vkey_hash\":\"" + HexFormat.of().formatHex(issuer) + "\""), json);
    assertTrue(json.contains("\"block_hash\":\"" + HexFormat.of().formatHex(hash) + "\""), json);
  }

  @Test
  void idempotentRepushProducesIdenticalJson() {
    // Two calls with the same block must produce byte-identical JSON rows — safe for
    // ReplacingMergeTree replay (the ORDER BY (network, block_no) deduplicates).
    byte[] issuer = Fixtures.hash28(0x77);
    byte[] hash = Fixtures.hash32(0x88);
    IngestBlock block =
        new IngestBlock(new IndexPoint(1234L, hash), 100L, List.of(), 10, 0, issuer);

    String json1 = BlockVersionRecord.from(block, "preprod").toJson();
    String json2 = BlockVersionRecord.from(block, "preprod").toJson();

    assertEquals(
        json1, json2, "identical blocks must produce identical JSON for idempotent replay");
  }

  @Test
  void differentBlocksProduceDifferentJson() {
    byte[] h1 = Fixtures.hash32(0xAA);
    byte[] h2 = Fixtures.hash32(0xBB);
    IngestBlock b1 = new IngestBlock(new IndexPoint(100L, h1), 1L, List.of(), 9, 0);
    IngestBlock b2 = new IngestBlock(new IndexPoint(200L, h2), 2L, List.of(), 10, 0);

    assertNotEquals(
        BlockVersionRecord.from(b1, "preview").toJson(),
        BlockVersionRecord.from(b2, "preview").toJson(),
        "different blocks must produce different JSON");
  }

  // ── header-only decoder ───────────────────────────────────────────────────────────────────────

  @Test
  void headerOnlyDecoderExtractsProtocolMajorFromConwayFixture() throws Exception {
    // Load the real preview Conway block fixture and verify the header-only decoder extracts the
    // correct protocol_major=11 WITHOUT touching the body (no ConwayBlockBody.decode).
    byte[] blockBytes = loadFixture("/block/preview-conway-block.cbor");

    // Sanity check: BlockView agrees this is a Conway block (arm 7).
    BlockView view = BlockView.decode(blockBytes);
    assertTrue(view.isConway(), "fixture must be a Conway block");

    // Build a provider-owned block as the backfill engine would deliver it.
    long slotNo = view.header().slot();
    byte[] hash = view.headerHash();
    SettledBlockReader.Block stored = block(4_288_243L, slotNo, hash, blockBytes, blockBytes);
    Optional<IngestBlock> decoded = BlockVersionBackfill.headerOnly().decode(stored);

    assertTrue(decoded.isPresent(), "header-only decoder must decode a valid Conway block");
    IngestBlock block = decoded.get();
    // Protocol version pinned to the fixture value (protocolVersion=[11, 0]).
    assertEquals(11, block.protoMajor(), "Conway fixture must carry protocolMajor=11");
    assertEquals(0, block.protoMinor(), "Conway fixture must carry protocolMinor=0");
    // Issuer pool id must be the 28-byte Blake2b-224 hash of the cold vkey.
    assertEquals(28, block.issuerPoolId().length, "issuer pool id must be 28 bytes (Blake2b-224)");
    // Transactions must be EMPTY — header-only path never decodes body.
    assertTrue(block.transactions().isEmpty(), "header-only decoder must yield zero transactions");
  }

  @Test
  void headerOnlyDecoderSkipsByronEbb() {
    // A Byron EBB (arm 0) must produce Optional.empty — just like the full decoder.
    byte[] ebb = new byte[] {(byte) 0x82, 0x00, (byte) 0x80}; // CBOR [0, []] — cardanoBlock arm 0
    SettledBlockReader.Block stored = block(1L, 0L, new byte[32], ebb, ebb);
    assertTrue(
        BlockVersionBackfill.headerOnly().decode(stored).isEmpty(),
        "Byron EBB (arm 0) must be skipped by the header-only decoder");
  }

  @Test
  void headerOnlyDecoderReturnsEmptyForMalformedBytes() {
    // Garbled block bytes must not throw — they produce Optional.empty (skip and continue).
    byte[] garbage = new byte[] {0x01, 0x02, 0x03, 0x04};
    SettledBlockReader.Block stored = block(1L, 100L, new byte[32], garbage, garbage);
    assertTrue(
        BlockVersionBackfill.headerOnly().decode(stored).isEmpty(),
        "malformed block bytes must be skipped");
  }

  // ── backfill run ──────────────────────────────────────────────────────────────────────────────

  @Test
  void runScansAllSettledBlocksAndCountsThem() throws Exception {
    // Load the real Conway fixture to get valid block bytes that the decoder can handle.
    byte[] blockBytes = loadFixture("/block/preview-conway-block.cbor");
    BlockView view = BlockView.decode(blockBytes);
    long slot = view.header().slot();
    byte[] hash = view.headerHash();

    try (SettledBlockReader reader =
        reader(
            "bv.dat",
            db -> {
              // Reuse the fixture bytes; block_no is the idempotent sort key.
              db.append(1L, slot, Fixtures.hash32(0x01), blockBytes, blockBytes);
              db.append(2L, slot + 1, Fixtures.hash32(0x02), blockBytes, blockBytes);
              db.append(3L, slot + 2, Fixtures.hash32(0x03), blockBytes, blockBytes);
            })) {
      List<BlockVersionRecord> rows = new ArrayList<>();
      long count = BlockVersionBackfill.run(reader, "preview", rows::add);

      assertEquals(3, count, "must scan all 3 blocks");
      assertEquals(3, rows.size(), "must push one row per block");
      rows.forEach(
          r -> {
            assertEquals("preview", r.network());
            assertEquals(
                11, r.protocolMajor(), "each row must carry protocol_major from the fixture");
          });
    }
  }

  @Test
  void runOnEmptyDbReturnsZero() {
    try (SettledBlockReader reader = reader("empty.dat", db -> {})) {
      long count = BlockVersionBackfill.run(reader, "preview", row -> {});
      assertEquals(0, count, "empty settled store must produce 0 rows");
    }
  }

  @Test
  void runPushesRowsToJsonRowSink() throws Exception {
    byte[] blockBytes = loadFixture("/block/preview-conway-block.cbor");
    BlockView view = BlockView.decode(blockBytes);
    long slot = view.header().slot();

    try (SettledBlockReader reader =
        reader(
            "json.dat", db -> db.append(1L, slot, Fixtures.hash32(0x10), blockBytes, blockBytes))) {
      // Capture via the RowSink overload (the ClickHouse push path).
      // RowSink has two abstract methods so it is NOT a functional interface — use anon class.
      List<String> lines = new ArrayList<>();
      long count =
          BlockVersionBackfill.runToSink(
              reader,
              "preview",
              new JsonEachRowSinks.RowSink() {
                @Override
                public void accept(String table, String json) {
                  assertEquals(
                      BlockVersionBackfill.TABLE, table, "must target block_version table");
                  lines.add(json);
                }

                @Override
                public void close() {}
              });

      assertEquals(1, count);
      assertEquals(1, lines.size());
      String json = lines.get(0);
      assertTrue(json.contains("\"protocol_major\":11"), "JSON must carry protocol_major: " + json);
      assertTrue(json.contains("\"network\":\"preview\""), "JSON must carry network: " + json);
    }
  }

  // ── helper ───────────────────────────────────────────────────────────────────────────────────

  private static byte[] loadFixture(String resource) throws Exception {
    try (InputStream in = BlockVersionBackfillTest.class.getResourceAsStream(resource)) {
      assertNotNull(in, "test fixture not found: " + resource);
      return in.readAllBytes();
    }
  }

  private SettledBlockReader reader(String name, Consumer<ImmutableDb> seed) {
    Path root = dir.resolve(name);
    try (ImmutableDb writer = new ImmutableDb(root)) {
      seed.accept(writer);
    }
    return SettledBlockReader.open(root);
  }

  private static SettledBlockReader.Block block(
      long blockNumber, long slot, byte[] hash, byte[] header, byte[] body) {
    return new SettledBlockReader.Block(
        blockNumber, new SettledBlockReader.Point(slot, hash), header, body);
  }
}
