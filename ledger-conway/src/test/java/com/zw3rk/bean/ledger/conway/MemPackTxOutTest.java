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

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Re-encoding a MemPack {@code TxOut} to a Conway CBOR {@code {0: address, 1: value}}. The vectors
 * are real values captured from a Preview snapshot's {@code tables} map (see
 * MithrilSnapshotLoadTest): a tag-0 enterprise output (full {@code CompactAddr}) and a tag-2
 * compact ada-only base-address output (reconstructed from the staking credential + {@code
 * Addr28Extra}).
 */
final class MemPackTxOutTest {

  private static final HexFormat HEX = HexFormat.of();

  /** A tag-0 output: {@code [00][1d = addrLen 29][29-byte enterprise addr][CompactValue]}. */
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");

  /** A tag-2 output: stake cred (01 + 28) ‖ Addr28Extra (32) ‖ coin (00 + VarLen). */
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");

  /** A real tag-1 output (datum HASH): {@code [01][addr][value]} then a 32-byte data hash. */
  private static final byte[] TAG1_DH =
      HEX.parseHex(
          "011d70c1649d5aaf546e9095318ed799e94df0c5fe2e6aa1c3e5007431ba2200"
              + "d6a7ae40b9bf1bd610bcfb528b4abb71e9c7324c15e094a29c41fe35397e633fdc52d1f4");

  /**
   * A real tag-4 output (INLINE datum): {@code [04][addr][value]} then VarLen + plutus_data CBOR.
   */
  private static final byte[] TAG4_INLINE =
      HEX.parseHex(
          "041d70bbaf8ca900440d2bf53afe3697d041392cb3cac4bc509ada17b8f8da01d8b1600148"
              + "01000000000000000c002800e3865ada8b457dcf10524e600158d6a1a15a8f3d51c117f4fbbf"
              + "6b816cfb0d04d2c8cd2e094e06e1416d9516de43f2f297d7c2070a190774667720662258"
              + "20cc54e3d1fa5cccde13ea321d7170d8f1a4c7946d2ee8389a542d1d673e714280");

  /** Read the value at the given key (asserting the key) and skip it, to reach the next entry. */
  private static void skipEntry(CborReader r, long key) {
    assertEquals(key, r.readUInt());
    r.skipValue();
  }

  @Test
  void tag1PreservesDatumHash() {
    byte[] expected =
        HEX.parseHex("b9bf1bd610bcfb528b4abb71e9c7324c15e094a29c41fe35397e633fdc52d1f4");
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG1_DH), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(3, r.readMapHeader()); // {0: addr, 1: value, 2: datum_option}
    skipEntry(r, 0);
    skipEntry(r, 1);
    assertEquals(2, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // datum_option = [0, $hash32]
    assertEquals(0, r.readUInt());
    assertArrayEquals(expected, r.readByteString().toArray(JAVA_BYTE));
  }

  @Test
  void tag4PreservesInlineDatum() {
    // The plutus_data CBOR the node returns as inlineDatumRaw (a 32-byte bytestring datum here).
    byte[] datum =
        HEX.parseHex("5820cc54e3d1fa5cccde13ea321d7170d8f1a4c7946d2ee8389a542d1d673e714280");
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG4_INLINE), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(3, r.readMapHeader());
    skipEntry(r, 0);
    skipEntry(r, 1);
    assertEquals(2, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // datum_option = [1, #6.24(bstr)]
    assertEquals(1, r.readUInt());
    assertEquals(6, r.peekMajorType()); // CBOR tag
    assertEquals(24, r.readTag());
    assertArrayEquals(datum, r.readByteString().toArray(JAVA_BYTE));
  }

  @Test
  void tag0EnterpriseReEncodesAddressAndCoinExactly() {
    MemorySegment v = MemorySegment.ofArray(TAG0);
    byte[] cbor = MemPackTxOut.toConwayTxOut(v, /* testnet */ 0);

    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readMapHeader());
    assertEquals(0, r.readUInt());
    byte[] address = r.readByteString().toArray(JAVA_BYTE);
    assertEquals(1, r.readUInt());
    long coin = r.readUInt(); // ada-only → bare uint

    // The address is the raw 29-byte enterprise CompactAddr verbatim (header 0x60 = enterprise,
    // testnet); the coin matches MaryCompactValue on the same value bytes.
    byte[] expectedAddr = Arrays.copyOfRange(TAG0, 2, 2 + 29);
    assertArrayEquals(expectedAddr, address);
    assertEquals(0x60, address[0] & 0xFF);
    long[] pos = {2 + 29};
    assertEquals(MaryCompactValue.decodeValue(v, pos).coin(), coin);
    assertTrue(coin > 0);

    // addressOf agrees with the re-encoded address (the GetUTxOByAddress filter key).
    assertArrayEquals(address, MemPackTxOut.addressOf(v, 0));
  }

  @Test
  void tag2ReconstructsValidBaseAddressAndCoin() {
    MemorySegment v = MemorySegment.ofArray(TAG2);
    byte[] cbor = MemPackTxOut.toConwayTxOut(v, /* testnet */ 0);

    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readMapHeader());
    assertEquals(0, r.readUInt());
    byte[] address = r.readByteString().toArray(JAVA_BYTE);
    assertEquals(1, r.readUInt());
    long coin = r.readUInt();

    // A 57-byte base address: header low nibble = testnet (0), not-base/Byron bits clear.
    assertEquals(57, address.length);
    assertEquals(0, address[0] & 0x0F); // network id 0 (testnet)
    assertEquals(0, address[0] & 0x80); // not Byron
    assertEquals(0, address[0] & 0x40); // is a base address
    // Staking credential tag 01 = KeyHashObj (key), so the stake-script bit must be CLEAR. The
    // MemPack Credential tag is 0=ScriptHashObj/1=KeyHashObj; reading it as 0=key set 0x20 here and
    // produced a wrong (type-2) address — a regression the live cardano-node soak caught.
    assertEquals(0, address[0] & 0x20, "key staking credential → no stake-script header bit");
    assertTrue(coin > 0);

    // The reconstructed payment credential equals the one decoded straight from the Addr28Extra,
    // which sits after the TxOut tag (1) + the staking credential's tag (1) + its 28-byte hash, so
    // the payment half of the address is exact.
    Credential payment = Addresses.fromAddr28Extra(v, 1 + 1 + 28);
    byte[] paymentHash = Arrays.copyOfRange(address, 1, 1 + 28);
    assertArrayEquals(payment.hash(), paymentHash);
    assertEquals(payment.isScript(), (address[0] & 0x10) != 0);

    assertArrayEquals(address, MemPackTxOut.addressOf(v, 0));
  }

  @Test
  void tag2ScriptStakeSetsTheStakeScriptHeaderBit() {
    // The real tag-2 fixture with its staking-credential tag flipped 01→00 = ScriptHashObj
    // (script):
    // the reconstructed address must then carry the stake-script bit (0x20, type 2).
    byte[] scriptStake = TAG2.clone();
    scriptStake[1] = 0x00;
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(scriptStake), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    r.readMapHeader();
    r.readUInt();
    byte[] address = r.readByteString().toArray(JAVA_BYTE);
    assertEquals(
        0x20, address[0] & 0x20, "script staking credential → stake-script header bit set");
    assertEquals(0, address[0] & 0x40, "still a base address");
  }

  @Test
  void rejectsUnknownTag() {
    MemorySegment v = MemorySegment.ofArray(new byte[] {0x7f, 0x00});
    assertThrows(IllegalStateException.class, () -> MemPackTxOut.toConwayTxOut(v, 0));
  }
}
