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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayEncoders;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-13 phase 2. {@link Cert.PoolRegister} kept the margin as a {@code double} and the relays as
 * display strings, so a decoded pool registration could not be written back: {@code 1/3} is not a
 * double, and the display strings collapse different relays ({@code single_host_name} and {@code
 * multi_host_name} of one name, an address with and without an IPv6 part, a nil port). The record
 * now also keeps the exact margin, the relays whole and the decoder-version-12 {@code leios_key}
 * slot; the display views are unchanged.
 *
 * <p>Upstream: cardano-ledger {@code a8202cd7f3} {@code libs/cardano-ledger-core/src/Cardano/
 * Ledger/State/StakePool.hs:419-449} (relays), {@code :649-694} (flat {@code StakePoolParams}
 * encoding, owners as a set, optional BLS key). The inputs mirror the shapes of the Dijkstra
 * dataset's valid {@code certificate} samples with tag 3 without containing their bytes.
 */
final class Regression_ndc13_pool_registration_reencodes_exactly {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  private static byte[] fill(int b, int n) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bstr(byte[] b) {
    return cat(
        b.length < 24
            ? new byte[] {(byte) (0x40 | b.length)}
            : hex("58" + HEX.formatHex(new byte[] {(byte) b.length})),
        b);
  }

  private static byte[] text(String s) {
    byte[] b = s.getBytes(StandardCharsets.UTF_8);
    return cat(new byte[] {(byte) (0x60 | b.length)}, b);
  }

  private static byte[] relays(byte[]... items) {
    return cat(new byte[] {(byte) (0x80 | items.length)}, cat(items));
  }

  /** A canonical registration with the given margin and relays; {@code key} adds the leios slot. */
  private static byte[] pool(boolean key, byte[] margin, byte[] relays) {
    return cat(
        hex(key ? "8b03" : "8a03"),
        bstr(fill(0x11, 28)),
        bstr(fill(0x12, 32)),
        key
            ? cat(hex("82"), hex("5860"), fill(0x13, 96), hex("5830"), fill(0x14, 48))
            : new byte[0],
        hex("00"),
        hex("1903e8"),
        margin,
        bstr(cat(hex("e1"), fill(0x15, 28))),
        hex("d9010281"),
        bstr(fill(0x16, 28)),
        relays,
        hex("f6"));
  }

  private static Cert.PoolRegister decode(byte[] cert) {
    byte[] tx = cat(hex("84" + "a4008001800200" + "04" + "81"), cert, hex("a0f5f6"));
    List<Cert> certs = ConwayTx.decodeTransaction(tx).body().certificates().certs();
    assertEquals(1, certs.size());
    return (Cert.PoolRegister) certs.get(0);
  }

  @Test
  void aMarginThatIsNotADoubleIsKeptExactlyAndWrittenBack() {
    byte[] third = hex("d81e820103");
    byte[] cert = pool(false, third, relays());
    Cert.PoolRegister p = decode(cert);
    assertEquals(Ratio.of(1, 3), p.marginExact());
    assertEquals(1.0 / 3.0, p.margin(), 0.0, "the projection view is unchanged");
    assertArrayEquals(cert, ConwayEncoders.certificate(p));
    // a different margin is a different certificate even where the doubles would be close
    assertNotEquals(
        HEX.formatHex(ConwayEncoders.certificate(p)),
        HEX.formatHex(
            ConwayEncoders.certificate(decode(pool(false, hex("d81e820203"), relays())))));
  }

  @Test
  void relaysThatTheDisplayStringsCollapseAreWrittenApart() {
    // single_host_name "x" and multi_host_name "x" both display as "x"
    byte[] named = pool(false, hex("d81e820102"), relays(cat(hex("83"), hex("01f6"), text("x"))));
    byte[] multi = pool(false, hex("d81e820102"), relays(cat(hex("82"), hex("02"), text("x"))));
    Cert.PoolRegister a = decode(named);
    Cert.PoolRegister b = decode(multi);
    assertEquals(a.relays(), b.relays(), "the old view cannot tell them apart");
    assertArrayEquals(named, ConwayEncoders.certificate(a));
    assertArrayEquals(multi, ConwayEncoders.certificate(b));

    // an address with and without an IPv6 part displays as its IPv4 alone
    byte[] ip4 = cat(hex("84" + "00" + "f6"), bstr(fill(0x0a, 4)), hex("f6"));
    byte[] both = cat(hex("84" + "00" + "f6"), bstr(fill(0x0a, 4)), bstr(fill(0x0b, 16)));
    Cert.PoolRegister c = decode(pool(false, hex("d81e820102"), relays(ip4)));
    Cert.PoolRegister d = decode(pool(false, hex("d81e820102"), relays(both)));
    assertEquals(c.relays(), d.relays());
    assertArrayEquals(pool(false, hex("d81e820102"), relays(ip4)), ConwayEncoders.certificate(c));
    assertArrayEquals(pool(false, hex("d81e820102"), relays(both)), ConwayEncoders.certificate(d));
  }

  @Test
  void theLeiosKeySlotIsWrittenOnlyWhenTheDecodedCertificateCarriedAKey() {
    byte[] keyed = pool(true, hex("d81e820102"), relays());
    Cert.PoolRegister p = decode(keyed);
    assertEquals(1 + 2 + 96 + 2 + 48, p.leiosKeySlot().orElseThrow().length, "[bstr96, bstr48]");
    assertArrayEquals(keyed, ConwayEncoders.certificate(p));
    // the same registration without the slot stays ten elements long
    byte[] plain = pool(false, hex("d81e820102"), relays());
    assertEquals(Optional.empty(), decode(plain).leiosKeySlot());
    assertArrayEquals(plain, ConwayEncoders.certificate(decode(plain)));
    assertFalse(Arrays.equals(keyed, plain));
  }
}
