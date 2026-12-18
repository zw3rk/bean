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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The IOG-profile arm of the transaction vkey-witness gate: raw ML-DSA-44 witnesses (1,312-byte
 * key, 2,420-byte signature, key hash = Blake2b-224 of the raw key) verify under an IOG
 * config; classical Ed25519 witnesses and CIP-0206 objects are refused as legacy there, raw
 * witnesses are refused under the Dingo profile, and {@code ConwayTx} decode accepts the raw
 * sizes only while the IOG decode arm is set.
 */
final class PqWitnessValidatorIogTest {

  private static final byte[] TX_ID = new byte[32];

  static {
    for (int i = 0; i < TX_ID.length; i++) {
      TX_ID[i] = (byte) (i + 1);
    }
  }

  @AfterEach
  void disarmDecode() {
    PqWitnessValidator.armIogDecode(false);
  }

  private static byte[] seed(byte fill) {
    byte[] seed = new byte[32];
    Arrays.fill(seed, fill);
    return seed;
  }

  private static PqConfig iog() {
    return PqConfig.iogEnabled(seed((byte) 0x51), 0);
  }

  private static PqConfig dingo() {
    return new PqConfig(true, seed((byte) 0x51), PqAlgId.SUM6_KES_FN_DSA_512, false);
  }

  private static WitnessSet.VkeyWitness rawIogWitness(byte fill, byte[] txId) {
    byte[] s = seed(fill);
    return new WitnessSet.VkeyWitness(
        PqSignatures.publicKey(PqAlgId.ML_DSA_44, s),
        PqSignatures.sign(PqAlgId.ML_DSA_44, s, txId));
  }

  @Test
  void rawMlDsa44WitnessVerifiesUnderIog() {
    WitnessSet.VkeyWitness witness = rawIogWitness((byte) 3, TX_ID);
    assertEquals(1312, witness.vkey().length);
    assertEquals(2420, witness.signature().length);
    assertDoesNotThrow(
        () -> PqWitnessValidator.validate(TX_ID, new WitnessSet(List.of(witness)), iog()));
    // The credential a raw witness provides is Blake2b-224 of the raw key bytes.
    assertArrayEquals(Blake2b.hash224(witness.vkey()), PqWitnessValidator.keyHash(witness.vkey()));
  }

  @Test
  void tamperedRawSignatureRefusedUnderIog() {
    WitnessSet.VkeyWitness good = rawIogWitness((byte) 4, TX_ID);
    byte[] badSig = good.signature().clone();
    badSig[0] ^= 1;
    WitnessSet ws = new WitnessSet(List.of(new WitnessSet.VkeyWitness(good.vkey(), badSig)));
    ValidationException e =
        assertThrows(ValidationException.class, () -> PqWitnessValidator.validate(TX_ID, ws, iog()));
    assertTrue(e.getMessage().contains("invalid vkey signature"), e.getMessage());
  }

  @Test
  void classicalWitnessLegacyRejectedUnderIog() {
    WitnessSet ws = new WitnessSet(List.of(new WitnessSet.VkeyWitness(new byte[32], new byte[64])));
    ValidationException e =
        assertThrows(ValidationException.class, () -> PqWitnessValidator.validate(TX_ID, ws, iog()));
    assertTrue(
        e.getMessage().contains(PqConfig.ERR_LEGACY_REJECTED.getMessage()), e.getMessage());
  }

  @Test
  void cip0206ObjectWitnessLegacyRejectedUnderIog() {
    byte[] s = seed((byte) 5);
    WitnessSet.VkeyWitness objectWitness =
        new WitnessSet.VkeyWitness(
            PqSignatures.publicKeyObject(PqAlgId.ML_DSA_44, s),
            PqSignatures.signObject(PqAlgId.ML_DSA_44, s, TX_ID));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> PqWitnessValidator.validate(TX_ID, new WitnessSet(List.of(objectWitness)), iog()));
    assertTrue(
        e.getMessage().contains(PqConfig.ERR_LEGACY_REJECTED.getMessage()), e.getMessage());
  }

  @Test
  void rawWitnessRejectedUnderDingoAndClassicalConfigs() {
    WitnessSet ws = new WitnessSet(List.of(rawIogWitness((byte) 6, TX_ID)));
    ValidationException dingoRefusal =
        assertThrows(ValidationException.class, () -> PqWitnessValidator.validate(TX_ID, ws, dingo()));
    assertTrue(
        dingoRefusal.getMessage().contains(PqConfig.ERR_LEGACY_REJECTED.getMessage()),
        dingoRefusal.getMessage());
    // Under a disabled config the raw pair is not a CIP-0206 object, so the classical pass
    // owns it (Ed25519 verification will refuse it there); the PQ gate must not throw the
    // not-enabled refusal for a non-object witness.
    assertDoesNotThrow(() -> PqWitnessValidator.validate(TX_ID, ws, PqConfig.disabled()));
  }

  @Test
  void decodeAcceptsRawSizesOnlyWhenArmed() {
    WitnessSet.VkeyWitness witness = rawIogWitness((byte) 7, TX_ID);
    byte[] witnessSetCbor =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(witness.vkey())
            .writeBytes(witness.signature())
            .toByteArray();

    // Disarmed (every classical/Dingo process): the decoder refuses the raw sizes, exactly as
    // before the IOG profile existed.
    assertThrows(
        RuntimeException.class, () -> ConwayTx.decodeWitnessSet(witnessSetCbor, 11));

    PqWitnessValidator.armIogDecode(true);
    WitnessSet decoded = ConwayTx.decodeWitnessSet(witnessSetCbor, 11);
    assertEquals(1, decoded.vkeyWitnesses().size());
    assertArrayEquals(witness.vkey(), decoded.vkeyWitnesses().get(0).vkey());
    assertArrayEquals(witness.signature(), decoded.vkeyWitnesses().get(0).signature());
    assertDoesNotThrow(() -> PqWitnessValidator.validate(TX_ID, decoded, iog()));
  }
}
