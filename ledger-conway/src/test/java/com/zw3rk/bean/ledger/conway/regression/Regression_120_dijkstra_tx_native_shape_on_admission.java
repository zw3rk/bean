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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (bean-index #120): a Conway {@code cardano-cli}-built transaction submitted over N2C
 * on a chain that has crossed the Conway→Dijkstra hard fork must be <em>stored and diffused in the
 * native Dijkstra 3-element shape</em>, not the Conway 4-element shape it was submitted in.
 *
 * <p>The vendored Conway {@code cardano-cli build-raw} emits the 4-element {@code [body,
 * witness_set, is_valid, auxiliary_data/null]} (top byte {@code 0x84}); Dijkstra dropped the
 * top-level {@code is_valid} bool to a 3-element {@code [body, witness_set, auxiliary_data/null]}
 * (top byte {@code 0x83}) — it moved to the block-level {@code invalid_transactions}. bean's own
 * {@code DijkstraTx.decodeTransaction} <b>rejects</b> a 4-element array outright, and so does an
 * upstream Dijkstra ledger. Diffusion already tags the tx with the live tip era arm (Dijkstra after
 * the fork), so storing the verbatim 4-element form emitted {@code [7, #6.24(4-element)]} on the
 * wire — an era-malformed tx the relay acks (txid = {@code Blake2b256(body)}, unchanged) but every
 * producer rejects, so a cert / pool-registration tx never landed on the magic-164 testnet. (Value
 * transfers slipped through only because bean previously tagged them Conway era-6 and the upstream
 * forward-translated them; cert txs do not survive that translation — the earlier, reverted #121
 * re-tagged 6→7 <em>without</em> stripping {@code is_valid}, so it regressed value txs too.)
 *
 * <p>The fix normalizes at mempool admission when the live tip is Dijkstra: the stored standalone —
 * and therefore every downstream path that serves it — becomes the native 3-element form. The body
 * is untouched, so the txid and all witnesses stay valid; only the envelope arity changes.
 */
final class Regression_120_dijkstra_tx_native_shape_on_admission {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * A real 3-element Dijkstra standalone tx built by cardano-cli 11.0.0.0 (leios-prototype,
   * magic-164), top byte {@code 0x83} — the same vector as {@code
   * Regression_dijkstra_tx_diffusion_reencode_arity}. Its body/witnesses are what the vendored
   * Conway cli would also produce; the only difference at submission is the extra {@code is_valid}
   * element the Conway envelope carries.
   */
  private static final byte[] DIJKSTRA_TX =
      HEX.parseHex(
          "83a300d901028182582001c5d93d0d819cc846211e0503e562014ae8458be55c07a78145e7da6d416a8d00018282581d60835d206be661f51cb7c108b054b7a5b7726c97ef65e7672eb5f0f46c1a3b9aca0082581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d53630439791b00000002186978e0021a0007a120a100d90102818258200d709d9e78c2b40d6be3c21247098e1bb99dbb5238b70981b8aaaa9a0edc33105840fb57b9a852d00b9d94908873d11e13fde98441784698fadf9004ddc5cd6f9bcf7fd99e0aa2302152639e591d2ed5855ea7ba9244efea940c058dcd720189d10ef6");

  /**
   * The Conway 4-element envelope for the SAME body/witnesses/aux — {@code [body, witness_set,
   * is_valid=true, auxiliary_data/null]} (top byte {@code 0x84}). This is what a Conway {@code
   * cardano-cli transaction submit} pushes over N2C.
   */
  private static byte[] conwayFourElement() {
    Mempool.Tx parts = Mempool.Tx.decode(DIJKSTRA_TX);
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(parts.rawBody())
            .writeEncoded(parts.rawWitnessSet())
            .writeBool(true);
    // The vector carries no auxiliary data (its 3rd element is null).
    w.writeNull();
    return w.toByteArray();
  }

  @Test
  void admitsConway4AsNativeDijkstra3OnDijkstraTip() {
    byte[] conway4 = conwayFourElement();
    assertEquals((byte) 0x84, conway4[0], "the submitted form is the Conway 4-element envelope");

    Mempool mempool = Mempool.witnessesValid(4 << 20);
    mempool.setDijkstraTip(() -> true); // live tip has crossed the Conway→Dijkstra fork

    Mempool.Result result = mempool.admit(conway4);
    assertInstanceOf(Mempool.Accepted.class, result, "a well-formed tx is admitted");

    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(1, held.size(), "exactly one tx is held");
    byte[] served =
        held.get(0).standaloneCbor().orElseThrow(() -> new AssertionError("must carry raw bytes"));

    // The stored/diffused form must be the native Dijkstra 3-element shape (0x83), NOT the
    // submitted
    // 4-element Conway shape (0x84) that a Dijkstra ledger rejects. This is the assertion that was
    // red before the admit-time reshape.
    assertEquals(
        (byte) 0x83,
        served[0],
        "stored tx must be the native Dijkstra 3-element shape (0x83), not 4-element (0x84)");
    assertArrayEquals(
        DIJKSTRA_TX,
        served,
        "the stored/diffused tx is byte-identical to the real 3-element Dijkstra tx");

    // The body is untouched by the reshape, so the txid (= Blake2b256(body)) is preserved: the
    // reshaped tx is the SAME transaction, just in the era-correct envelope.
    assertEquals(
        HEX.formatHex(Mempool.Tx.decode(conway4).transaction().txId()),
        HEX.formatHex(held.get(0).transaction().txId()),
        "the reshape preserves the txid (the body is unchanged)");
  }

  @Test
  void keepsConway4ByteIdenticalOnConwayTip() {
    // No Dijkstra tip wired (the default) — a Conway chain pre-fork. The submitted 4-element tx
    // must
    // be stored verbatim, so a pre-fork chain keeps diffusing the Conway shape (no regression).
    byte[] conway4 = conwayFourElement();

    Mempool mempool = Mempool.witnessesValid(4 << 20);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(conway4));
    byte[] served =
        mempool
            .snapshot()
            .get(0)
            .standaloneCbor()
            .orElseThrow(() -> new AssertionError("must carry raw bytes"));

    assertEquals((byte) 0x84, served[0], "on a Conway tip a Conway tx stays 4-element (0x84)");
    assertArrayEquals(conway4, served, "the Conway standalone CBOR is preserved byte-identical");
  }

  @Test
  void keepsDijkstra3ByteIdenticalOnDijkstraTip() {
    // A client that already submits the native 3-element form must get it stored byte-identical —
    // the reshape is idempotent (rebuilding the parts reproduces the same bytes).
    Mempool mempool = Mempool.witnessesValid(4 << 20);
    mempool.setDijkstraTip(() -> true);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(DIJKSTRA_TX));
    byte[] served =
        mempool
            .snapshot()
            .get(0)
            .standaloneCbor()
            .orElseThrow(() -> new AssertionError("must carry raw bytes"));

    assertEquals((byte) 0x83, served[0], "a native Dijkstra tx stays 3-element (0x83)");
    assertArrayEquals(DIJKSTRA_TX, served, "a 3-element submission is stored byte-identical");
  }

  @Test
  void standaloneCborDijkstraRebuildsThreeElementFromFourElement() {
    // The pure helper: rebuilding the Dijkstra shape from a 4-element Conway tx drops is_valid and
    // reproduces the 3-element form byte-for-byte.
    byte[] conway4 = conwayFourElement();
    byte[] rebuilt =
        Mempool.Tx.decode(conway4)
            .standaloneCborDijkstra()
            .orElseThrow(() -> new AssertionError("must rebuild"));
    assertTrue(rebuilt.length < conway4.length, "the 3-element form is shorter (is_valid dropped)");
    assertArrayEquals(
        DIJKSTRA_TX, rebuilt, "rebuilt Dijkstra tx is byte-identical to the real one");
  }
}
