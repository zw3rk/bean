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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxFieldRefused;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * A sub-transaction witness set is typed by the same method as a top-level one: under a recognised
 * Dijkstra novelty (a guard script) a vkey, signature, key hash or guard credential of the wrong
 * size is refused, not deferred ({@code WitVKey.hs:106-109}, {@code Allegra/Scripts.hs:236-245},
 * {@code Dijkstra/Scripts.hs:291-315}, {@code DecCBOR.hs:547-553}, {@code d93c6546}). Hand-built.
 */
final class SubTransactionWitnessBoundsTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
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

  private static final byte[] SUB_BODY =
      hex(
          "a2 00 81 82 5820"
              + "33".repeat(32)
              + " 00 01 81 a2 00 581d 60"
              + "00".repeat(28)
              + " 01 01");

  private static byte[] guard(int n) {
    return cat(hex("82068200"), h(n));
  }

  private static java.util.List<SubTransaction> decode(byte[] witnessSet) {
    return SubTransaction.decodeOrderedSet(
        cat(hex("8183"), SUB_BODY, witnessSet, hex("f6")), LeiosPrototype.NONE);
  }

  @Test
  void aWellSizedGuardWitnessSetIsTypedNotRefused() {
    var subs = assertDoesNotThrow(() -> decode(cat(hex("a10181"), guard(28))));
    assertTrue(subs.get(0).witnessSet().isPresent(), "control: the guard arm is typed (T14)");
    assertDoesNotThrow(() -> decode(cat(hex("a2008182"), h(32), h(64), hex("0181"), guard(28))));
  }

  @Test
  void aWrongSizeGuardCredentialIsRefusedNotDeferred() {
    for (int n : new int[] {0, 27, 29}) {
      assertThrows(
          TxFieldRefused.class,
          () -> decode(cat(hex("a10181"), guard(n))),
          "guard credential hash of " + n);
    }
  }

  @Test
  void aWrongSizeVkeyOrSignatureIsNotHiddenByAGuardScript() {
    for (byte[] bad :
        new byte[][] {
          cat(hex("a2008182"), h(1), h(64), hex("0181"), guard(28)),
          cat(hex("a2008182"), h(32), h(63), hex("0181"), guard(28)),
          cat(hex("a20181"), guard(28), hex("008182"), h(1), h(64)),
        }) {
      assertThrows(TxFieldRefused.class, () -> decode(bad));
    }
  }

  @Test
  void aWrongSizeKeyHashInAScriptWithAGuardIsRefused() {
    byte[] ok = cat(hex("a1018182" + "01" + "82"), hex("8200"), h(28), guard(28));
    assertDoesNotThrow(() -> decode(ok));
    byte[] bad = cat(hex("a1018182" + "01" + "82"), hex("8200"), h(27), guard(28));
    assertThrows(TxFieldRefused.class, () -> decode(bad));
  }
}
