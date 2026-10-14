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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Q2: the {@code leios_key} slot of a pool registration exists from decoder version 12 only.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:694-719} ({@code
 * decodeStakePoolParamsFlat}): after {@code sppVrf} the decoder peeks for the key ({@code
 * decodeBlsKeyBackwardsCompatible}: a list is the key, a null an empty slot) only under {@code
 * ifDecoderVersionAtLeast (natVersion @12)}; below that it is {@code pure (0, SNothing)} and the
 * next token is read as {@code sppPledge}, a {@code Coin}, which an array or a null fails. The tag
 * the relays run, {@code cardano-ledger-conway-1.22.1.0}, has no such slot at any version ({@code
 * StakePool.hs:552-573}, {@code DecCBORGroup StakePoolParams}: {@code pledge <- decCBOR} right
 * after {@code vrf}), so below version 12 the two agree, and from 12 bean follows the wider one.
 *
 * <p>The walk runs at the decoder version of every boundary (a wire transaction, a block of either
 * shape), so the gate sits there: a Conway part that carries the slot is refused, a Dijkstra part
 * keeps it. Hand-built inputs.
 */
final class TxPartGrammarPoolRegistrationLeiosKeyTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  private static byte[] bytes(int n) {
    byte[] head = n < 24 ? new byte[] {(byte) (0x40 | n)} : new byte[] {0x58, (byte) n};
    return cat(head, new byte[n]);
  }

  /** {@code [bstr96, bstr48]}: a well-formed leios_key. */
  private static final byte[] KEY = cat(HEX.parseHex("82"), bytes(96), bytes(48));

  private static final byte[] NIL = HEX.parseHex("f6");

  /**
   * A body {@code {0: [], 1: [], 2: 0, 4: [pool_registration]}} whose registration holds {@code
   * slot} between {@code vrf_keyhash} and {@code pledge} ({@code null}: no slot, the 10-element
   * certificate). {@code indefinite} spells the certificate array with a break.
   */
  private static byte[] body(byte[] slot, boolean indefinite) {
    int fields = slot == null ? 10 : 11;
    return cat(
        HEX.parseHex("a400800180020004" + "81"),
        indefinite ? HEX.parseHex("9f") : new byte[] {(byte) (0x80 | fields)},
        HEX.parseHex("03"),
        bytes(28), // operator
        bytes(32), // vrf_keyhash
        slot == null ? new byte[0] : slot,
        HEX.parseHex("0000" + "d81e820102"), // pledge, cost, margin 1/2
        cat(HEX.parseHex("581de1"), new byte[28]), // reward_account
        HEX.parseHex("80" + "80" + "f6"), // owners, relays, metadata
        indefinite ? HEX.parseHex("ff") : new byte[0]);
  }

  private static byte[] walk(byte[] part, int version) {
    return TxPartGrammar.readPart(new CborReader(MemorySegment.ofArray(part)), Part.BODY, version);
  }

  @Test
  void aLeiosKeySlotIsRefusedBelowVersion12() {
    for (byte[] slot : new byte[][] {KEY, NIL}) {
      for (boolean indefinite : new boolean[] {false, true}) {
        byte[] body = body(slot, indefinite);
        for (int version : new int[] {2, 7, 8, 9, 10, 11}) {
          assertThrows(
              TxPartGrammar.Refused.class,
              () -> walk(body, version),
              "version " + version + ", slot " + HEX.formatHex(slot, 0, 1));
        }
      }
    }
  }

  @Test
  void aLeiosKeySlotIsReadFromVersion12() {
    for (byte[] slot : new byte[][] {KEY, NIL}) {
      for (boolean indefinite : new boolean[] {false, true}) {
        byte[] body = body(slot, indefinite);
        assertArrayEquals(body, walk(body, 12));
      }
    }
  }

  @Test
  void aRegistrationWithoutTheSlotIsReadAtEveryVersion() {
    for (boolean indefinite : new boolean[] {false, true}) {
      byte[] body = body(null, indefinite);
      for (int version : new int[] {2, 8, 9, 11, 12}) {
        assertArrayEquals(body, walk(body, version), "version " + version);
      }
    }
  }

  @Test
  void normalizeNeverRefusesTheSlot() {
    // The version-neutral rewrite judges nothing: it serves parts a walk has already admitted.
    byte[] body = body(KEY, true);
    assertSame(body, TxPartGrammar.normalize(body, Part.BODY));
  }
}
