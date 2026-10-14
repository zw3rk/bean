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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * X16: a bootstrap witness that does not decode fails the witness set, and so the transaction and
 * the block that holds it. It is not kept as a value for a later rule to judge.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:109-113}: {@code decodeRecordNamed
 * "BootstrapWitness" (const 4) $ BootstrapWitness <$> decCBOR <*> decCBOR <*> decCBOR <*> decCBOR}:
 * a record of exactly four fields, a verification key (32 bytes), a signature (64 bytes), a chain
 * code and the attributes, the last two byte strings. A witness set that holds one the decoder
 * fails does not decode, and a block body is decoded whole ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:221-230}). The tag the relays
 * run, {@code cardano-ledger-conway-1.22.1.0}, has the same rule ({@code Keys/Bootstrap.hs:85-88},
 * {@code Alonzo/BlockBody/Internal.hs:218-227}). The owner ruled on 2026-10-13 that every
 * transaction decode error refuses the block.
 *
 * <p>Before the fix the reader kept such an item as {@code BootstrapWitness.Malformed}; with the
 * default posture the transaction was applied unless it spent a Byron input. Hand-built inputs.
 */
final class Regression_x16_bootstrap_witness_that_does_not_decode {

  private static final byte[] VKEY = bstr(filled(32, 0x11));
  private static final byte[] SIGNATURE = bstr(filled(64, 0x21));
  private static final byte[] CHAIN_CODE = bstr(filled(32, 0x31));
  private static final byte[] ATTRIBUTES = bstr(hex("a0"));

  /** {@code {2: [witness]}}. */
  private static byte[] wits(byte[] witness) {
    return cat(hex("a10281"), witness);
  }

  private static List<byte[]> segments(byte[] witnessSet) {
    return List.of(cat(hex("81"), MIN_BODY), cat(hex("81"), witnessSet), hex("a0"), hex("80"));
  }

  private static Map<String, byte[]> undecodable() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put("not a record", hex("00"));
    m.put("three fields", cat(hex("83"), VKEY, SIGNATURE, CHAIN_CODE));
    m.put("five fields", cat(hex("85"), VKEY, SIGNATURE, CHAIN_CODE, ATTRIBUTES, hex("00")));
    m.put(
        "an indefinite record with an excess term",
        cat(hex("9f"), VKEY, SIGNATURE, CHAIN_CODE, ATTRIBUTES, hex("00ff")));
    m.put(
        "a 31-byte key", cat(hex("84"), bstr(filled(31, 0x11)), SIGNATURE, CHAIN_CODE, ATTRIBUTES));
    m.put(
        "a 63-byte signature",
        cat(hex("84"), VKEY, bstr(filled(63, 0x21)), CHAIN_CODE, ATTRIBUTES));
    m.put("a chain code that is not bytes", cat(hex("84"), VKEY, SIGNATURE, hex("00"), ATTRIBUTES));
    m.put("attributes that are not bytes", cat(hex("84"), VKEY, SIGNATURE, CHAIN_CODE, hex("a0")));
    return m;
  }

  @Test
  void theWitnessSetDoesNotDecode() {
    undecodable()
        .forEach(
            (what, witness) -> {
              for (int major : new int[] {8, 9, 11, 12}) {
                assertThrows(
                    RuntimeException.class,
                    () -> ConwayTx.decodeWitnessSet(wits(witness), major),
                    what + " @" + major);
              }
            });
  }

  @Test
  void theBlockAndTheWireTransactionAreRefused() {
    undecodable()
        .forEach(
            (what, witness) -> {
              byte[] ws = wits(witness);
              assertThrows(
                  RuntimeException.class,
                  () -> ConwayBlockBody.decode(segments(ws)),
                  what + " (Conway block)");
              assertThrows(
                  RuntimeException.class,
                  () -> ConwayBlockBody.decode(segments(ws), true),
                  what + " (pre-Conway block)");
              for (int major : new int[] {9, 11, 12}) {
                assertThrows(
                    RuntimeException.class,
                    () -> ConwayTx.decodeTransaction(tx(MIN_BODY, ws, hex("f6")), major),
                    what + " (wire @" + major + ")");
              }
            });
  }

  /** The valid neighbours: the four-field record in either spelling, at every version. */
  @Test
  void aWellFormedBootstrapWitnessDecodes() {
    byte[] definite = cat(hex("84"), VKEY, SIGNATURE, CHAIN_CODE, ATTRIBUTES);
    byte[] indefinite = cat(hex("9f"), VKEY, SIGNATURE, CHAIN_CODE, ATTRIBUTES, hex("ff"));
    for (byte[] witness : new byte[][] {definite, indefinite}) {
      for (int major : new int[] {8, 9, 11, 12}) {
        WitnessSet decoded = ConwayTx.decodeWitnessSet(wits(witness), major);
        assertEquals(1, decoded.bootstrapWitnesses().size());
        WitnessSet.BootstrapWitness.Valid valid =
            assertInstanceOf(
                WitnessSet.BootstrapWitness.Valid.class, decoded.bootstrapWitnesses().get(0));
        assertArrayEquals(filled(32, 0x11), valid.vkey());
        assertArrayEquals(filled(64, 0x21), valid.signature());
        assertArrayEquals(filled(32, 0x31), valid.chainCode());
      }
      assertTrue(ConwayBlockBody.decode(segments(wits(witness))).transactions().get(0).decoded());
      assertTrue(
          ConwayBlockBody.decode(segments(wits(witness)), true).transactions().get(0).decoded());
    }
  }

  /** Below decoder version 12 a chain code is a byte string of any length, as before. */
  @Test
  void aChainCodeOfAnotherLengthStillDecodesBelowVersion12() {
    byte[] witness = cat(hex("84"), VKEY, SIGNATURE, bstr(filled(4, 0x31)), ATTRIBUTES);
    for (int major : new int[] {8, 9, 11}) {
      assertInstanceOf(
          WitnessSet.BootstrapWitness.Valid.class,
          ConwayTx.decodeWitnessSet(wits(witness), major).bootstrapWitnesses().get(0));
    }
  }
}
