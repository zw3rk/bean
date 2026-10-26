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
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CBOR6-1: from protocol version 12 the witness-set decoder tightens three checks ({@code
 * cardano-ledger-505fa722}): duplicate native scripts are rejected by script hash ({@code
 * Alonzo/TxWits.hs:700-715}), duplicate bootstrap witnesses by address root ({@code :630-658}), and
 * a non-32-byte bootstrap {@code chain_code} is refused ({@code Keys/Bootstrap.hs:79-85}). Below 12
 * the historical decoder is unchanged.
 *
 * <p>(-) cases fail before the fix (accepted at 12) and pass after; (+) cases hold on both.
 */
final class Regression_cbor6_1_pv12_witness_set_bootstrap {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {key: value}}. */
  private static byte[] wits(int key, byte[] value) {
    return cat(hex("a1"), new byte[] {(byte) key}, value);
  }

  /** {@code [0, keyhash]}: a native script that requires one key, definite framing. */
  private static final byte[] NATIVE_SCRIPT = cat(hex("8200"), bstr(filled(28, 0x31)));

  /** The same script with an indefinite-length array head. */
  private static final byte[] NATIVE_SCRIPT_INDEFINITE =
      cat(hex("9f00"), bstr(filled(28, 0x31)), hex("ff"));

  /** {@code [vkey, signature, chain code, attributes]} with a 32-byte chain code. */
  private static byte[] bootstrapWitness(byte fill) {
    return cat(
        hex("84"),
        bstr(filled(32, fill)),
        bstr(filled(64, 0x42)),
        bstr(filled(32, 0x43)),
        bstr(hex("a0")));
  }

  /** As above with a short chain code. */
  private static final byte[] BOOTSTRAP_SHORT_CHAIN =
      cat(
          hex("84"),
          bstr(filled(32, 0x41)),
          bstr(filled(64, 0x42)),
          bstr(filled(31, 0x43)),
          bstr(hex("a0")));

  /** (-) A native script held twice is refused from PV 12. */
  @Test
  void duplicateNativeScriptRefusedAtPv12() {
    byte[] ws = wits(1, cat(hex("82"), NATIVE_SCRIPT, NATIVE_SCRIPT));
    CborException refused =
        assertThrows(CborException.class, () -> ConwayTx.decodeWitnessSet(ws, 12));
    assertTrue(refused.getMessage().contains("duplicate native_script"), refused.getMessage());
    for (int major : new int[] {9, 10, 11}) {
      assertEquals(2, ConwayTx.decodeWitnessSet(ws, major).nativeScripts().size(), "PV " + major);
    }
  }

  /** (-) Mixed definite/indefinite framing of one script is still one element at PV 12. */
  @Test
  void duplicateNativeScriptMixedFramingRefusedAtPv12() {
    byte[] ws = wits(1, cat(hex("82"), NATIVE_SCRIPT, NATIVE_SCRIPT_INDEFINITE));
    CborException refused =
        assertThrows(CborException.class, () -> ConwayTx.decodeWitnessSet(ws, 12));
    assertTrue(refused.getMessage().contains("duplicate native_script"), refused.getMessage());
    // A single indefinitely-framed script still decodes (the framing itself is legal).
    byte[] single = wits(1, cat(hex("81"), NATIVE_SCRIPT_INDEFINITE));
    for (int major : new int[] {9, 11, 12}) {
      assertEquals(
          1, ConwayTx.decodeWitnessSet(single, major).nativeScripts().size(), "PV " + major);
    }
  }

  /** (-) Two bootstrap witnesses with the same address root are refused from PV 12. */
  @Test
  void duplicateBootstrapRootRefusedAtPv12() {
    byte[] bw = bootstrapWitness((byte) 0x41);
    byte[] ws = wits(2, cat(hex("82"), bw, bw));
    CborException refused =
        assertThrows(CborException.class, () -> ConwayTx.decodeWitnessSet(ws, 12));
    assertTrue(
        refused.getMessage().contains("duplicate bootstrap_witness address root"),
        refused.getMessage());
    for (int major : new int[] {9, 10, 11}) {
      WitnessSet decoded = ConwayTx.decodeWitnessSet(ws, major);
      assertEquals(2, decoded.bootstrapWitnesses().size(), "PV " + major);
      assertTrue(decoded.bootstrapWitnessesPresent(), "PV " + major);
    }
  }

  /** (+) Two bootstrap witnesses with different roots decode at PV 12. */
  @Test
  void distinctBootstrapRootsDecodeAtPv12() {
    byte[] ws =
        wits(2, cat(hex("82"), bootstrapWitness((byte) 0x41), bootstrapWitness((byte) 0x44)));
    WitnessSet decoded = assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(ws, 12));
    assertEquals(2, decoded.bootstrapWitnesses().size());
    assertTrue(decoded.bootstrapWitnessesPresent());
  }

  /** (-) A non-32-byte chain code is refused from PV 12 and kept below it. */
  @Test
  void shortChainCodeRefusedAtPv12() {
    byte[] ws = wits(2, cat(hex("81"), BOOTSTRAP_SHORT_CHAIN));
    CborException refused =
        assertThrows(CborException.class, () -> ConwayTx.decodeWitnessSet(ws, 12));
    assertTrue(refused.getMessage().contains("chain_code must be 32 bytes"), refused.getMessage());
    for (int major : new int[] {9, 10, 11}) {
      assertEquals(
          1, ConwayTx.decodeWitnessSet(ws, major).bootstrapWitnesses().size(), "PV " + major);
    }
  }

  /** (-) Duplicate plutus_data items (key 4) with the same datum hash are refused from PV 12. */
  @Test
  void duplicatePlutusDataRefusedAtPv12() {
    byte[] datumA = hex("182a"); // int 42
    byte[] datumB = hex("182b"); // int 43
    byte[] dupWs = wits(4, cat(hex("82"), datumA, datumA));
    CborException refused =
        assertThrows(CborException.class, () -> ConwayTx.decodeWitnessSet(dupWs, 12));
    assertTrue(refused.getMessage().contains("duplicate plutus_data hash"), refused.getMessage());
    for (int major : new int[] {9, 10, 11}) {
      assertEquals(2, ConwayTx.decodeWitnessSet(dupWs, major).plutusDatums().size(), "PV " + major);
    }
    byte[] distinctWs = wits(4, cat(hex("82"), datumA, datumB));
    assertEquals(2, ConwayTx.decodeWitnessSet(distinctWs, 12).plutusDatums().size());
  }
}
