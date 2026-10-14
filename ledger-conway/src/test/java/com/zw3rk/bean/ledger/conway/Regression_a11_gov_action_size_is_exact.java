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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.rewardAccount;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A11: a governance action is a record-sum of a fixed size. A definite {@code gov_action} array
 * longer than its variant does not decode, treasury withdrawals and the info action included.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:927-976}: {@code Summands
 * "GovAction"} below decoder version 12, {@code decodeRecordSum "GovAction"} from 12; treasury
 * withdrawals are 3 ({@code :941}, {@code :961}), the info action 1 ({@code :945}, {@code :975}). A
 * definite header that is not the variant's size fails {@code matchSize} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:660-665, :1358-1365}).
 * The tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same rule ({@code
 * Procedures.hs:855-869}, {@code Decoder.hs:635-640, :1235-1242}).
 *
 * <p>Before the fix the verdict reader skipped what a definite array held beyond its fields, and
 * the part walk closed every action but these two, so the transaction decoded, in a block and on
 * the wire, and its proposal was tabled. Hand-built inputs.
 */
final class Regression_a11_gov_action_size_is_exact {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {account: 1}}. */
  private static final byte[] WITHDRAWALS = cat(hex("a1"), rewardAccount(), hex("01"));

  private static byte[] body(byte[] govAction) {
    return TailFieldFixtures.proposal(govAction, GOOD_ANCHOR);
  }

  private static List<byte[]> segments(byte[] body) {
    return List.of(cat(hex("81"), body), hex("81a0"), hex("a0"), hex("80"));
  }

  private static final byte[][] OVER_LONG = {
    hex("820600"), // [6, 0]
    hex("8206f6"), // [6, null]
    cat(hex("8402"), WITHDRAWALS, hex("f600")), // [2, withdrawals, null, 0]
    cat(hex("8402"), WITHDRAWALS, h(28), hex("00")), // [2, withdrawals, policy_hash, 0]
  };

  @Test
  void theVerdictReaderRefusesAnOverLongAction() {
    for (byte[] action : OVER_LONG) {
      byte[] body = body(action);
      String what = HEX.formatHex(action, 0, 2);
      for (int decoderVersion : new int[] {9, 12}) {
        assertThrows(
            RuntimeException.class,
            () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, decoderVersion),
            what + " at decoder version " + decoderVersion);
      }
    }
  }

  @Test
  void aBlockAndAWireTransactionWithAnOverLongActionAreRefused() {
    for (byte[] action : OVER_LONG) {
      byte[] body = body(action);
      String what = HEX.formatHex(action, 0, 2);
      assertThrows(
          RuntimeException.class, () -> ConwayBlockBody.decode(segments(body)), what + " (block)");
      for (int major : new int[] {9, 10, 11, 12}) {
        assertThrows(
            RuntimeException.class,
            () -> ConwayTx.decodeTransaction(txWithBody(body), major),
            what + " @" + major);
      }
    }
  }

  /** The valid neighbours: the exact sizes, in either spelling, at every version. */
  @Test
  void theExactSizesDecode() {
    byte[][] info = {hex("8106"), hex("9f06ff")};
    byte[][] treasury = {
      cat(hex("8302"), WITHDRAWALS, hex("f6")),
      cat(hex("8302"), WITHDRAWALS, h(28)),
      cat(hex("9f02"), WITHDRAWALS, hex("f6ff"))
    };
    for (byte[] action : info) {
      assertInstanceOf(Governance.GovAction.InfoAction.class, tabled(body(action)));
    }
    for (byte[] action : treasury) {
      assertInstanceOf(Governance.GovAction.TreasuryWithdrawals.class, tabled(body(action)));
    }
  }

  /** The action of the one proposal of {@code body}, read on every verdict path. */
  private static Governance.GovAction tabled(byte[] body) {
    for (int major : new int[] {9, 10, 11, 12}) {
      assertDoesNotThrow(
          () -> ConwayTx.decodeTransaction(txWithBody(body), major), "protocol major " + major);
    }
    assertDoesNotThrow(
        () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 12),
        "decoder version 12");
    var blockTx = ConwayBlockBody.decode(segments(body)).transactions().get(0);
    assertTrue(blockTx.decoded());
    List<Governance.ProposalProcedure> proposals = blockTx.tx().governance().proposals();
    assertEquals(1, proposals.size());
    return proposals.get(0).action();
  }
}
