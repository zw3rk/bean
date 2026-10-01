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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * D-ENV-CONWAYTX (WS71, owner decision 2026-10-01: match upstream). The standalone transaction
 * envelope is read the way cardano-ledger {@code a8202cd7f3} reads it, and the mempool stores it
 * the way upstream re-encodes it.
 *
 * <p>Upstream decode: {@code decodeRecordNamed "AlonzoTx" fst} with the flag present iff {@code
 * peekTokenType} is {@code TypeBool}, record size 4 with the flag and 3 without ({@code
 * Alonzo/Tx.hs:537-553}). A definite header must equal that size ({@code matchSize}, {@code
 * Decoder.hs:655-657}, {@code :1358-1365}); an indefinite one must end on the break ({@code
 * Decoder.hs:690-698}).
 *
 * <p>Upstream encode: {@code encCBOR = toCBORForMempoolSubmission} ({@code Alonzo/Tx.hs:489-513})
 * is {@code Rec AlonzoTx} over four fields, so {@code encodeListLen 4} ({@code
 * Encoding/Coders.hs:199}); the body, witness and aux parts re-emit their memoized bytes ({@code
 * MemoBytes/Internal.hs:167-168}). The GenTx wire form is {@code wrapCBORinCBOR toCBOR tx}
 * (consensus {@code Shelley/Ledger/Mempool.hs:259}). The fee size is {@code
 * toCBORForSizeComputation} = {@code encodeListLen 3 <> body <> wits <> aux/null} ({@code
 * Alonzo/Tx.hs:432-443}), independent of the envelope.
 *
 * <p>V8: the reader used the declared count only to decide {@code n >= 4}, so a definite {@code
 * 85}/{@code 82} header was accepted and its bytes relayed verbatim. C3: the mempool stored and
 * relayed the submitted envelope verbatim on a Conway chain.
 */
final class Regression_d_env_conwaytx_match_upstream {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * A real 3-element Dijkstra standalone tx from cardano-cli 11.0.0.0 (magic-164) — the vector of
   * {@code Regression_120_dijkstra_tx_native_shape_on_admission}. Its witness signs its body, so
   * {@link Mempool#witnessesValid} admits it.
   */
  private static final byte[] REAL =
      HEX.parseHex(
          "83a300d901028182582001c5d93d0d819cc846211e0503e562014ae8458be55c07a78145e7da6d416a8d00018282581d60835d206be661f51cb7c108b054b7a5b7726c97ef65e7672eb5f0f46c1a3b9aca0082581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d53630439791b00000002186978e0021a0007a120a100d90102818258200d709d9e78c2b40d6be3c21247098e1bb99dbb5238b70981b8aaaa9a0edc33105840fb57b9a852d00b9d94908873d11e13fde98441784698fadf9004ddc5cd6f9bcf7fd99e0aa2302152639e591d2ed5855ea7ba9244efea940c058dcd720189d10ef6");

  private static final ConwayTx.DecodedTransaction PARTS = ConwayTx.decodeTransaction(REAL);
  private static final String B = HEX.formatHex(PARTS.rawBody());
  private static final String W = HEX.formatHex(PARTS.rawWitnessSet());

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  /** S1-S4 of reports/ENV-SECURITY.md: the four shapes upstream accepts for one transaction. */
  private static Map<String, byte[]> acceptedShapes() {
    Map<String, byte[]> shapes = new LinkedHashMap<>();
    shapes.put("S1 84 B W true null", cat("84", B, W, "f5", "f6"));
    shapes.put("S2 83 B W null", cat("83", B, W, "f6"));
    shapes.put("S3 9f B W true null ff", cat("9f", B, W, "f5", "f6", "ff"));
    shapes.put("S4 9f B W null ff", cat("9f", B, W, "f6", "ff"));
    return shapes;
  }

  /** Upstream {@code toCBORForMempoolSubmission} for Conway: {@code [body, wits, true, null]}. */
  private static final byte[] CONWAY_CANONICAL = cat("84", B, W, "f5", "f6");

  /** Upstream {@code toCBORForMempoolSubmission} for Dijkstra ({@code OmitC} drops the flag). */
  private static final byte[] DIJKSTRA_CANONICAL = cat("83", B, W, "f6");

  private static long feeSize(Mempool.Tx tx) {
    return new ConwayBlockBody.BlockTransaction(
            tx.transaction(),
            tx.rawBody(),
            tx.witnessSet(),
            tx.rawWitnessSet(),
            tx.rawAuxiliaryData(),
            tx.valid())
        .size();
  }

  private static String reason(Mempool.Result result) {
    return result instanceof Mempool.Rejected r ? r.reason() : result.toString();
  }

  // ---- V8: a definite header must match the record size ------------------------------------

  @Test
  void v8_aDefiniteHeaderThatOverDeclaresTheRecordIsRejected() {
    // 85 B W true null: four items under a header of five. Upstream reads four fields and fails
    // matchSize 5 /= 4. Bean read the items positionally and accepted it.
    byte[] s10 = cat("85", B, W, "f5", "f6");
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeTransaction(s10), "S10 decode");
    Mempool.Result result = Mempool.witnessesValid(4 << 20).admit(s10);
    assertInstanceOf(Mempool.Rejected.class, result, "S10 must be refused at admission");
  }

  @Test
  void v8_aDefiniteHeaderThatUnderDeclaresTheRecordIsRejected() {
    // 82 B W null: three items under a header of two. Upstream: matchSize 2 /= 3.
    byte[] s11 = cat("82", B, W, "f6");
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeTransaction(s11), "S11 decode");
    Mempool.Result result = Mempool.witnessesValid(4 << 20).admit(s11);
    assertInstanceOf(Mempool.Rejected.class, result, "S11 must be refused at admission");
  }

  // ---- C6 (+): S1-S4 are one transaction with one stored, relayed form ----------------------

  @Test
  void c6_s1ToS4AreAdmittedOnAConwayTipAsTheSameCanonicalTransaction() {
    for (Map.Entry<String, byte[]> shape : acceptedShapes().entrySet()) {
      Mempool mempool = Mempool.witnessesValid(4 << 20);
      Mempool.Result result = mempool.admit(shape.getValue());
      assertInstanceOf(Mempool.Accepted.class, result, shape.getKey() + ": " + reason(result));
      Mempool.Tx held = mempool.snapshot().get(0);
      assertAll(
          shape.getKey(),
          () ->
              assertArrayEquals(
                  ConwayTx.txId(PARTS.rawBody()),
                  held.transaction().txId(),
                  "the txid is Blake2b-256 of the verbatim body"),
          () ->
              assertArrayEquals(
                  CONWAY_CANONICAL,
                  held.standaloneCbor().orElseThrow(),
                  "stored and relayed as upstream re-encodes a Conway tx"),
          () ->
              assertEquals(CONWAY_CANONICAL.length, held.size(), "Tx.size is the canonical length"),
          () ->
              assertEquals(
                  DIJKSTRA_CANONICAL.length,
                  feeSize(held),
                  "the fee size is the 3-element form, the same for every shape"));
    }
  }

  @Test
  void c6_s1ToS4AreAdmittedOnADijkstraTipAsTheSameCanonicalTransaction() {
    for (Map.Entry<String, byte[]> shape : acceptedShapes().entrySet()) {
      Mempool mempool = Mempool.witnessesValid(4 << 20);
      mempool.setDijkstraTip(() -> true);
      Mempool.Result result = mempool.admit(shape.getValue());
      assertInstanceOf(Mempool.Accepted.class, result, shape.getKey() + ": " + reason(result));
      Mempool.Tx held = mempool.snapshot().get(0);
      assertAll(
          shape.getKey(),
          () -> assertArrayEquals(ConwayTx.txId(PARTS.rawBody()), held.transaction().txId()),
          () ->
              assertArrayEquals(
                  DIJKSTRA_CANONICAL,
                  held.standaloneCbor().orElseThrow(),
                  "stored and relayed as upstream re-encodes a Dijkstra tx"),
          () -> assertEquals(DIJKSTRA_CANONICAL.length, held.size()),
          () -> assertEquals(DIJKSTRA_CANONICAL.length, feeSize(held)));
    }
  }

  @Test
  void c6_aNonMinimalHeaderIsStoredCanonical() {
    // S13: 98 04 is a non-minimal "array of 4". cborg accepts it; upstream re-encodes it to 84.
    byte[] s13 = cat("9804", B, W, "f5", "f6");
    Mempool mempool = Mempool.witnessesValid(4 << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(s13));
    Mempool.Tx held = mempool.snapshot().get(0);
    assertArrayEquals(CONWAY_CANONICAL, held.standaloneCbor().orElseThrow());
    assertEquals(CONWAY_CANONICAL.length, held.size());
  }

  @Test
  void c6_aDuplicateSubmissionInAnotherShapeKeepsTheCanonicalBytes() {
    // The first variant no longer decides the relayed bytes: every variant stores the same form.
    Mempool mempool = Mempool.witnessesValid(4 << 20);
    for (byte[] shape : acceptedShapes().values()) {
      mempool.admit(shape);
    }
    assertEquals(1, mempool.size(), "four shapes of one tx are one held tx");
    assertArrayEquals(CONWAY_CANONICAL, mempool.snapshot().get(0).standaloneCbor().orElseThrow());
  }

  // ---- C6 (-): S5 on Conway is valid=false and is refused -----------------------------------

  @Test
  void c6_anIndefiniteEnvelopeWithIsValidFalseDecodesInvalidAndIsRefusedAtAdmission() {
    // S5 9f B W false null ff. Conway decodes it with IsValid False (Alonzo/Tx.hs:545-549); bean's
    // mempool refuses every is_valid=false submission (M-ISVALID), whatever the envelope.
    byte[] s5 = cat("9f", B, W, "f4", "f6", "ff");
    ConwayTx.DecodedTransaction d = ConwayTx.decodeTransaction(s5);
    assertFalse(d.valid(), "the flag is read by token, not by count");
    Mempool.Result result = Mempool.witnessesValid(4 << 20).admit(s5);
    assertInstanceOf(Mempool.Rejected.class, result);
    assertTrue(reason(result).contains("is_valid=false"), reason(result));
  }

  // ---- C3.4: a held tx is re-canonicalized when the mempool is rebuilt ----------------------

  @Test
  void c6_aHeldTransactionIsReCanonicalizedForTheEraAtTheHardFork() {
    // Upstream re-encodes held mempool txs in the new era at the hard fork
    // (translateEraThroughCBOR,
    // Dijkstra/Translation.hs). Bean's full rebuild re-decodes them (readd) and must also store the
    // Dijkstra form, so a held Conway-shaped tx never reaches a Dijkstra peer as 4 elements.
    Mempool mempool = Mempool.witnessesValid(4 << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(CONWAY_CANONICAL));
    assertArrayEquals(CONWAY_CANONICAL, mempool.snapshot().get(0).standaloneCbor().orElseThrow());

    mempool.setDijkstraTip(() -> true);
    mempool.revalidate();

    assertEquals(1, mempool.size(), "the tx survives the rebuild");
    Mempool.Tx held = mempool.snapshot().get(0);
    assertArrayEquals(DIJKSTRA_CANONICAL, held.standaloneCbor().orElseThrow());
    assertEquals(DIJKSTRA_CANONICAL.length, held.size());
  }

  /** The canonical forms are built from the verbatim parts: a sanity pin on the vectors. */
  @Test
  void theCanonicalVectorsAreTheUpstreamEncodings() {
    assertArrayEquals(REAL, DIJKSTRA_CANONICAL, "the cli vector is already the Dijkstra form");
    byte[] conway =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(PARTS.rawBody())
            .writeEncoded(PARTS.rawWitnessSet())
            .writeBool(true)
            .writeNull()
            .toByteArray();
    assertArrayEquals(conway, CONWAY_CANONICAL);
  }
}
