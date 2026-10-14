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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * A11: a treasury-withdrawals action is a record-sum of 3 and an info action of 1, as the other
 * governance actions are of their sizes; the walk closes all of them alike.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:927-976}: below decoder
 * version 12 {@code Summands "GovAction"} with {@code 2 -> SumD TreasuryWithdrawals <! From <! D
 * (decodeNullStrictMaybe decCBOR)} ({@code :941}) and {@code 6 -> SumD InfoAction} ({@code :945});
 * from 12 {@code decodeRecordSum "GovAction"} returning {@code (3, TreasuryWithdrawals …)} ({@code
 * :961}) and {@code (1, InfoAction)} ({@code :975}). Both go through {@code decodeRecordSum}
 * ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:479-480, :514},
 * {@code Decoding/Decoder.hs:660-665}): a definite header must equal the size ({@code matchSize},
 * {@code :1358-1365}), an indefinite one must end on the break ({@code :690-698}). The tag the
 * relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same rule ({@code
 * Procedures.hs:855-869}, {@code Coders.hs:479-480, :514}, {@code Decoder.hs:635-640, :665-673,
 * :1235-1242}).
 *
 * <p>Before the fix tags 2 and 6 took the path of an unknown tag: what was left of the array was
 * skipped, whatever its length. Hand-built inputs.
 */
final class TxPartGrammarGovActionSizeTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  private static byte[] hex(String s) {
    return HEX.parseHex(s.replace(" ", ""));
  }

  /** A reward account: header {@code e1}, then 28 zero bytes. */
  private static final byte[] ACCOUNT = cat(hex("581de1"), new byte[28]);

  /** {@code {account: 1}}. */
  private static final byte[] WITHDRAWALS = cat(hex("a1"), ACCOUNT, hex("01"));

  /** A body {@code {0: [], 1: [], 2: 0, 20: [[0, account, gov_action, ["", h32]]]}}. */
  private static byte[] body(byte[] govAction) {
    return cat(
        hex("a4 0080 0180 0200 14 81 84 00"),
        ACCOUNT,
        govAction,
        cat(hex("82 60 5820"), new byte[32]));
  }

  private static byte[] walk(byte[] part, int version) {
    return TxPartGrammar.readPart(new CborReader(MemorySegment.ofArray(part)), Part.BODY, version);
  }

  private static final int[] VERSIONS = {9, 10, 11, 12};

  @Test
  void anOverLongInfoActionIsRefused() {
    for (byte[] action :
        new byte[][] {hex("82 06 00"), hex("82 06 f6"), hex("83 06 00 00"), hex("9f 06 00 ff")}) {
      for (int version : VERSIONS) {
        assertThrows(
            TxPartGrammar.Refused.class,
            () -> walk(body(action), version),
            HEX.formatHex(action) + " @" + version);
      }
    }
  }

  @Test
  void anOverLongTreasuryWithdrawalsActionIsRefused() {
    for (byte[] action :
        new byte[][] {
          cat(hex("84 02"), WITHDRAWALS, hex("f6 00")),
          cat(hex("84 02"), WITHDRAWALS, hex("581c"), new byte[28], hex("00")),
          cat(hex("9f 02"), WITHDRAWALS, hex("f6 00 ff"))
        }) {
      for (int version : VERSIONS) {
        assertThrows(
            TxPartGrammar.Refused.class,
            () -> walk(body(action), version),
            HEX.formatHex(action, 0, 2) + " @" + version);
      }
    }
  }

  @Test
  void aShortTreasuryWithdrawalsActionIsRefused() {
    byte[] action = cat(hex("82 02"), WITHDRAWALS); // no policy_hash / null
    for (int version : VERSIONS) {
      assertThrows(CborException.class, () -> walk(body(action), version), "@" + version);
    }
  }

  @Test
  void theExactSizesAreReadInEitherSpelling() {
    for (byte[] action :
        new byte[][] {
          hex("81 06"),
          hex("9f 06 ff"),
          cat(hex("83 02"), WITHDRAWALS, hex("f6")),
          cat(hex("83 02"), WITHDRAWALS, hex("581c"), new byte[28]),
          cat(hex("9f 02"), WITHDRAWALS, hex("f6 ff"))
        }) {
      byte[] body = body(action);
      for (int version : VERSIONS) {
        assertArrayEquals(body, walk(body, version), HEX.formatHex(action, 0, 2) + " @" + version);
      }
    }
  }
}
