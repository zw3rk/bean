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
package com.zw3rk.bean.testkit;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.zip.CRC32;

/**
 * Output addresses for test fixtures that upstream's {@code fromCborBothAddr} can read. A decoded
 * transaction output refuses an address that decoder refuses (cardano-ledger {@code a8202cd7f3},
 * {@code Cardano/Ledger/Address.hs} {@code decodeAddrStateLenientT}), so a fixture that only needs
 * "some output address" builds a well-formed one here rather than 29 bytes of an arbitrary byte.
 */
public final class TestAddresses {

  private TestAddresses() {}

  /**
   * A 29-byte enterprise address with a key payment credential, header {@code 0x6N} where {@code N}
   * is the low nibble of {@code fill} (the network nibble the old {@code filled(29, fill)} header
   * carried, so a fixture keeps its network), followed by 28 bytes of {@code fill}: its payment
   * credential is the {@code fill} hash the old fixtures carried in bytes 1..28.
   */
  public static byte[] enterprise(int fill) {
    byte[] address = new byte[29];
    Arrays.fill(address, (byte) fill);
    address[0] = (byte) (0x60 | (fill & 0x0f));
    return address;
  }

  /**
   * A well-formed Byron (bootstrap) address whose 28-byte root is {@code fill}, type 0, on the
   * testnet (network magic attribute 1) when {@code testnet}, else on mainnet. Spending one needs
   * no vkey witness (a bootstrap witness is judged only when that gate is on), so it stands in for
   * the fixtures' "output with no payment credential" now that a Shelley header always carries one.
   */
  public static byte[] byron(int fill, boolean testnet) {
    ByteArrayOutputStream payload = new ByteArrayOutputStream();
    payload.write(0x83); // [root, attributes, type]
    payload.write(0x58); // bstr, one-byte length
    payload.write(28);
    for (int i = 0; i < 28; i++) {
      payload.write(fill);
    }
    if (testnet) {
      payload.writeBytes(new byte[] {(byte) 0xa1, 0x02, 0x41, 0x01}); // {2: h'01'}
    } else {
      payload.write(0xa0); // {}
    }
    payload.write(0x00); // address type 0: public key
    byte[] body = payload.toByteArray();
    CRC32 crc = new CRC32();
    crc.update(body);
    long checksum = crc.getValue();
    ByteArrayOutputStream address = new ByteArrayOutputStream();
    address.writeBytes(new byte[] {(byte) 0x82, (byte) 0xd8, 0x18, 0x58, (byte) body.length});
    address.writeBytes(body);
    address.write(0x1a);
    for (int shift = 24; shift >= 0; shift -= 8) {
      address.write((int) (checksum >>> shift) & 0xff);
    }
    return address.toByteArray();
  }

  /**
   * 29 bytes of {@code b}: what the fixtures' {@code filled(29, b)} was. Only for a header the
   * tests mean literally (a network nibble, a deliberately odd one).
   */
  public static byte[] uniform(int b) {
    byte[] address = new byte[29];
    Arrays.fill(address, (byte) b);
    return address;
  }

  /**
   * The fixtures' "output with no payment credential": header {@code 0x80}, neither a Shelley nor a
   * Byron address. The output decoder leaves a header with an unused bit to the ledger's output
   * address rule (see {@code ConwayOutputCodec#requireDecodableAddress}), so a decoded output
   * carrying it is spendable with no witness, which the mempool fixtures that chain a child onto an
   * output need. No Shelley or Byron address is witness-free.
   */
  public static byte[] noCredential() {
    return uniform(0x80);
  }
}
