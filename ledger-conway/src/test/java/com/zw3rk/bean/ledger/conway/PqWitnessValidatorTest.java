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
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Transaction vkey-witness gate behind {@link PqConfig#active()}: enabled networks
 * accept CIP-0206 witnesses of every signature scheme and refuse classical Ed25519
 * witnesses; disabled networks refuse PQ objects and leave classical witnesses to
 * the unchanged Ed25519 pass. Witness decoding is context-free (ConwayTx).
 */
final class PqWitnessValidatorTest {

  private static final byte[] TX_ID = new byte[32];

  static {
    for (int i = 0; i < TX_ID.length; i++) {
      TX_ID[i] = (byte) (i + 1);
    }
  }

  private static PqConfig enabled() {
    byte[] seed = new byte[32];
    seed[0] = 7;
    return new PqConfig(true, seed, PqAlgId.SUM6_KES_FN_DSA_512, false);
  }

  private static byte[] seed(int n, byte fill) {
    byte[] seed = new byte[n];
    java.util.Arrays.fill(seed, fill);
    return seed;
  }

  private static WitnessSet.VkeyWitness pqWitness(PqAlgId alg, byte[] seed, byte[] txId) {
    return new WitnessSet.VkeyWitness(
        PqSignatures.publicKeyObject(alg, seed), PqSignatures.signObject(alg, seed, txId));
  }

  @Test
  void allSignatureSchemesVerifyWhenEnabled() {
    PqConfig cfg = enabled();
    List<WitnessSet.VkeyWitness> witnesses =
        List.of(
            pqWitness(PqAlgId.ML_DSA_44, seed(32, (byte) 1), TX_ID),
            pqWitness(PqAlgId.ML_DSA_65, seed(32, (byte) 2), TX_ID),
            pqWitness(PqAlgId.ML_DSA_87, seed(32, (byte) 3), TX_ID),
            pqWitness(PqAlgId.SLH_DSA_SHA2_128S, seed(48, (byte) 4), TX_ID),
            pqWitness(PqAlgId.FN_DSA_512, seed(32, (byte) 5), TX_ID));
    assertDoesNotThrow(
        () -> PqWitnessValidator.validate(TX_ID, new WitnessSet(witnesses), cfg));
  }

  @Test
  void tamperedSignatureIsRefusedWhenEnabled() {
    WitnessSet.VkeyWitness good = pqWitness(PqAlgId.ML_DSA_44, seed(32, (byte) 9), TX_ID);
    byte[] badSig = good.signature().clone();
    badSig[badSig.length - 1] ^= 1;
    WitnessSet ws =
        new WitnessSet(List.of(new WitnessSet.VkeyWitness(good.vkey(), badSig)));
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> PqWitnessValidator.validate(TX_ID, ws, enabled()));
    assertTrue(e.getMessage().contains("invalid vkey signature"), e.getMessage());
  }

  @Test
  void signatureOverWrongTxIdIsRefusedWhenEnabled() {
    byte[] otherTx = TX_ID.clone();
    otherTx[0] ^= 1;
    WitnessSet ws =
        new WitnessSet(List.of(pqWitness(PqAlgId.FN_DSA_512, seed(32, (byte) 6), otherTx)));
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> PqWitnessValidator.validate(TX_ID, ws, enabled()));
    assertTrue(e.getMessage().contains("invalid vkey signature"), e.getMessage());
  }

  @Test
  void classicalWitnessIsLegacyRejectedWhenEnabled() {
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(new byte[32], new byte[64])));
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> PqWitnessValidator.validate(TX_ID, ws, enabled()));
    assertTrue(
        e.getMessage().contains(PqConfig.ERR_LEGACY_REJECTED.getMessage()), e.getMessage());
  }

  @Test
  void pqWitnessIsNotEnabledRejectedWhenDisabled() {
    WitnessSet ws =
        new WitnessSet(List.of(pqWitness(PqAlgId.ML_DSA_44, seed(32, (byte) 11), TX_ID)));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> PqWitnessValidator.validate(TX_ID, ws, PqConfig.disabled()));
    assertTrue(
        e.getMessage().contains(PqConfig.ERR_NOT_ENABLED.getMessage()), e.getMessage());
    // A null config reads as disabled, identically.
    assertThrows(
        ValidationException.class, () -> PqWitnessValidator.validate(TX_ID, ws, null));
  }

  @Test
  void classicalWitnessPassesTheGateWhenDisabled() {
    // The gate alone does not verify Ed25519 (Witnessing.invalidVkeys owns that,
    // unchanged); a classical-shaped witness is not refused by the PQ gate.
    WitnessSet ws =
        new WitnessSet(List.of(new WitnessSet.VkeyWitness(new byte[32], new byte[64])));
    assertDoesNotThrow(
        () -> PqWitnessValidator.validate(TX_ID, ws, PqConfig.disabled()));
  }

  @Test
  void bootstrapWitnessIsLegacyRejectedWhenEnabled() {
    WitnessSet.BootstrapWitness.Valid valid =
        new WitnessSet.BootstrapWitness.Valid(
            new byte[32], new byte[64], new byte[32], new byte[0]);
    WitnessSet full =
        new WitnessSet(
            List.of(pqWitness(PqAlgId.ML_DSA_44, seed(32, (byte) 13), TX_ID)),
            List.<WitnessSet.BootstrapWitness>of(valid),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> PqWitnessValidator.validate(TX_ID, full, enabled()));
    assertTrue(e.getMessage().contains("bootstrap witness rejected"), e.getMessage());
  }

  @Test
  void keyHashIsBlake2b224OfTheCarriedVkeyBytes() {
    WitnessSet.VkeyWitness pq = pqWitness(PqAlgId.ML_DSA_44, seed(32, (byte) 21), TX_ID);
    assertArrayEquals(Blake2b.hash224(pq.vkey()), PqWitnessValidator.keyHash(pq.vkey()));
    // The witness set's present-key hashes (Witnessing) agree for PQ objects unchanged.
    assertTrue(
        Witnessing.presentKeyHashes(new WitnessSet(List.of(pq)))
            .contains(com.zw3rk.bean.crypto.BytesKey.of(Blake2b.hash224(pq.vkey()))));
  }

  @Test
  void pqWitnessRoundTripsThroughTheContextFreeDecoder() {
    WitnessSet.VkeyWitness pq = pqWitness(PqAlgId.FN_DSA_512, seed(32, (byte) 31), TX_ID);
    CborWriter w = new CborWriter();
    w.writeMapHeader(1).writeUInt(0);
    w.writeArrayHeader(1).writeArrayHeader(2).writeBytes(pq.vkey()).writeBytes(pq.signature());
    WitnessSet decoded = ConwayTx.decodeWitnessSet(w.toByteArray(), 9);
    assertEquals(1, decoded.vkeyWitnesses().size());
    assertArrayEquals(pq.vkey(), decoded.vkeyWitnesses().get(0).vkey());
    assertArrayEquals(pq.signature(), decoded.vkeyWitnesses().get(0).signature());
    assertDoesNotThrow(() -> PqWitnessValidator.validate(TX_ID, decoded, enabled()));
  }

  @Test
  void garbageSizedWitnessFieldIsRefusedAtDecode() {
    CborWriter w = new CborWriter();
    w.writeMapHeader(1).writeUInt(0);
    w.writeArrayHeader(1).writeArrayHeader(2).writeBytes(new byte[31]).writeBytes(new byte[64]);
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeWitnessSet(w.toByteArray(), 9));
  }
}
