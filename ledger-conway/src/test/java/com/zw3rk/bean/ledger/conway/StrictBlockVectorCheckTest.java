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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit proofs for the block-level {@link StrictBlockVectorCheck} (review workstream B1 / CBOR-01),
 * crafted from synthetic block-body segments whose expected outcome is known by construction. Each
 * negative case is a block the node's {@code AlonzoTxSeq} decoder rejects. Since D-BVEC, {@link
 * ConwayBlockBody#decode(List)} runs this check unconditionally, so each negative case asserts that
 * both the check itself and the production decoder refuse the block.
 *
 * <p>The invariants mirrored (cardano-ledger {@code Cardano.Ledger.Alonzo.TxSeq}, the {@code DecCBOR
 * (Annotator (TxSeq era))} instance, reused by Conway): {@code b == w} (bodies vs witness sets),
 * every {@code auxiliary_data_set} index {@code ∈ [0, b)}, every {@code invalid_transactions} index
 * {@code ∈ [0, b)}.
 */
final class StrictBlockVectorCheckTest {

  // ────────────────────────── positive: a well-formed block body ──────────────────────────

  @Test
  void acceptsAWellFormedBlockBody() {
    // 2 bodies, 2 witnesses, aux indices {0,1} and invalid index {1} — all in range [0,2).
    List<byte[]> segments =
        List.of(bodies(2), witnesses(2), auxSet(new int[] {0, 1}), invalidSet(1));

    // The production decoder accepts it, and so does the check it runs.
    ConwayBlockBody decoded = assertDoesNotThrow(() -> ConwayBlockBody.decode(segments));
    assertEquals(2, decoded.transactions().size());
    assertDoesNotThrow(() -> StrictBlockVectorCheck.inspect(segments));
  }

  // ────── CN97: invalid_transactions order is not checked (range membership only) ──────

  @Test
  void cn97_nonIncreasingInRangeInvalidIndicesAreAccepted() {
    // The node's decode only checks `all inRange` (Alonzo/BlockBody/Internal.hs:239) and
    // alignedValidFlags tolerates any order, so [1, 0] and [1, 1] decode.
    List<byte[]> descending = List.of(bodies(2), witnesses(2), auxSet(new int[0]), invalidSet(1, 0));
    assertDoesNotThrow(() -> StrictBlockVectorCheck.inspect(descending)); // regression
    List<byte[]> duplicate = List.of(bodies(2), witnesses(2), auxSet(new int[0]), invalidSet(1, 1));
    assertDoesNotThrow(() -> StrictBlockVectorCheck.inspect(duplicate));
    List<byte[]> ascending = List.of(bodies(2), witnesses(2), auxSet(new int[0]), invalidSet(0, 1));
    assertDoesNotThrow(() -> StrictBlockVectorCheck.inspect(ascending)); // +
  }

  @Test
  void cn97_outOfRangeInvalidIndexIsStillRefusedWhateverTheOrder() {
    List<byte[]> segments = List.of(bodies(2), witnesses(2), auxSet(new int[0]), invalidSet(1, 2));
    assertThrows(CborException.class, () -> StrictBlockVectorCheck.inspect(segments)); // -
  }

  // ────── proof (a1): witness vector SHORTER than body vector — the b == w guard ──────

  @Test
  void firesWhenWitnessVectorIsShorterThanBodyVector() {
    // 2 bodies, 1 witness. The node rejects (b=2 != w=1), and so does ConwayBlockBody.decode: it no
    // longer pads the missing tail with an empty witness set.
    List<byte[]> segments = List.of(bodies(2), witnesses(1), auxSet(new int[0]), invalidSet());

    assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments));

    CborException fired =
        assertThrows(CborException.class, () -> StrictBlockVectorCheck.inspect(segments));
    assertEquals(true, fired.getMessage().contains("witness"), fired.getMessage());
  }

  // ────── proof (a2): an aux-data index == body count (out of [0, b)) ──────

  @Test
  void firesWhenAuxIndexEqualsBodyCount() {
    // 1 body, 1 witness (b == w, so cardinality is fine), but aux index {1} == b — out of [0,1).
    // The node rejects ("Some Auxiliarydata index is not in the range: 0 .. 0"), and so does
    // ConwayBlockBody.decode, which checks every index rather than only asking for index 0.
    List<byte[]> segments = List.of(bodies(1), witnesses(1), auxSet(new int[] {1}), invalidSet());

    assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments));
    assertThrows(CborException.class, () -> StrictBlockVectorCheck.inspect(segments));
  }

  // ────── proof (a3): an invalid-transaction index out of [0, b) ──────

  @Test
  void firesWhenInvalidIndexIsOutOfRange() {
    // 1 body, 1 witness, invalid index {1} == b — out of [0,1). The node rejects ("Some IsValid
    // index is not in range"), and so does ConwayBlockBody.decode, which checks every index.
    List<byte[]> segments = List.of(bodies(1), witnesses(1), auxSet(new int[0]), invalidSet(1));

    assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments));
    assertThrows(CborException.class, () -> StrictBlockVectorCheck.inspect(segments));
  }

  // ────────────────────────── fixtures ──────────────────────────

  /** A minimal real-shape Conway {@code transaction_body} the strict {@code decodeBody} accepts. */
  private static byte[] validBody() {
    return HexFormat.of()
        .parseHex(
            ("a4"
                    + "00 81 82 5820"
                    + " 0000000000000000000000000000000000000000000000000000000000000000 00"
                    + "01 81 82 581d60" + "00".repeat(28) + " 1a000dbba0"
                    + "02 1a000186a0"
                    + "09 a1 581c 11111111111111111111111111111111111111111111111111111111"
                    + "      a1 4141 1a000f4240")
                .replace(" ", ""));
  }

  private static byte[] emptyMap() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /** The {@code transaction_bodies} segment: an array of {@code count} valid bodies. */
  private static byte[] bodies(int count) {
    CborWriter w = new CborWriter().writeArrayHeader(count);
    for (int i = 0; i < count; i++) {
      w.writeEncoded(validBody());
    }
    return w.toByteArray();
  }

  /** The {@code transaction_witness_sets} segment: an array of {@code count} empty witness sets. */
  private static byte[] witnesses(int count) {
    CborWriter w = new CborWriter().writeArrayHeader(count);
    byte[] emptyWitness = emptyMap();
    for (int i = 0; i < count; i++) {
      w.writeEncoded(emptyWitness);
    }
    return w.toByteArray();
  }

  /** The {@code auxiliary_data_set} segment: a map {@code {index => {}}} for the given indices. */
  private static byte[] auxSet(int[] indices) {
    CborWriter w = new CborWriter().writeMapHeader(indices.length);
    byte[] aux = emptyMap();
    for (int idx : indices) {
      w.writeUInt(idx).writeEncoded(aux);
    }
    return w.toByteArray();
  }

  /** The {@code invalid_transactions} segment: an array of the given indices. */
  private static byte[] invalidSet(int... indices) {
    CborWriter w = new CborWriter().writeArrayHeader(indices.length);
    for (int idx : indices) {
      w.writeUInt(idx);
    }
    return w.toByteArray();
  }
}
