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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

final class ByronGenesisUtxoCrcEncodingTest {
  @Test
  void redeemAddressUsesMinimalCrcAndHashesCanonicalBytes() {
    byte[] key =
        HexFormat.of().parseHex("0000000000000000000000000000000000000000000000000000000000010ddf");
    byte[] address = ByronGenesisUtxo.redeemAddress(key);
    CborReader reader = new CborReader(MemorySegment.ofArray(address));
    assertEquals(2, reader.readArrayHeader());
    byte[] payload = reader.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
    CRC32 crc = new CRC32();
    crc.update(payload);
    assertEquals(6256, crc.getValue());
    assertArrayEquals(
        HexFormat.of().parseHex("191870"),
        Arrays.copyOfRange(address, (int) reader.position(), address.length));
    assertEquals(6256, reader.readUInt());
    assertEquals(0, reader.remaining());
    assertArrayEquals(address, ByronAddress.decode(address).encode());
    assertArrayEquals(Blake2b.hash256(address), ByronGenesisUtxo.redeemTxId(key));
  }
}
