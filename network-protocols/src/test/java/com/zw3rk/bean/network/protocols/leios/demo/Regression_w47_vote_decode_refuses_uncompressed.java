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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A {@code MsgLeiosVotes} whose signature lacks the compression flag does not decode, as upstream:
 * rc-2026w47's {@code decodeLeiosVote} fails with "LeiosVote: not a compressed signature" ({@code
 * mkLeiosSignatureBytes}, {@code LeiosDemoTypes.hs:1362-1366, 1398} at d91b35575), and
 * rc-2026w46's {@code decodeFixedSized} fails on the point ({@code blsUncompress},
 * BLST_BAD_ENCODING). A decode failure ends the session there; here it throws exactly what the
 * existing 48-byte length check throws, which bean's notify loops handle the same way.
 */
final class Regression_w47_vote_decode_refuses_uncompressed {

  private static byte[] sig(int first) {
    byte[] s = new byte[48];
    s[0] = (byte) first;
    s[47] = 7;
    return s;
  }

  private static byte[] votes(byte[] signature, WireGeneration wire) {
    byte[] rb = new byte[32];
    rb[0] = 0x31;
    return new DemoLeiosNotify.Votes(List.of(new DemoLeiosNotify.Vote(rb, 3, signature)))
        .encode(wire);
  }

  @Test
  void aFlagClearSignatureFailsTheDecodeOnEveryWire() {
    for (WireGeneration wire : new WireGeneration[] {WireGeneration.W36, WireGeneration.W42}) {
      long before = DemoLeiosNotify.uncompressedSignaturesRefused();
      byte[] message = votes(sig(0x00), wire);
      IllegalStateException refused =
          assertThrows(IllegalStateException.class, () -> DemoLeiosNotify.decode(message, wire));
      assertEquals(
          "LeiosNotify vote signature is not a compressed G1 point (flag bit clear)",
          refused.getMessage());
      assertEquals(before + 1, DemoLeiosNotify.uncompressedSignaturesRefused(), "counted");
    }
  }

  @Test
  void theRefusalIsTheSameFailureAsAWrongLength() {
    // The precedent: a 47-byte signature has always failed the decode with this exception type,
    // and every LeiosNotify consumer loop ends its session on it.
    byte[] shortSig = votes(new byte[47], WireGeneration.W42);
    assertThrows(
        IllegalStateException.class, () -> DemoLeiosNotify.decode(shortSig, WireGeneration.W42));
  }

  @Test
  void aFlaggedSignatureDecodesWhetherOrNotItIsAPoint() {
    // w47 decodes any flagged 48 bytes (the point is unpacked only at validation), so bean does.
    long before = DemoLeiosNotify.uncompressedSignaturesRefused();
    for (int first : new int[] {0x80, 0xA0, 0xC0, 0xFF}) {
      DemoLeiosNotify decoded =
          DemoLeiosNotify.decode(votes(sig(first), WireGeneration.W42), WireGeneration.W42);
      assertEquals(1, ((DemoLeiosNotify.Votes) decoded).votes().size(), "first byte " + first);
    }
    assertEquals(before, DemoLeiosNotify.uncompressedSignaturesRefused());
  }
}
