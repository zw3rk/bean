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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.crypto.pq.PqSum6Kes;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.PqWitnessValidator;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Dijkstra transactions share Conway's witness-set decode, so the PQ witness gate
 * applies identically: a CIP-0206 witness decodes context-freely at the Dijkstra
 * decoder version and verifies only while PQ is enabled.
 */
final class PqDijkstraWitnessTest {

  private static final byte[] TX_ID = new byte[32];

  static {
    TX_ID[0] = 0x2a;
  }

  private static byte[] seed32(byte fill) {
    byte[] seed = new byte[32];
    java.util.Arrays.fill(seed, fill);
    return seed;
  }

  private static PqConfig enabled() {
    return new PqConfig(true, seed32((byte) 9), PqAlgId.SUM6_KES_FN_DSA_512, false);
  }

  private static byte[] witnessSetCbor(byte[] vkey, byte[] sig) {
    CborWriter w = new CborWriter();
    w.writeMapHeader(1).writeUInt(0);
    w.writeArrayHeader(1).writeArrayHeader(2).writeBytes(vkey).writeBytes(sig);
    return w.toByteArray();
  }

  @Test
  void pqWitnessDecodesAndVerifiesAtTheDijkstraDecoderVersion() {
    byte[] seed = seed32((byte) 0x71);
    byte[] pkObj = PqSignatures.publicKeyObject(PqAlgId.ML_DSA_65, seed);
    byte[] sigObj = PqSignatures.signObject(PqAlgId.ML_DSA_65, seed, TX_ID);
    WitnessSet decoded =
        ConwayTx.decodeWitnessSet(witnessSetCbor(pkObj, sigObj), 12);
    assertEquals(1, decoded.vkeyWitnesses().size());
    assertArrayEquals(pkObj, decoded.vkeyWitnesses().get(0).vkey());
    assertDoesNotThrow(
        () -> PqWitnessValidator.validate(TX_ID, decoded, enabled()));
  }

  @Test
  void pqWitnessIsRefusedWhilePqOffAtTheDijkstraVersionToo() {
    byte[] seed = seed32((byte) 0x72);
    byte[] pkObj = PqSignatures.publicKeyObject(PqAlgId.FN_DSA_512, seed);
    byte[] sigObj = PqSignatures.signObject(PqAlgId.FN_DSA_512, seed, TX_ID);
    WitnessSet decoded =
        ConwayTx.decodeWitnessSet(witnessSetCbor(pkObj, sigObj), 12);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> PqWitnessValidator.validate(TX_ID, decoded, PqConfig.disabled()));
    assertTrue(e.getMessage().contains("not enabled"), e.getMessage());
  }

  @Test
  void classicalWitnessIsLegacyRejectedWhilePqOn() {
    WitnessSet classical =
        new WitnessSet(List.of(new WitnessSet.VkeyWitness(new byte[32], new byte[64])));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> PqWitnessValidator.validate(TX_ID, classical, enabled()));
    assertTrue(
        e.getMessage().contains(PqConfig.ERR_LEGACY_REJECTED.getMessage()), e.getMessage());
  }

  @Test
  void kesObjectWitnessIsNotASignatureWitness() {
    // A KES signature object is not a transaction signature scheme object.
    PqSum6Kes kes = PqSum6Kes.keyGen(PqSum6Kes.Variant.PLAIN, seed32((byte) 0x73));
    byte[] kesSigObj = kes.signObject(0, TX_ID);
    byte[] slhPk = PqSignatures.publicKeyObject(PqAlgId.SLH_DSA_SHA2_128S, new byte[48]);
    WitnessSet ws =
        new WitnessSet(List.of(new WitnessSet.VkeyWitness(slhPk, kesSigObj)));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> PqWitnessValidator.validate(TX_ID, ws, enabled()));
    assertTrue(
        e.getMessage().contains(PqConfig.ERR_LEGACY_REJECTED.getMessage()), e.getMessage());
  }
}
