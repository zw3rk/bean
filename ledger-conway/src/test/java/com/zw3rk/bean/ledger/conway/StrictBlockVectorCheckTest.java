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
 * negative case is a block the <b>lenient</b> {@link ConwayBlockBody#decode(List)} <em>accepts</em>
 * (so it is genuinely a monitor-mode accept-vs-reject split, not a shared reject) but the node's
 * {@code AlonzoTxSeq} decoder would reject — the strict check must fire on exactly those.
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

    // The lenient decoder accepts it, and so must the strict check (they agree on valid history).
    ConwayBlockBody decoded = assertDoesNotThrow(() -> ConwayBlockBody.decode(segments));
    assertEquals(2, decoded.transactions().size());
    assertDoesNotThrow(() -> StrictBlockVectorCheck.inspect(segments));
  }

  // ────── proof (a1): witness vector SHORTER than body vector — the b == w guard ──────

  @Test
  void firesWhenWitnessVectorIsShorterThanBodyVector() {
    // 2 bodies, 1 witness. The lenient decoder substitutes an empty witness set for the missing
    // tail (ConwayBlockBody: EMPTY_WITNESS_SET_BYTES) and accepts; the node rejects (b=2 != w=1).
    List<byte[]> segments = List.of(bodies(2), witnesses(1), auxSet(new int[0]), invalidSet());

    ConwayBlockBody decoded = assertDoesNotThrow(() -> ConwayBlockBody.decode(segments));
    assertEquals(2, decoded.transactions().size(), "lenient accepts, filling the missing witness");

    CborException fired =
        assertThrows(CborException.class, () -> StrictBlockVectorCheck.inspect(segments));
    assertEquals(true, fired.getMessage().contains("witness"), fired.getMessage());
  }

  // ────── proof (a2): an aux-data index == body count (out of [0, b)) ──────

  @Test
  void firesWhenAuxIndexEqualsBodyCount() {
    // 1 body, 1 witness (b == w, so cardinality is fine), but aux index {1} == b — out of [0,1).
    // The lenient decoder never consults index 1 (it only asks auxByIndex.get(0)), so it accepts;
    // the node rejects ("Some Auxiliarydata index is not in the range: 0 .. 0").
    List<byte[]> segments = List.of(bodies(1), witnesses(1), auxSet(new int[] {1}), invalidSet());

    assertDoesNotThrow(() -> ConwayBlockBody.decode(segments));
    assertThrows(CborException.class, () -> StrictBlockVectorCheck.inspect(segments));
  }

  // ────── proof (a3): an invalid-transaction index out of [0, b) ──────

  @Test
  void firesWhenInvalidIndexIsOutOfRange() {
    // 1 body, 1 witness, invalid index {1} == b — out of [0,1). The lenient decoder only ever asks
    // invalid.contains(0), so it accepts; the node rejects ("Some IsValid index is not in range").
    List<byte[]> segments = List.of(bodies(1), witnesses(1), auxSet(new int[0]), invalidSet(1));

    assertDoesNotThrow(() -> ConwayBlockBody.decode(segments));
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
                    + "01 81 82 4100 1a000dbba0"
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
