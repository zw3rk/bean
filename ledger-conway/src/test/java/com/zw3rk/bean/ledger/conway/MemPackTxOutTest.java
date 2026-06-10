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
