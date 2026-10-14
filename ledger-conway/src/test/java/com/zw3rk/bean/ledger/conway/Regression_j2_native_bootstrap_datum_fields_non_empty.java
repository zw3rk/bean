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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.MIN_BODY;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.tx;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * J2: from Conway a native-script, bootstrap-witness or datum field (witness-set key 1, 2 or 4)
 * that is present is not empty. A7 closed keys 0, 3, 6 and 7.
 *
 * <p><b>The rules</b>, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs}:
 *
 * <ul>
 *   <li>key 1, {@code nativeScriptsDecoder} ({@code :689-705}): from decoder version 9 {@code
 *       decodeNonEmptyList} below 12 and {@code noDuplicateNonEmptySetAsMapDecoderAnn} from it;
 *       below 9 {@code decodeList};
 *   <li>key 2, {@code setOrListWitsDecoder} ({@code :629-635, :644, :664-672}): from decoder
 *       version 9 {@code addrWitsSetDecoder} ({@code :616-627}), a non-empty list; below 9 {@code
 *       decodeList};
 *   <li>key 4, the {@code TxDatsRaw} reader ({@code :337-356}): from decoder version 9 {@code
 *       decodeNonEmptyList} below 12 and {@code noDuplicatesDatsDecoder} from it; below 9 {@code
 *       decodeList}.
 * </ul>
 *
 * {@code decodeNonEmptyList} fails with {@code "Empty list found, expected non-empty"} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:545-551}). The tag the
 * relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same rules ({@code TxWits.hs:329-348,
 * :610-625, :628-648, :663-679}; {@code Decoder.hs:520-526}).
 *
 * <p>Before the fix bean read an empty field of these three keys as an absent one at every protocol
 * version. Hand-built inputs.
 */
final class Regression_j2_native_bootstrap_datum_fields_non_empty {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {key: value}}. */
  private static byte[] wits(int key, byte[] value) {
    return cat(hex("a1"), new byte[] {(byte) key}, value);
  }

  private static List<byte[]> segments(byte[] witnessSet) {
    return List.of(cat(hex("81"), MIN_BODY), cat(hex("81"), witnessSet), hex("a0"), hex("80"));
  }

  /** The three spellings of an empty list a set field takes. */
  private static final byte[][] EMPTY = {hex("80"), hex("d9010280"), hex("9fff")};

  private static final int[] KEYS = {1, 2, 4};

  @Test
  void aPresentEmptyFieldIsRefusedFromConway() {
    for (int key : KEYS) {
      for (byte[] empty : EMPTY) {
        byte[] ws = wits(key, empty);
        String what = "key " + key + " " + HEX.formatHex(empty);
        for (int major : new int[] {9, 10, 11, 12}) {
          assertThrows(
              RuntimeException.class,
              () -> ConwayTx.decodeWitnessSet(ws, major),
              what + " @" + major);
          assertThrows(
              RuntimeException.class,
              () -> ConwayTx.decodeTransaction(tx(MIN_BODY, ws, hex("f6")), major),
              what + " on the wire @" + major);
        }
        assertThrows(
            RuntimeException.class, () -> ConwayBlockBody.decode(segments(ws)), what + " (block)");
      }
    }
  }

  /** Below decoder version 9 the field is {@code decodeList}: empty is legal, in a block too. */
  @Test
  void aPresentEmptyFieldIsReadBeforeConway() {
    for (int key : KEYS) {
      for (byte[] empty : new byte[][] {hex("80"), hex("9fff")}) { // no set tag before Conway
        byte[] ws = wits(key, empty);
        String what = "key " + key + " " + HEX.formatHex(empty);
        WitnessSet decoded = assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(ws, 8), what);
        assertTrue(decoded.nativeScripts().isEmpty(), what);
        assertTrue(decoded.bootstrapWitnesses().isEmpty(), what);
        assertTrue(decoded.plutusDatums().isEmpty(), what);
        assertTrue(
            ConwayBlockBody.decode(segments(ws), true).transactions().get(0).decoded(),
            what + " (pre-Conway block)");
      }
    }
  }

  /** {@code [0, keyhash]}: a native script that requires one key. */
  private static final byte[] NATIVE_SCRIPT = cat(hex("8200"), bstr(filled(28, 0x31)));

  /** {@code [vkey, signature, chain code, attributes]}. */
  private static final byte[] BOOTSTRAP_WITNESS =
      cat(
          hex("84"),
          bstr(filled(32, 0x41)),
          bstr(filled(64, 0x42)),
          bstr(filled(32, 0x43)),
          bstr(hex("a0")));

  /** The valid neighbours: one element in the field, at every version. */
  @Test
  void aNonEmptyFieldDecodesAtEveryVersion() {
    byte[] natives = wits(1, cat(hex("81"), NATIVE_SCRIPT));
    byte[] bootstraps = wits(2, cat(hex("81"), BOOTSTRAP_WITNESS));
    byte[] datums = wits(4, cat(hex("81"), hex("00")));
    for (int major : new int[] {8, 9, 11, 12}) {
      assertEquals(1, ConwayTx.decodeWitnessSet(natives, major).nativeScripts().size());
      WitnessSet withBootstrap = ConwayTx.decodeWitnessSet(bootstraps, major);
      assertEquals(1, withBootstrap.bootstrapWitnesses().size());
      assertTrue(withBootstrap.bootstrapWitnessesPresent());
      assertEquals(1, ConwayTx.decodeWitnessSet(datums, major).plutusDatums().size());
    }
    for (byte[] ws : new byte[][] {natives, bootstraps, datums}) {
      assertTrue(ConwayBlockBody.decode(segments(ws)).transactions().get(0).decoded());
    }
    // An absent field is not an empty one.
    assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(hex("a0"), 9));
  }
}
