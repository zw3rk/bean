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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/** ADR-09: TxOut and auxiliary-data strictness is exact and remains owner-gated. */
final class StrictAdr09WireValidationTest {

  private record Vector(String name, byte[] body, byte[] auxiliaryData) {}

  @Test
  void gateRemainsDefaultOffForAnOutputTheStrictNodeGrammarRejects() {
    assertTrue(!StrictWireValidation.enforcementConfigured());
    // HC2: this vector was a repeated address key, which the primary output decoder now refuses at
    // every decoder version, as both upstream engines do (Coders.hs:565-571, Decoder.hs:1267-1276);
    // see duplicateTxOutKeysAreRefusedWithTheGateOff. Its successor, a bad bootstrap CRC, became
    // the decoder's too (HC2 residual), and so has this one, a pointer whose slot is wider than 32
    // bits: F4 (owner decision 2026-11-16) decodes a Conway output's address at version 9
    // (decodePtr, no trailing bytes; see Regression_f4_post_conway_output_address_decodes_at_
    // version_9).
    // No output vector is left that only the gate rejects (probed with the gate off: this one, the
    // bad CRC, an indefinite-length address and the four auxiliary-data vectors below are all
    // refused by the decoder), so the old "admitted with the gate off" assertion cannot hold any
    // more. The default posture is still observable: with the gate off the decoder answers, with
    // the gate on the strict grammar answers first.
    byte[] widePointer = shelleyAddress();
    widePointer[0] = 0x41;
    widePointer = Arrays.copyOf(widePointer, 29 + 7);
    System.arraycopy(
        new byte[] {(byte) 0x90, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0, 0, 0},
        0,
        widePointer,
        29,
        7);
    byte[] wide =
        standalone(body(output(field(0, bytes(widePointer)), field(1, uint(1))), null), null);

    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Mempool.Rejected byDecoder = assertInstanceOf(Mempool.Rejected.class, mempool.admit(wide));
    assertTrue(byDecoder.reason().contains("does not decode"), byDecoder.reason());
    assertFalse(byDecoder.reason().contains("strict wire validation"), byDecoder.reason());
    assertEquals(0, mempool.size());

    Mempool strict = Mempool.witnessesValid(1 << 20);
    strict.setStrictWireEnforce(true);
    Mempool.Rejected byGate = assertInstanceOf(Mempool.Rejected.class, strict.admit(wide));
    assertTrue(byGate.reason().contains("strict wire validation"), byGate.reason());
  }

  /** HC2: a repeated TxOut field key is refused by the decoder itself, with the gate off. */
  @Test
  void duplicateTxOutKeysAreRefusedWithTheGateOff() {
    assertTrue(!StrictWireValidation.enforcementConfigured());
    byte[] address = shelleyAddress();
    for (byte[] output :
        List.of(
            output(field(0, bytes(address)), field(0, bytes(address)), field(1, uint(1))),
            output(field(0, bytes(address)), field(1, uint(1)), field(1, uint(2))))) {
      Mempool mempool = Mempool.witnessesValid(1 << 20);
      Mempool.Rejected rejected =
          assertInstanceOf(
              Mempool.Rejected.class, mempool.admit(standalone(body(output, null), null)));
      assertTrue(rejected.reason().contains("duplicate transaction_output key"), rejected.reason());
      assertEquals(0, mempool.size());
    }
  }

  @Test
  void malformedOutputFieldsAndAddressesRejectAtSubmissionAndBlockSeams() {
    byte[] address = shelleyAddress();
    List<Vector> vectors =
        List.of(
            new Vector("missing address", body(output(field(1, uint(1))), null), null),
            new Vector(
                "duplicate address",
                body(
                    output(field(0, bytes(address)), field(0, bytes(address)), field(1, uint(1))),
                    null),
                null),
            new Vector("missing value", body(output(field(0, bytes(address))), null), null),
            new Vector(
                "duplicate value",
                body(output(field(0, bytes(address)), field(1, uint(1)), field(1, uint(2))), null),
                null),
            new Vector(
                "empty address",
                body(output(field(0, bytes(new byte[0])), field(1, uint(1))), null),
                null),
            new Vector(
                "short address",
                body(output(field(0, bytes(new byte[] {0x60})), field(1, uint(1))), null),
                null),
            new Vector(
                "bad bootstrap crc",
                body(output(field(0, bytes(badBootstrapAddress())), field(1, uint(1))), null),
                null));

    vectors.forEach(StrictAdr09WireValidationTest::assertRejectedAtBothSeams);
  }

  @Test
  void malformedAuxiliaryDataRejectsAtSubmissionAndBlockSeams() {
    byte[] output = validOutput(shelleyAddress());
    byte[] invalidShape = uint(1);
    byte[] invalidTag = new CborWriter().writeTag(258).writeMapHeader(0).toByteArray();
    byte[] trailingField =
        new CborWriter()
            .writeArrayHeader(3)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .writeUInt(0)
            .toByteArray();
    byte[] invalidUtf8 =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(1)
            .writeEncoded(new byte[] {0x61, (byte) 0x80})
            .toByteArray();
    byte[] validAux = metadataAuxiliaryData();
    List<Vector> vectors =
        List.of(
            withAuxiliaryData("invalid auxiliary shape", output, invalidShape),
            withAuxiliaryData("invalid auxiliary tag", output, invalidTag),
            withAuxiliaryData("trailing auxiliary field", output, trailingField),
            withAuxiliaryData("invalid metadata UTF-8", output, invalidUtf8),
            new Vector("auxiliary hash mismatch", body(output, new byte[32]), validAux));

    vectors.forEach(StrictAdr09WireValidationTest::assertRejectedAtBothSeams);
  }

  @Test
  void validShelleyBootstrapAndNonMinimalIntegerOutputsStayLive() {
    byte[] nonMinimal =
        output(
            field(new byte[] {0x18, 0x00}, bytes(shelleyAddress())),
            field(1, new byte[] {0x18, 0x01}));

    assertAcceptedAtBothSeams(
        new Vector("Shelley", body(validOutput(shelleyAddress()), null), null));
    assertAcceptedAtBothSeams(
        new Vector("bootstrap", body(validOutput(bootstrapAddress()), null), null));
    assertAcceptedAtBothSeams(
        new Vector("upstream-legal non-minimal integer", body(nonMinimal, null), null));
  }

  @Test
  void validMetadataNativeAndPlutusAuxiliaryDataStayLive() {
    byte[] output = validOutput(shelleyAddress());

    assertAcceptedAtBothSeams(withAuxiliaryData("metadata", output, metadataAuxiliaryData()));
    assertAcceptedAtBothSeams(withAuxiliaryData("native scripts", output, nativeAuxiliaryData()));
    assertAcceptedAtBothSeams(withAuxiliaryData("Plutus scripts", output, plutusAuxiliaryData()));
  }

  private static void assertRejectedAtBothSeams(Vector vector) {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setStrictWireEnforce(true);

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(standalone(vector.body(), vector.auxiliaryData())),
            vector.name());
    assertTrue(
        rejected.reason().contains("strict wire validation"),
        vector.name() + ": " + rejected.reason());
    assertEquals(0, mempool.size(), vector.name());
    assertThrows(
        CborException.class,
        () -> StrictWireValidation.enforceBlock(block(vector.body(), vector.auxiliaryData()), true),
        vector.name());
  }

  private static void assertAcceptedAtBothSeams(Vector vector) {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setStrictWireEnforce(true);

    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(standalone(vector.body(), vector.auxiliaryData())),
        vector.name());
    assertDoesNotThrow(
        () -> StrictWireValidation.enforceBlock(block(vector.body(), vector.auxiliaryData()), true),
        vector.name());
  }

  private static Vector withAuxiliaryData(String name, byte[] output, byte[] auxiliaryData) {
    return new Vector(name, body(output, Blake2b.hash256(auxiliaryData)), auxiliaryData);
  }

  private static byte[] body(byte[] output, byte[] auxiliaryDataHash) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(auxiliaryDataHash == null ? 3 : 4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(0);
    if (auxiliaryDataHash != null) {
      writer.writeUInt(7).writeBytes(auxiliaryDataHash);
    }
    return writer.toByteArray();
  }

  private static byte[] standalone(byte[] body, byte[] auxiliaryData) {
    CborWriter writer =
        new CborWriter().writeArrayHeader(4).writeEncoded(body).writeMapHeader(0).writeBool(true);
    return (auxiliaryData == null ? writer.writeNull() : writer.writeEncoded(auxiliaryData))
        .toByteArray();
  }

  private static List<byte[]> block(byte[] body, byte[] auxiliaryData) {
    byte[] bodies = new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();
    byte[] witnesses = new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray();
    CborWriter auxiliarySet = new CborWriter().writeMapHeader(auxiliaryData == null ? 0 : 1);
    if (auxiliaryData != null) {
      auxiliarySet.writeUInt(0).writeEncoded(auxiliaryData);
    }
    byte[] invalid = new CborWriter().writeArrayHeader(0).toByteArray();
    return List.of(bodies, witnesses, auxiliarySet.toByteArray(), invalid);
  }

  private static byte[] validOutput(byte[] address) {
    return output(field(0, bytes(address)), field(1, uint(1)));
  }

  private static byte[] output(byte[]... fields) {
    CborWriter writer = new CborWriter().writeMapHeader(fields.length);
    for (byte[] field : fields) {
      writer.writeEncoded(field);
    }
    return writer.toByteArray();
  }

  private static byte[] field(long key, byte[] value) {
    return field(uint(key), value);
  }

  private static byte[] field(byte[] encodedKey, byte[] value) {
    byte[] field = Arrays.copyOf(encodedKey, encodedKey.length + value.length);
    System.arraycopy(value, 0, field, encodedKey.length, value.length);
    return field;
  }

  private static byte[] uint(long value) {
    return new CborWriter().writeUInt(value).toByteArray();
  }

  private static byte[] bytes(byte[] value) {
    return new CborWriter().writeBytes(value).toByteArray();
  }

  private static byte[] shelleyAddress() {
    byte[] address = new byte[29];
    address[0] = 0x61;
    return address;
  }

  private static byte[] bootstrapAddress() {
    byte[] protectedBody =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(new byte[28])
            .writeMapHeader(0)
            .writeUInt(0)
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(protectedBody);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(protectedBody)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  private static byte[] badBootstrapAddress() {
    byte[] address = bootstrapAddress();
    address[address.length - 1] ^= 1;
    return address;
  }

  private static byte[] metadataAuxiliaryData() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeText("ok")
        .writeInt(-1)
        .toByteArray();
  }

  private static byte[] nativeAuxiliaryData() {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(new byte[28])
        .toByteArray();
  }

  private static byte[] plutusAuxiliaryData() {
    CborWriter writer = new CborWriter().writeTag(259).writeMapHeader(3);
    for (int language = 2; language <= 4; language++) {
      writer.writeUInt(language).writeArrayHeader(1).writeBytes(new byte[] {(byte) language});
    }
    return writer.toByteArray();
  }
}
