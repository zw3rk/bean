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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * T1: the metadata rule refuses auxiliary data that is not auxiliary data, and a metadatum that
 * holds a token no metadatum has. It used to return normally for both, so a tag around a byte
 * string hid the string from the 64-byte bound.
 *
 * <p><b>The rules</b>, cardano-ledger {@code a8202cd7f3}:
 *
 * <ul>
 *   <li>{@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:302-313} — {@code
 *       decodeTxAuxDataByTokenType}: a map, a list or a tag; any other token is {@code fail "Failed
 *       to decode AlonzoTxAuxData"};
 *   <li>{@code :221-227, :258-260} — the tag form is {@code assertTag 259} / {@code TagD 259} over
 *       a sparse keyed map: another tag, or another item under the tag, fails;
 *   <li>{@code libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:154-220} — {@code
 *       decodeMetadatum}: an integer of major type 0 or 1, a byte string, a text string, a list or
 *       a map; {@code _ -> decodeError ("Unsupported token type …")} ({@code :219}). A tag (a
 *       bignum included), a simple value and a float are unsupported.
 * </ul>
 *
 * <p>The tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same three rules
 * ({@code Alonzo/TxAuxData.hs:237-248, :220-223}; {@code Metadata.hs:124-183}, the default arm at
 * {@code :183}).
 *
 * <p>The size bound itself is unchanged. Hand-built inputs.
 */
final class Regression_t1_metadata_rule_refuses_what_is_not_metadata {

  /** {@code #6.259({0: {0: metadatum}})}. */
  private static byte[] alonzo(byte[] metadatum) {
    return cat(hex("d90103a100a100"), metadatum);
  }

  /** The Shelley form {@code {0: metadatum}}. */
  private static byte[] shelley(byte[] metadatum) {
    return cat(hex("a100"), metadatum);
  }

  /** The Allegra form {@code [{0: metadatum}, []]}. */
  private static byte[] allegra(byte[] metadatum) {
    return cat(hex("82a100"), metadatum, hex("80"));
  }

  private static final byte[] BYTES_65 = bstr(new byte[65]);
  private static final byte[] BYTES_64 = bstr(new byte[64]);

  /** Auxiliary data no decoder reads as auxiliary data. */
  private static Map<String, byte[]> notAuxiliaryData() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put("tag 24 over a byte string", cat(hex("d818"), bstr(new byte[1])));
    m.put("tag 258 over a metadata map", cat(hex("d90102a100a10000")));
    m.put("tag 259 over a list", hex("d9010380"));
    m.put("tag 259 over a byte string", cat(hex("d90103"), BYTES_65));
    m.put("an unsigned integer", hex("00"));
    m.put("a byte string", BYTES_65);
    m.put("a text string", hex("6161"));
    m.put("null", hex("f6"));
    m.put("true", hex("f5"));
    return m;
  }

  /** Tokens no metadatum has. */
  private static Map<String, byte[]> notAMetadatum() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put("a tag over 65 bytes", cat(hex("d818"), BYTES_65));
    m.put("a tag over one byte", cat(hex("d818"), bstr(new byte[1])));
    m.put("a positive bignum", hex("c24101"));
    m.put("a negative bignum", hex("c34101"));
    m.put("null", hex("f6"));
    m.put("true", hex("f5"));
    m.put("undefined", hex("f7"));
    m.put("a double", hex("fb3ff0000000000000"));
    m.put("a tag inside a list", cat(hex("82" + "00"), hex("d818"), BYTES_65));
    m.put("a tag as a map key", cat(hex("a1"), hex("d818"), BYTES_65, hex("00")));
    m.put("a tag as a map value", cat(hex("a1" + "00"), hex("d818"), BYTES_65));
    m.put("a tag inside an indefinite list", cat(hex("9f"), hex("d818"), BYTES_65, hex("ff")));
    return m;
  }

  @Test
  void auxiliaryDataOfAnotherShapeIsRefused() {
    notAuxiliaryData()
        .forEach(
            (what, aux) ->
                assertThrows(
                    IllegalStateException.class, () -> ConwayTx.requireValidMetadata(aux), what));
  }

  @Test
  void aMetadatumHoldingAnUnsupportedTokenIsRefusedInEveryForm() {
    notAMetadatum()
        .forEach(
            (what, metadatum) -> {
              for (byte[] aux :
                  new byte[][] {alonzo(metadatum), shelley(metadatum), allegra(metadatum)}) {
                assertThrows(
                    IllegalStateException.class, () -> ConwayTx.requireValidMetadata(aux), what);
              }
            });
  }

  /** The rule as the validator applies it: the hash matches, and the item is still refused. */
  @Test
  void theValidatorRefusesItWhenTheHashMatches() {
    for (byte[] aux :
        new byte[][] {
          alonzo(cat(hex("d818"), BYTES_65)),
          cat(hex("d818"), bstr(new byte[1])),
          cat(hex("d90103"), BYTES_65)
        }) {
      byte[] body = ConwayCborDatasetWrappers.bodyWith(7, bstr(Blake2b.hash256(aux)));
      assertThrows(
          ValidationException.class, () -> LedgerValidator.requireAuxiliaryData(body, aux, 9));
    }
  }

  /** The valid neighbours: every metadatum kind, in every form of auxiliary data. */
  @Test
  void legalMetadataStillPasses() {
    Map<String, byte[]> legal = new LinkedHashMap<>();
    legal.put("64 bytes", BYTES_64);
    legal.put("64 bytes of text", cat(hex("7840"), "a".repeat(64).getBytes()));
    legal.put("the largest unsigned integer", hex("1bffffffffffffffff"));
    legal.put("the smallest negative integer", hex("3bffffffffffffffff"));
    legal.put("a nested list and map", cat(hex("82" + "a1" + "00"), BYTES_64, hex("8201" + "20")));
    legal.put("an indefinite list", cat(hex("9f"), BYTES_64, hex("00ff")));
    legal.put("an indefinite map", cat(hex("bf" + "00"), BYTES_64, hex("ff")));
    legal.put("chunked bytes", cat(hex("5f"), bstr(new byte[32]), bstr(new byte[32]), hex("ff")));
    legal.forEach(
        (what, metadatum) -> {
          for (byte[] aux :
              new byte[][] {alonzo(metadatum), shelley(metadatum), allegra(metadatum)}) {
            assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(aux), what);
            byte[] body = ConwayCborDatasetWrappers.bodyWith(7, bstr(Blake2b.hash256(aux)));
            assertDoesNotThrow(() -> LedgerValidator.requireAuxiliaryData(body, aux, 9), what);
          }
        });
    // The scripts of the tag form are not metadata: a script of any size, and no metadata at all.
    byte[] scriptsOnly = cat(hex("d90103a2" + "0180" + "0281"), bstr(new byte[200]));
    assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(scriptsOnly));
    assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(hex("d90103a0")));
    assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(hex("a0")));
    assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(hex("82a080")));
    assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(null), "no auxiliary data");
  }

  /** The bound the rule always had still holds, with and without the new refusals around it. */
  @Test
  void theSizeBoundIsUnchanged() {
    for (byte[] aux : new byte[][] {alonzo(BYTES_65), shelley(BYTES_65), allegra(BYTES_65)}) {
      assertThrows(IllegalStateException.class, () -> ConwayTx.requireValidMetadata(aux));
    }
  }
}
