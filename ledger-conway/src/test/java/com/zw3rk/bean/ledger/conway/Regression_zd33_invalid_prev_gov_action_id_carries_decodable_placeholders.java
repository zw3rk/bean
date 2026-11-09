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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * ZD33: the reject reason {@code InvalidPrevGovActionId} carries a whole {@code ProposalProcedure}
 * on the wire, but bean keeps only the action type and the anchor, so the deposit, the return
 * account and the action body are written as placeholders. They were placeholders a stock decoder
 * refuses: an all-zero 29-byte account (the account header must have the account bits {@code
 * 0xe0}; {@code Address.hs:946-948}) and a bare {@code [tag]} action, which only {@code InfoAction}
 * matches ({@code matchSize}). They are now an account with header {@code 0xe0} and an action of
 * the kept type whose body fields are empty (cardano-ledger {@code 9df9f98c}, {@code
 * Conway/Governance/Procedures.hs:935-985}).
 */
final class Regression_zd33_invalid_prev_gov_action_id_carries_decodable_placeholders {

  /** The number of elements of a {@code GovAction} of each type 0..6. */
  private static final int[] ARITY = {4, 3, 3, 2, 5, 3, 1};

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      if (Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length)) {
        return true;
      }
    }
    return false;
  }

  /** (−) The return account is a well-formed account: header {@code 0xe0}, 28 key-hash bytes. */
  @Test
  void theReturnAccountIsAWellFormedAccount() {
    byte[] wire =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.InvalidPrevGovActionId(4, "https://example.com/a", filled(32, 7)));
    byte[] account = new byte[31];
    account[0] = 0x58;
    account[1] = 0x1d;
    account[2] = (byte) 0xE0;
    assertTrue(contains(wire, account), "a 29-byte string whose header is 0xe0 and hash zero");
    assertFalse(
        contains(wire, new byte[] {0x58, 0x1d, 0x00, 0x00, 0x00}),
        "not the all-zero placeholder");
  }

  /** (−) The action has the shape of its type: the element count a stock decoder demands. */
  @Test
  void theGovActionHasTheArityOfItsType() {
    for (int type = 0; type <= 6; type++) {
      CborWriter w = new CborWriter();
      HardForkApplyTxErrCodec.writePlaceholderGovAction(w, type);
      CborReader r = new CborReader(MemorySegment.ofArray(w.toByteArray()));
      assertEquals(ARITY[type], r.readArrayHeader(), "type " + type);
      assertEquals(type, r.readUInt(), "type " + type);
      for (int i = 1; i < ARITY[type]; i++) {
        r.skipValue();
      }
      assertFalse(r.hasRemaining(), "type " + type + " is exactly one item");
    }
  }

  /** (+) bean still reads its own encoding back, whatever the type. */
  @Test
  void beanStillDecodesItsOwnEncoding() {
    for (int type = 0; type <= 6; type++) {
      byte[] hash = filled(32, 0x40 + type);
      byte[] wire =
          HardForkApplyTxErrCodec.encode(
              new ConwayApplyTxErr.InvalidPrevGovActionId(type, "https://example.com/a", hash));
      ConwayApplyTxErr.InvalidPrevGovActionId back =
          assertInstanceOf(
              ConwayApplyTxErr.InvalidPrevGovActionId.class,
              HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow(),
              "type " + type);
      assertEquals(type, back.govActionType());
      assertEquals("https://example.com/a", back.anchorUrl());
      assertArrayEquals(hash, back.anchorHash());
    }
  }
}
