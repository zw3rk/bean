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
package com.zw3rk.bean.wallet.reg;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.wallet.reg.PoolRegistration.Metadata;
import com.zw3rk.bean.wallet.reg.PoolRegistration.Relay;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Byte-for-byte golden tests for {@link PoolRegistration}. The golden is a real {@code cardano-cli}
 * "Stake Pool Registration Certificate" text-envelope (JAVA7 on the magic-164 Musashi testnet), so
 * this pins the encoder to the reference tool's output without any external oracle (synthetic
 * ground truth — CLAUDE.md §"Synthetic ground truth").
 */
class PoolRegistrationTest {

  private static final HexFormat HEX = HexFormat.of();

  // JAVA7 pool parameters (from ~/bean/keys-leios/JAVA7 + kleioscan).
  private static final byte[] JAVA7_OPERATOR =
      HEX.parseHex("61004f0f004d2d3cca64a917daa7e1761ec1e0d42953112c08d4c99d");
  private static final byte[] JAVA7_VRF =
      HEX.parseHex("3d212643764fbe29d19a90e5eee15a5b9479445b17c9e2b176fe58b1fb7e57a4");
  private static final byte[] JAVA7_REWARD =
      HEX.parseHex("e06c9ee6b28030713fa63b3893c56ef8f666a19d59c6d213873a316f34");
  private static final byte[] JAVA7_OWNER =
      HEX.parseHex("6c9ee6b28030713fa63b3893c56ef8f666a19d59c6d213873a316f34");
  private static final byte[] JAVA7_META_HASH =
      HEX.parseHex("d712d6b71da60f840a16c8984a685855e6f35964e3140f47d81346f3296357ac");

  /**
   * The exact bytes cardano-cli wrote for JAVA7's original registration certificate: single relay
   * {@code x.zw3rkpool.com:3001}, no metadata. Reproducing this byte-for-byte proves the encoder.
   */
  private static final String CARDANO_CLI_GOLDEN =
      "8a03581c61004f0f004d2d3cca64a917daa7e1761ec1e0d42953112c08d4c99d"
          + "58203d212643764fbe29d19a90e5eee15a5b9479445b17c9e2b176fe58b1fb7e57a4"
          + "001a0a21fe80d81e820101"
          + "581de06c9ee6b28030713fa63b3893c56ef8f666a19d59c6d213873a316f34"
          + "d9010281581c6c9ee6b28030713fa63b3893c56ef8f666a19d59c6d213873a316f34"
          + "818301190bb96f782e7a7733726b706f6f6c2e636f6d"
          + "f6";

  @Test
  void reproduces_cardano_cli_certificate_byte_for_byte() {
    byte[] cert =
        PoolRegistration.cert(
            JAVA7_OPERATOR,
            JAVA7_VRF,
            0,
            170_000_000,
            1,
            1,
            JAVA7_REWARD,
            List.of(JAVA7_OWNER),
            List.of(new Relay(3001, "x.zw3rkpool.com")),
            Optional.empty());
    assertEquals(CARDANO_CLI_GOLDEN, HEX.formatHex(cert));
  }

  @Test
  void real_certificate_has_two_relays_and_metadata_anchor() {
    byte[] cert =
        PoolRegistration.cert(
            JAVA7_OPERATOR,
            JAVA7_VRF,
            0,
            170_000_000,
            1,
            1,
            JAVA7_REWARD,
            List.of(JAVA7_OWNER),
            List.of(new Relay(3003, "x.zw3rkpool.com"), new Relay(3003, "y.zw3rkpool.com")),
            Optional.of(
                new Metadata(
                    "https://raw.githubusercontent.com/angerman/aux/master/JAVA7.json",
                    JAVA7_META_HASH)));

    CborReader r = new CborReader(MemorySegment.ofArray(cert));
    assertEquals(10, r.readArrayHeader(), "pool_params is a 10-element array");
    assertEquals(3, r.readUInt(), "pool_registration tag");
    assertArrayEquals(JAVA7_OPERATOR, bytes(r), "operator");
    assertArrayEquals(JAVA7_VRF, bytes(r), "vrf");
    assertEquals(0, r.readUInt(), "pledge");
    assertEquals(170_000_000, r.readUInt(), "cost");
    assertEquals(30, r.readTag(), "margin unit_interval tag");
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt());
    assertEquals(1, r.readUInt());
    assertArrayEquals(JAVA7_REWARD, bytes(r), "reward account");
    assertEquals(258, r.readTag(), "pool_owners set tag");
    assertEquals(1, r.readArrayHeader(), "one owner");
    assertArrayEquals(JAVA7_OWNER, bytes(r), "owner");
    assertEquals(2, r.readArrayHeader(), "two relays");
    for (int port : new int[] {3003, 3003}) {
      assertEquals(3, r.readArrayHeader());
      assertEquals(1, r.readUInt(), "single_host_name");
      assertEquals(port, r.readUInt(), "relay port");
      r.readTextString(); // dns
    }
    assertEquals(2, r.readArrayHeader(), "metadata anchor [url, hash]");
    assertEquals(
        "https://raw.githubusercontent.com/angerman/aux/master/JAVA7.json", r.readTextString());
    assertArrayEquals(JAVA7_META_HASH, bytes(r), "metadata hash");
  }

  @Test
  void rejects_wrong_sized_fields() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PoolRegistration.cert(
                new byte[27],
                JAVA7_VRF,
                0,
                1,
                1,
                1,
                JAVA7_REWARD,
                List.of(JAVA7_OWNER),
                List.of(new Relay(3001, "x")),
                Optional.empty()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PoolRegistration.cert(
                JAVA7_OPERATOR,
                JAVA7_VRF,
                0,
                1,
                1,
                1,
                JAVA7_REWARD,
                List.of(),
                List.of(new Relay(3001, "x")),
                Optional.empty()));
    assertThrows(IllegalArgumentException.class, () -> new Metadata("https://x", new byte[31]));
  }

  private static byte[] bytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }
}
