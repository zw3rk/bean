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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Round-2 findings (High): a 15-block window with exactly ONE transaction must not throw along the
 * LIVE path ({@link VolatileTxTail#tail} → {@link VolatileTxTail#leavesFor} → {@link
 * MithrilMmr#computeRoot} → {@code new TxRangeRootStore.RangeRoot}), not merely at the format level
 * ({@code TxRangeRootStoreV2SingleLeafRealDataTest}, S0b-owned, proves the format alone accepts a
 * 64-byte root). A real case: mainnet range {@code [3300, 3315)} (block 3314's sole transaction).
 *
 * <p>Reuses the real-data vector {@code mithril/vectors/ctx-range-single-leaf-3300-3315.json}
 * (committed by S0b, fetched fresh and read-only 2026-10-04 — see that test's class Javadoc for full
 * provenance) read-only; this file does not modify it.
 */
final class VolatileTxTailSingleTxWindowTest {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x44);

  @SuppressWarnings("unchecked")
  private static Map<String, Object> vector() {
    try (var in =
        VolatileTxTailSingleTxWindowTest.class.getResourceAsStream(
            "/mithril/vectors/ctx-range-single-leaf-3300-3315.json")) {
      if (in == null) {
        throw new IOException("missing test vector resource");
      }
      return (Map<String, Object>)
          DiagnosticsJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> obj(Object o) {
    return (Map<String, Object>) o;
  }

  @Test
  void leavesForAndComputeRootReproduceTheRealSingleTxSubRootFromTheLiveMwThreeSeam() {
    // Exercises VolatileTxTail.leavesFor (MW3-owned) directly against the real tx hash, then feeds
    // its output through the exact same MithrilMmr.computeRoot call VolatileTxTail.tail itself
    // makes — the precise expression the High finding named (VolatileTxTail.java's RangeRoot
    // construction) — and checks the result against the published sub-root, not just a format-level
    // round-trip.
    Map<String, Object> v = vector();
    String txHashHex = (String) obj(v.get("tx")).get("tx_hash");
    long blockNo = (Long) obj(v.get("tx")).get("block_number");
    byte[] txHash = HexFormat.of().parseHex(txHashHex);

    BlockSource singleTxBlock =
        new BlockSource(
            blockNo,
            1_000_000L + blockNo,
            SyntheticConwayChain.filled(32, 0x01),
            SyntheticConwayChain.filled(32, 0x02),
            List.of(txHash),
            new byte[] {0});

    List<byte[]> leaves = VolatileTxTail.leavesFor(List.of(singleTxBlock));
    assertEquals(1, leaves.size());
    assertArrayEquals(txHashHex.getBytes(StandardCharsets.US_ASCII), leaves.get(0));

    // The exact call VolatileTxTail.tail makes to build a RangeRoot for this window — must not
    // throw (the High finding: v1's fixed-32-byte RangeRoot rejected this 64-byte result).
    byte[] computedRoot = MithrilMmr.computeRoot(leaves);
    TxRangeRootStore.RangeRoot rangeRoot =
        new TxRangeRootStore.RangeRoot(3300, computedRoot); // must not throw

    assertEquals(TxRangeRootStore.RAW_SINGLE_LEAF_SIZE, rangeRoot.root().length);
    assertEquals(
        (String) v.get("expected_sub_root_hex"), HexFormat.of().formatHex(rangeRoot.root()));
  }

  private static byte[] minimalTxBody(int marker) {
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

  private static byte[] conwayBlockRaw(
      long blockNo, long slot, byte[] prevHash, int vrfByte, List<byte[]> txBodies) {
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
      w.writeEncoded(new CborWriter().writeMapHeader(0).toByteArray());
    }
    w.writeMapHeader(0); // auxiliary data
    w.writeArrayHeader(0); // no phase-2-invalid indices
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

  @Test
  void tailDoesNotThrowForAFifteenBlockWindowWithExactlyOneTransaction(@TempDir Path dir)
      throws IOException {
    // The end-to-end live path (round-2 findings, High): a window with 14 empty blocks and ONE
    // block carrying a single transaction — the real mainnet [3300,3315) shape (14 empty blocks,
    // block 3314 the sole non-empty one) — must produce a RangeRoot via VolatileTxTail.tail without
    // throwing, and that root must be the raw 64-byte leaf (no merge step for a single leaf).
    ImmutableDb immutableDb = new ImmutableDb(dir.resolve("immutable"));
    ChainDb chainDb = new ChainDb(immutableDb, 2000);
    try {
      byte[] onlyTxBody = minimalTxBody(77);
      byte[] prevHash = new byte[0];
      for (int i = 0; i < 15; i++) {
        List<byte[]> bodies = (i == 14) ? List.of(onlyTxBody) : List.of();
        ChainDb.Block block = toChainDbBlock(conwayBlockRaw(i, 100L + i, prevHash, i + 1, bodies));
        assertTrue(chainDb.addBlock(block), "block " + i + " must be accepted");
        prevHash = block.hash();
      }

      List<TxRangeRootStore.RangeRoot> tail = VolatileTxTail.tail(chainDb, 0, 14);

      assertEquals(1, tail.size());
      assertEquals(0L, tail.get(0).start());
      assertEquals(TxRangeRootStore.RAW_SINGLE_LEAF_SIZE, tail.get(0).root().length);
      byte[] expectedLeaf =
          HexFormat.of()
              .formatHex(com.zw3rk.bean.ledger.conway.ConwayTx.txId(onlyTxBody))
              .getBytes(StandardCharsets.US_ASCII);
      assertArrayEquals(expectedLeaf, tail.get(0).root());

      // And it is a valid v2 RangeRoot a TxRangeRootStoreFile can actually append.
      TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir.resolve("mithril"), 764824073);
      try {
        store.append(tail.get(0).start(), tail.get(0).root());
        assertEquals(15L, store.settledEnd());
      } finally {
        store.close();
      }
    } finally {
      chainDb.close();
    }
  }
}
