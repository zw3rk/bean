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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.Regression_ws75_recd_records_read_as_upstream.Framing;
import com.zw3rk.bean.node.Regression_ws75_recd_records_read_as_upstream.Tx;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.node.replay.Phase2GenesisSoak;
import com.zw3rk.bean.node.replay.UtxoReplay;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS77 (WS75-REVIEW F4) — the replay and diagnostic tools read a block's transaction parts at the
 * decoder version of the block's era, as the node does: Conway (arm 7) at 9, Dijkstra (arm 8) at 12
 * (cardano-ledger {@code a8202cd7f3} {@code Core/Era.hs:259-260}; {@code
 * Internal/Definition/Era.hs:132,140}). The two versions frame a {@code RecD} record differently
 * ({@code Decoding/Coders.hs:482}): at 12 the ordinary indefinite form {@code 9f f1 … fk ff} is
 * valid and the header-first {@code 9f ff f1 … fk} is not; below 12 the reverse.
 *
 * <p>Each tool split the block at the arm's version but then read the parts with a helper fixed at
 * the Conway version 9 ({@code ConwayTx.decodeBodies}, {@code ConwayBlockBody.decode(List,
 * boolean)}), so it refused a valid Dijkstra block. {@code MultiEraReplay} also read witness sets
 * structurally ({@code ConwayTx.decodeWitnessSets}), outside the grammar, at every version.
 *
 * <p>The blocks carry the WS75 transaction with every record framed one way ({@link
 * Regression_ws75_recd_records_read_as_upstream#everywhere}): ordinary in the Dijkstra block,
 * header-first in the Conway block. The header is not read by these paths. {@code
 * Phase2Diagnostics} is covered in its own module ({@code
 * Regression_ws77_phase2_diagnostics_reads_parts_at_the_block_version}), so node-app's declared
 * diagnostics coupling stays as it is.
 */
final class Regression_ws77_tools_read_parts_at_the_block_version {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code [arm, [header {}, [body], [witnesses], {0: aux}, []]]}. */
  private static byte[] block(int arm, Tx tx) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    o.writeBytes(HEX.parseHex(String.format("82%02x85a081", arm)));
    o.writeBytes(tx.body());
    o.write(0x81);
    o.writeBytes(tx.witnessSet());
    o.writeBytes(HEX.parseHex("a100"));
    o.writeBytes(tx.aux());
    o.write(0x80);
    return o.toByteArray();
  }

  private static final Tx DIJKSTRA_TX =
      Regression_ws75_recd_records_read_as_upstream.everywhere(Framing.ORDINARY);
  private static final Tx CONWAY_TX =
      Regression_ws75_recd_records_read_as_upstream.everywhere(Framing.HEADER_FIRST);
  private static final byte[] DIJKSTRA_BLOCK = block(8, DIJKSTRA_TX);
  private static final byte[] CONWAY_BLOCK = block(7, CONWAY_TX);

  // ---- MultiEraReplay (GenesisReplayMain, Phase2 soak driver, DecodeBench) ----------------------

  @Test
  void multiEraReplayAppliesADijkstraBlockReadAtVersion12() {
    MultiEraReplay replay = new MultiEraReplay(2_000_000L);
    assertDoesNotThrow(() -> replay.applyBlock(DIJKSTRA_BLOCK));
    assertEquals(1, replay.txApplied());
    assertEquals(0, replay.witnessViolations(), "the vkey witness reads and verifies");
  }

  @Test
  void multiEraReplayReadsAConwayWitnessSetAtVersion9() {
    MultiEraReplay replay = new MultiEraReplay(2_000_000L);
    assertDoesNotThrow(() -> replay.applyBlock(CONWAY_BLOCK));
    assertEquals(1, replay.txApplied());
    assertEquals(0, replay.witnessViolations(), "the vkey witness reads and verifies");
  }

  // ---- UtxoReplay -------------------------------------------------------------------------------

  @Test
  void utxoReplayAppliesADijkstraBlockReadAtVersion12() {
    Map<Transaction.Input, Transaction.Output> utxo = new HashMap<>();
    UtxoReplay.applyBlock(utxo, SegwitBlock.decode(DIJKSTRA_BLOCK));
    byte[] txId = Blake2b.hash256(DIJKSTRA_TX.body());
    assertEquals(2, utxo.size(), "both outputs created");
    Transaction.Output first = utxo.get(new Transaction.Input(txId, 0));
    assertEquals(2_000_000L, first.value().coin());
    assertFalse(first.value().multiAsset().isEmpty(), "the value record's multi-asset is read");
  }

  // ---- Phase2GenesisSoak -----------------------------------------------------------------------

  @Test
  void phase2GenesisSoakObservesADijkstraBlockReadAtVersion12() {
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    assertDoesNotThrow(
        () -> soak.observeChunk(ImmutableChunk.blockSlices(MemorySegment.ofArray(DIJKSTRA_BLOCK))));
  }
}
