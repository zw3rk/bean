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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * LED11-1: a Byron output address whose attribute key 1 (the HD derivation path) is not one
 * canonical definite-length CBOR byte string read whole is malformed.
 *
 * <p>The rule, {@code Cardano/Chain/Common/AddrAttributes.hs:121-138,178-179}: key 1 is the {@code
 * HDAddressPayload}, decoded with {@code decodeFull' byronProtVer} — {@code HDAddressPayload <$>
 * decodeBytesCanonical} — so an indefinite item, a non-bytestring, a non-canonical length header or
 * trailing bytes never decodes upstream.
 *
 * <p>bean validated only attribute key 2 (the network magic) and ignored key 1: such addresses
 * decoded, and outputs paying to them were admitted.
 */
final class Regression_led11_1_byron_derivation_path_canonical_bytes {

  private static final Transaction.Input SPENT = input(0x01);
  private static final long FUNDED = 10_000_000L;

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) An indefinite-length key-1 item is rejected. */
  @Test
  void anIndefiniteDerivationPathIsRejected() {
    byte[] address = byron(attributesRaw(1, new byte[] {(byte) 0x5f, 0x41, 0x00, (byte) 0xff}));
    assertDerivationPathViolation(address);
  }

  /** (−) A non-canonical key-1 header ({@code 0x58 0x01} for one byte) is rejected. */
  @Test
  void aNonCanonicalDerivationPathHeaderIsRejected() {
    byte[] address = byron(attributesRaw(1, new byte[] {(byte) 0x58, 0x01, 0x00}));
    assertDerivationPathViolation(address);
  }

  /** (−) Trailing bytes after the key-1 byte string are rejected. */
  @Test
  void trailingBytesAfterTheDerivationPathAreRejected() {
    byte[] address = byron(attributesRaw(1, new byte[] {0x41, 0x00, 0x00}));
    assertDerivationPathViolation(address);
  }

  /** (−) An empty key-1 value is rejected. */
  @Test
  void anEmptyDerivationPathIsRejected() {
    byte[] address = byron(attributesRaw(1, new byte[] {0x40}));
    assertDerivationPathViolation(address);
  }

  /** (−) A non-bytestring key-1 item is rejected. */
  @Test
  void aNonByteStringDerivationPathIsRejected() {
    byte[] address = byron(attributesRaw(1, new byte[] {0x01}));
    assertNotNull(Addresses.outputAddressViolation(address, 11), "a uint is no derivation path");
  }

  /** (−) The ledger refuses an output paying to such an address. */
  @Test
  void theLedgerRefusesAnOutputWithABadDerivationPath() {
    byte[] address = byron(attributesRaw(1, new byte[] {(byte) 0x58, 0x01, 0x00}));
    LedgerValidator validator = validator();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(paying(address), new WitnessSet(List.of())));
    assertTrue(refused.getMessage().contains("derivation-path"), refused.getMessage());
    assertTrue(validator.contains(SPENT), "a refused transaction spends nothing");
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) Canonical definite-length key-1 byte strings decode: empty payload up to 64 bytes. */
  @Test
  void canonicalDerivationPathsAreAccepted() {
    assertNull(
        Addresses.outputAddressViolation(byron(attributes(1, path(0))), 11), "empty payload");
    assertNull(Addresses.outputAddressViolation(byron(attributes(1, path(1))), 11), "one byte");
    assertNull(
        Addresses.outputAddressViolation(byron(attributes(1, path(28))), 11), "as Daedalus made");
    assertNull(Addresses.outputAddressViolation(byron(attributes(1, path(64))), 11), "64 bytes");
  }

  /** (+) Unknown attributes and the network magic are untouched by the key-1 rule. */
  @Test
  void unknownAttributesAreAccepted() {
    assertNull(
        Addresses.outputAddressViolation(byron(attributes(3, filled(10, 0x22))), 11),
        "an unknown attribute");
    assertNull(Addresses.outputAddressViolation(byron(attributes()), 11), "no attributes");
  }

  /** (+) The ledger admits an output with a canonical derivation path. */
  @Test
  void theLedgerAdmitsAnOutputWithACanonicalDerivationPath() {
    byte[] address = byron(attributes(1, path(28)));
    LedgerValidator validator = validator();
    assertDoesNotThrow(
        () -> validator.applyTransaction(paying(address), new WitnessSet(List.of())));
    assertFalse(validator.contains(SPENT), "the output is admitted");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static void assertDerivationPathViolation(byte[] address) {
    String violation = Addresses.outputAddressViolation(address, 11);
    assertNotNull(violation, "a malformed derivation path");
    assertTrue(violation.contains("derivation-path"), violation);
  }

  /** A canonical definite-length byte string holding a {@code payload}-byte HD payload. */
  private static byte[] path(int payload) {
    return new CborWriter().writeBytes(filled(payload, 0x11)).toByteArray();
  }

  /** The CBOR attribute map of {@code key => definite-byte-string} pairs. */
  private static byte[] attributes(Object... keysAndValues) {
    CborWriter w = new CborWriter().writeMapHeader(keysAndValues.length / 2);
    for (int i = 0; i < keysAndValues.length; i += 2) {
      w.writeUInt((int) keysAndValues[i]).writeBytes((byte[]) keysAndValues[i + 1]);
    }
    return w.toByteArray();
  }

  /** The CBOR attribute map {@code {key: <rawValue>}}, the value written byte-for-byte. */
  private static byte[] attributesRaw(int key, byte[] rawValue) {
    return new CborWriter().writeMapHeader(1).writeUInt(key).writeEncoded(rawValue).toByteArray();
  }

  /** A CRC-valid Byron address: {@code [#6.24(bytes .cbor [root, attributes, 0]), crc32]}. */
  private static byte[] byron(byte[] attributes) {
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(filled(28, 0x77))
            .writeEncoded(attributes)
            .writeUInt(0)
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    // Mainnet (no key-2 attribute): the address-shape rule binds only with an expected network.
    return new LedgerValidator(utxo, new ProtocolParams(0, 0), 1);
  }

  private static Transaction paying(byte[] address) {
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(FUNDED))),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE);
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
