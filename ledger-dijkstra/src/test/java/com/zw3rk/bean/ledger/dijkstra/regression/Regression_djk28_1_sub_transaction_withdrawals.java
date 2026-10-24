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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.BALANCE;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.INPUT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.altRewardAccount;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.bodyId;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.decode;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.hierarchyUtxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.keyRewardAccount;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.keyRewardCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.registeredAccounts;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.witnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.SubTransaction;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * DJK28-1: a sub-transaction body's key {@code 5} (withdrawals) decodes through the shared body
 * decoder, projects onto the level's synthetic {@link Transaction}, and is judged by the sub-level
 * withdrawal rule with aggregate conservation — so an unregistered sub withdrawal and a double
 * withdrawal across levels are both refused ({@code Dijkstra/Rules/SubUtxo.hs:257}, {@code
 * Val.inject wdrls}).
 */
final class Regression_djk28_1_sub_transaction_withdrawals {

  private static final byte[] PARENT_IN = filled(32, 0xA1);
  private static final byte[] SUB_IN = filled(32, 0xA2);
  private static final long DECLARED = BALANCE - 40_000L;

  private static byte[] txOut(long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(W36WithdrawalFixtures.ADDRESS)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** {@code sub_transaction_body} {0: inputs, 1: outputs, 5: withdrawals} — no fee key. */
  private static byte[] subBodyWithWithdrawal(
      byte[] input, long outCoin, byte[] account, long wdrl) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(outCoin))
        .writeUInt(5)
        .writeMapHeader(1)
        .writeBytes(account)
        .writeUInt(wdrl)
        .toByteArray();
  }

  private static byte[] subTx(byte[] rawSubBody) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawSubBody)
        .writeEncoded(witnessSet(bodyId(rawSubBody)))
        .writeNull()
        .toByteArray();
  }

  /**
   * A hierarchy whose parent carries {@code parentWdrl} and whose single sub-transaction carries
   * {@code subWdrl}, balanced so conservation never decides the verdict: the parent output absorbs
   * both withdrawals.
   */
  private static byte[] hierarchy(long parentWdrl, long subWdrl, byte[] subAccount) {
    byte[] subBody = subBodyWithWithdrawal(SUB_IN, SUB_COIN, subAccount, subWdrl);
    byte[] parentOut = txOut(INPUT_COIN - FEE + parentWdrl + subWdrl);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(parentWdrl > 0 ? 5 : 4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(PARENT_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(parentOut)
            .writeUInt(2)
            .writeUInt(FEE);
    if (parentWdrl > 0) {
      w.writeUInt(5).writeMapHeader(1).writeBytes(keyRewardAccount()).writeUInt(parentWdrl);
    }
    w.writeUInt(23).writeTag(258).writeArrayHeader(1).writeEncoded(subTx(subBody));
    byte[] rawBody = w.toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(witnessSet(bodyId(rawBody)))
        .writeNull()
        .toByteArray();
  }

  private static DijkstraLedgerValidator hierarchyValidator() {
    return validator(
        hierarchyUtxo(PARENT_IN, SUB_IN),
        registeredAccounts(Map.of(keyRewardCredential(), BALANCE)));
  }

  private static List<SubTransaction> subs(byte[] tx) {
    DijkstraTx.DecodedTransaction decoded = decode(tx, LeiosPrototype.W42);
    return decoded.body().subTransactionsDecoded().orElseThrow();
  }

  @Test
  void subTransactionKey5DecodesAndProjects() {
    byte[] tx = hierarchy(0, DECLARED, keyRewardAccount());
    List<SubTransaction> decoded = subs(tx);
    assertEquals(1, decoded.size());
    assertEquals(
        DECLARED,
        decoded.get(0).body().withdrawals(),
        "the sub level's key 5 projects onto its synthetic transaction");
  }

  @Test
  void validSubTransactionWithdrawalIsAccepted() {
    byte[] tx = hierarchy(0, DECLARED, keyRewardAccount());
    assertDoesNotThrow(
        () -> hierarchyValidator().validate(decode(tx, LeiosPrototype.W42)),
        "a registered sub-level withdrawal within balance is valid under w36");
  }

  @Test
  void unbalancedSubWithdrawalBreaksConservation() {
    // The parent output does NOT absorb the sub withdrawal: consumed != produced.
    byte[] subBody = subBodyWithWithdrawal(SUB_IN, SUB_COIN, keyRewardAccount(), DECLARED);
    byte[] parentOut = txOut(INPUT_COIN - FEE);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(PARENT_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(parentOut)
            .writeUInt(2)
            .writeUInt(FEE)
            .writeUInt(23)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeEncoded(subTx(subBody));
    byte[] rawBody = w.toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(rawBody)
            .writeEncoded(witnessSet(bodyId(rawBody)))
            .writeNull()
            .toByteArray();
    assertThrows(
        ValidationException.class,
        () -> hierarchyValidator().validate(decode(tx, LeiosPrototype.W42)),
        "a sub withdrawal outside conservation is refused");
  }

  @Test
  void unregisteredSubTransactionWithdrawalIsRejected() {
    byte[] tx = hierarchy(0, DECLARED, altRewardAccount());
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> hierarchyValidator().validate(decode(tx, LeiosPrototype.W42)),
            "a sub withdrawal from an unregistered account is refused");
    assertTrue(e.getMessage().contains("unregistered"));
  }

  @Test
  void doubleWithdrawalAcrossParentAndSubIsRejected() {
    // Both levels drain the full balance: 2 * BALANCE > BALANCE.
    byte[] tx = hierarchy(BALANCE, BALANCE, keyRewardAccount());
    assertThrows(
        ValidationException.class,
        () -> hierarchyValidator().validate(decode(tx, LeiosPrototype.W42)),
        "the parent meets the account the sub level drained: no double withdrawal");
  }
}
