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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * Byron address decode, validated by the embedded CRC32. The CRC covers the serialized address
 * payload (CIP-0019 Byron CDDL: {@code BYRON_ADDRESS = [#6.24(bstr <<payload>>), uint32]}), so a
 * correct decode reproduces it and a corrupted address does not — this self-validates the Base58 +
 * CBOR-structure decode against real mainnet/testnet addresses without trusting any
 * hand-transcribed byte layout.
 *
 * <p>Golden addresses: cardano-wallet Byron address-format docs (a Yoroi mainnet address with empty
 * attributes; a Daedalus testnet address carrying a derivation-path + network-magic attribute map).
 */
final class ByronAddressTest {

  // Yoroi-style mainnet address, empty attribute map, type 0.
  private static final String YOROI_MAINNET =
      "Ae2tdPwUPEZFRbyhz3cpfC2CumGzNkFBN2L42rcUc2yjQpEkxDbkPodpMAi";

  // Daedalus-style testnet address: attributes carry the (encrypted) derivation path + network
  // magic.
  private static final String DAEDALUS_TESTNET =
      "37btjrVyb4KEB2STADSsj3MYSAdj52X5FrFWpw2r7Wmj2GDzXjFRsHWuZqrw7zSkwopv8Ci3VWeg6bisU9dgJxW5hb2MZYeduNKbQJrqz3zVBsu9nT";

  @Test
  void decodesYoroiMainnetAddressWithEmptyAttributes() {
    ByronAddress a = ByronAddress.fromBase58(YOROI_MAINNET);
    assertTrue(a.crcValid(), "embedded CRC32 must match a recomputed CRC over the payload");
    assertEquals(0, a.addrType(), "public-key spending address");
    assertEquals(28, a.root().length, "address root is blake2b224(sha3_256(.)) — 28 bytes");
    assertTrue(a.attributesEmpty(), "Yoroi address carries no attributes");
  }

  @Test
  void decodesDaedalusTestnetAddressWithAttributes() {
    ByronAddress a = ByronAddress.fromBase58(DAEDALUS_TESTNET);
    assertTrue(a.crcValid());
    assertEquals(0, a.addrType());
    assertEquals(28, a.root().length);
    assertFalse(
        a.attributesEmpty(), "Daedalus address carries a derivation-path + network attr map");
  }

  @Test
  void roundTripsBase58ThenBack() {
    // Decoding then re-Base58-encoding the original CBOR must reproduce the address string exactly.
    assertEquals(YOROI_MAINNET, Base58.encode(ByronAddress.fromBase58(YOROI_MAINNET).toCbor()));
  }

  @Test
  void reEncodesComponentsToTheExactWireBytes() {
    // Rebuilding the CBOR from the decoded components (and recomputing the CRC) must reproduce the
    // original wire bytes — for both empty and non-empty attribute maps. Non-circular: the decode
    // is
    // CRC-anchored to real addresses, so matching their bytes validates the encoder against
    // reality.
    for (String s : new String[] {YOROI_MAINNET, DAEDALUS_TESTNET}) {
      ByronAddress a = ByronAddress.fromBase58(s);
      assertArrayEquals(a.toCbor(), a.encode(), s);
      assertEquals(s, a.toBase58(), s);
    }
  }

  @Test
  void rejectsCorruptedAddress() {
    // Flip one interior Base58 symbol: the payload bytes change, so the CRC32 no longer matches.
    String corrupt = YOROI_MAINNET.substring(0, 20) + "X" + YOROI_MAINNET.substring(21);
    assertThrows(IllegalArgumentException.class, () -> ByronAddress.fromBase58(corrupt));
  }

  @Test
  void rejectsNonByronCbor() {
    // A bare CBOR integer is not a 2-element Byron address envelope.
    assertThrows(IllegalArgumentException.class, () -> ByronAddress.decode(new byte[] {0x01}));
  }

  @Test
  void rejectsTrailingBytesAfterTheAddress() {
    // Trailing bytes were never checked, so they ended up in `raw`: `toCbor()` returned the
    // junk-bearing bytes while `encode()` re-serialized the clean two-element form, and the two
    // disagreed for what decode had called a valid address. An address is exactly its own bytes.
    byte[] valid = ByronAddress.fromBase58(YOROI_MAINNET).toCbor();
    byte[] withJunk = Arrays.copyOf(valid, valid.length + 1);
    withJunk[valid.length] = 0x01; // one extra CBOR item after the address
    assertThrows(IllegalArgumentException.class, () -> ByronAddress.decode(withJunk));
    // The unmodified bytes are still accepted (the check must not reject a real address).
    assertArrayEquals(valid, ByronAddress.decode(valid).toCbor());
  }

  @Test
  void rejectsTrailingBytesInsideTheTagPayload() {
    // Same class inside the tag-24 payload: junk after [root, attributes, addrType] is covered by
    // the CRC yet dropped by any re-encode.
    ByronAddress a = ByronAddress.fromBase58(YOROI_MAINNET);
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(a.root())
            .writeEncoded(a.attributesCbor())
            .writeUInt(a.addrType())
            .writeUInt(1) // junk after the 3-element payload
            .toByteArray();
    byte[] address =
        new CborWriter()
            .writeArrayHeader(2)
            .writeCborInCbor(payload)
            .writeUInt(crc32(payload)) // a CRC that matches, so only the arity/trailing check bites
            .toByteArray();
    assertThrows(IllegalArgumentException.class, () -> ByronAddress.decode(address));
  }

  private static long crc32(byte[] data) {
    CRC32 crc = new CRC32();
    crc.update(data);
    return crc.getValue();
  }
}
