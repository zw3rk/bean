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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.TxFieldRefused;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Cluster {@code tail}, Dijkstra side. A witness set that carries a Dijkstra-only construct (a
 * {@code script_require_guard} native script) is typed as "deferred" because the reused Conway
 * decoder cannot read it; the deferral must not hide a vkey, a signature or a key or guard
 * credential hash of the wrong size, which the Haskell decoder fails ({@code WitVKey.hs:106-109},
 * {@code Allegra/Scripts.hs:236-245}, {@code Dijkstra/Scripts.hs:291-315}, {@code
 * DecCBOR.hs:547-553}, {@code d93c6546}). The hard-fork major is bounded by the era: 13 is valid at
 * Dijkstra, 14 is not ({@code BaseTypes.hs:253-263}, {@code Binary/Version.hs:63}). Hand-built;
 * mirrors {@code dijkstra:transaction_witness_set/invalid-zap-2/00024-1a3746fb7fb3e7ff} and {@code
 * dijkstra:native_script/invalid-zap-1/}.
 */
final class DijkstraTypedFieldBoundsTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  private static byte[] h(int n) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) 0x1c);
    return new CborWriter().writeBytes(a).toByteArray();
  }

  private static final byte[] MIN_BODY = hex("a300800180" + "0200");

  private static byte[] tx(byte[] body, byte[] wits) {
    return cat(hex("83"), body, wits, hex("f6"));
  }

  /** {@code [6, [0, hash]]}: a guard script whose credential hash has {@code n} bytes. */
  private static byte[] guard(int n) {
    return cat(hex("82068200"), h(n));
  }

  @Test
  void aGuardCredentialHashOfTheWrongSizeIsRefusedNotDeferred() {
    byte[] ok = cat(hex("a10181"), guard(28));
    assertDoesNotThrow(() -> DijkstraTx.decodeTransaction(tx(MIN_BODY, ok)), "control: deferred");
    for (int n : new int[] {0, 27, 29}) {
      byte[] bad = cat(hex("a10181"), guard(n));
      assertThrows(
          TxFieldRefused.class,
          () -> DijkstraTx.decodeTransaction(tx(MIN_BODY, bad)),
          "guard credential hash of " + n);
    }
  }

  @Test
  void aVkeyOrSignatureOfTheWrongSizeIsNotHiddenByAGuardScript() {
    byte[] vkeyFirst = cat(hex("a2008182"), h(32), h(64), hex("0181"), guard(28));
    assertDoesNotThrow(() -> DijkstraTx.decodeTransaction(tx(MIN_BODY, vkeyFirst)));
    for (byte[] bad :
        new byte[][] {
          cat(hex("a2008182"), h(1), h(64), hex("0181"), guard(28)), // vkey first
          cat(hex("a2008182"), h(32), h(63), hex("0181"), guard(28)), // signature
          cat(hex("a20181"), guard(28), hex("008182"), h(1), h(64)), // guard first
        }) {
      assertThrows(TxFieldRefused.class, () -> DijkstraTx.decodeTransaction(tx(MIN_BODY, bad)));
    }
  }

  @Test
  void aKeyHashInsideAGuardWitnessSetIsChecked() {
    // {1: [[1, [[0, h28], [6, [0, h28]]]]]}: script_all holding a key and a guard
    byte[] ok = cat(hex("a1018182" + "01" + "82"), hex("8200"), h(28), guard(28));
    assertDoesNotThrow(() -> DijkstraTx.decodeTransaction(tx(MIN_BODY, ok)));
    byte[] bad = cat(hex("a1018182" + "01" + "82"), hex("8200"), h(27), guard(28));
    assertThrows(TxFieldRefused.class, () -> DijkstraTx.decodeTransaction(tx(MIN_BODY, bad)));
  }

  /** A hard_fork_initiation proposal: {@code [1, nil, [major, minor]]}. */
  private static byte[] hardFork(long major) {
    byte[] action =
        cat(hex("8301f682"), new CborWriter().writeUInt(major).toByteArray(), hex("00"));
    byte[] proposal =
        cat(hex("8400581de1"), new byte[28], action, hex("82616158"), hex("20"), new byte[32]);
    return cat(hex("a4008001800200"), hex("14"), hex("81"), proposal);
  }

  @Test
  void majorThirteenIsValidAtDijkstraAndFourteenIsNot() {
    assertDoesNotThrow(() -> DijkstraTx.decodeTransaction(tx(hardFork(12), hex("a0"))));
    assertDoesNotThrow(() -> DijkstraTx.decodeTransaction(tx(hardFork(13), hex("a0"))));
    assertThrows(
        TxFieldRefused.class, () -> DijkstraTx.decodeTransaction(tx(hardFork(14), hex("a0"))));
  }
}
