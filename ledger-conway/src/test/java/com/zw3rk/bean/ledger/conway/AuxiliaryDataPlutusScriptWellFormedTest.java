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

import static com.zw3rk.bean.ledger.conway.NdcWellFormedFixture.V1;
import static com.zw3rk.bean.ledger.conway.NdcWellFormedFixture.V2;
import static com.zw3rk.bean.ledger.conway.NdcWellFormedFixture.V3;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import org.junit.jupiter.api.Test;

/**
 * CN4: a Plutus script in the {@code #6.259} auxiliary data (keys 2-5) must deserialise, or the
 * transaction fails UTXOW {@code InvalidMetadata} ({@code validateTxAuxData} runs {@code
 * isValidScript} over every auxiliary script: {@code Alonzo/TxAuxData.hs:363-372}, turned into
 * {@code InvalidMetadata} at {@code Shelley/Rules/Utxow.hs:453}).
 */
final class AuxiliaryDataPlutusScriptWellFormedTest {

  private static byte[] aux(int key, byte[] script) {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(key)
        .writeArrayHeader(1)
        .writeBytes(script)
        .toByteArray();
  }

  private static byte[] body(byte[] aux) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(7)
        .writeBytes(Blake2b.hash256(aux))
        .toByteArray();
  }

  /** (+) A well-formed script of each ledger language is admitted. */
  @Test
  void aWellFormedScriptIsAdmitted() {
    assertDoesNotThrow(
        () ->
            AuxiliaryDataRules.requireAuxiliaryData(
                body(aux(2, NdcWellFormedFixture.good(V1).cbor())),
                aux(2, NdcWellFormedFixture.good(V1).cbor()),
                10));
    byte[] v2 = aux(3, NdcWellFormedFixture.good(V2).cbor());
    assertDoesNotThrow(() -> AuxiliaryDataRules.requireAuxiliaryData(body(v2), v2, 10));
    byte[] v3 = aux(4, NdcWellFormedFixture.good(V3).cbor());
    assertDoesNotThrow(() -> AuxiliaryDataRules.requireAuxiliaryData(body(v3), v3, 10));
  }

  /** (-) {@code 259 {2: [h'00']}} is refused as InvalidMetadata (the audit's trigger). */
  @Test
  void aMalformedScriptIsInvalidMetadata() {
    for (int key : new int[] {2, 3, 4}) {
      byte[] aux = aux(key, new byte[] {0x00});
      ValidationException e =
          assertThrows(
              ValidationException.class,
              () -> AuxiliaryDataRules.requireAuxiliaryData(body(aux), aux, 10),
              "key " + key);
      assertInstanceOf(ConwayApplyTxErr.InvalidMetadata.class, e.structuredError().orElseThrow());
    }
  }

  /** (regression CN4) the same refusal reaches the public validator entry point. */
  @Test
  void theValidatorEntryPointRefusesIt() {
    byte[] aux = aux(2, new byte[] {0x00});
    assertThrows(
        ValidationException.class, () -> LedgerValidator.requireAuxiliaryData(body(aux), aux, 10));
  }
}
