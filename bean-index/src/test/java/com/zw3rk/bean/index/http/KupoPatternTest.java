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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.Pattern;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** Kupo pattern-string parsing into typed {@link Pattern}s (ADR-0011; rules 4/8). */
final class KupoPatternTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void wildcard() {
    assertInstanceOf(Pattern.Any.class, KupoPattern.parse("*"));
  }

  @Test
  void outputReference() {
    Pattern p = KupoPattern.parse("3@" + HEX.formatHex(Fixtures.txId(0x11)));
    Pattern.OutputReference o = assertInstanceOf(Pattern.OutputReference.class, p);
    assertEquals(3, o.ref().index());
    assertTrue(o.ref().hasTxId(Fixtures.txId(0x11)));
  }

  @Test
  void assetSpecificAndWholePolicy() {
    byte[] policy = Fixtures.hash28(0x0A);
    byte[] name = "BEAN".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    Pattern.Asset specific =
        assertInstanceOf(
            Pattern.Asset.class, KupoPattern.parse(HEX.formatHex(policy) + "." + HEX.formatHex(name)));
    assertArrayEquals(policy, specific.policyId());
    assertArrayEquals(name, specific.assetName());
    assertFalse(specific.isWholePolicy());

    Pattern.Asset whole =
        assertInstanceOf(Pattern.Asset.class, KupoPattern.parse(HEX.formatHex(policy) + ".*"));
    assertTrue(whole.isWholePolicy());
  }

  @Test
  void credentialPair() {
    Pattern.Payment pay =
        assertInstanceOf(
            Pattern.Payment.class,
            KupoPattern.parse(HEX.formatHex(Fixtures.hash28(0x01)) + "/" + HEX.formatHex(Fixtures.hash28(0x02))));
    assertArrayEquals(Fixtures.hash28(0x01), pay.credential().hash());

    Pattern.Stake stake =
        assertInstanceOf(Pattern.Stake.class, KupoPattern.parse("*/" + HEX.formatHex(Fixtures.hash28(0x03))));
    assertArrayEquals(Fixtures.hash28(0x03), stake.credential().hash());
  }

  @Test
  void bech32PaymentAddress() {
    byte[] addr = Fixtures.baseAddress(0x01, 0x02);
    Pattern.Address a = assertInstanceOf(Pattern.Address.class, KupoPattern.parse(CardanoAddress.toBech32(addr)));
    assertArrayEquals(addr, a.address());
  }

  @Test
  void bech32StakeAddress() {
    byte[] reward = new byte[29];
    reward[0] = (byte) 0xE0; // type 14 (stake key), testnet
    System.arraycopy(Fixtures.hash28(0x09), 0, reward, 1, 28);
    Pattern.Stake s = assertInstanceOf(Pattern.Stake.class, KupoPattern.parse(CardanoAddress.toBech32(reward)));
    assertArrayEquals(Fixtures.hash28(0x09), s.credential().hash());
    assertFalse(s.credential().isScript());
  }

  @Test
  void unrecognizedPatternThrows() {
    assertThrows(RuntimeException.class, () -> KupoPattern.parse("not-a-pattern"));
  }
}
