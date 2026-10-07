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

import static com.zw3rk.bean.ledger.conway.IndefHex.h28;
import static com.zw3rk.bean.ledger.conway.IndefHex.h32;
import static com.zw3rk.bean.ledger.conway.IndefHex.hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * CBD T2-B: two record readers the other test classes do not reach. {@code required_signers}
 * (body key 14) reads a Dijkstra guard credential, {@code decodeRecordSum "Credential"}, in either
 * spelling ({@code Credential.hs:327-343} at {@code d93c6546}); and the pre-Conway
 * move_instantaneous_reward record {@code [pot, distribution / coin]} is read as {@code
 * decodeRecordNamed "MIRCert" (const 2)} ({@code Shelley/TxCert.hs}, {@code BaseTypes}-level
 * record helper {@code Decoding/Decoder.hs}), so a definite header of the wrong arity is refused
 * ({@code matchSize}) and an indefinite one must end on the break. Hand-built bytes.
 */
class ConwayRequiredSignersAndMirRecordsTest {

  private static final String ADDR = "581d e0" + "11".repeat(28);
  private static final String CRED = "82 00 " + h28("11");

  // ---- required_signers: the credential arm ----

  private static byte[] txWithSigners(String signers) {
    String body =
        IndefHex.body(1, "81 82 " + h32("ab") + " 00", "81 a2 00 " + ADDR + " 01 01", "0e " + signers);
    return hex("84 ", body, " a0 f5 f6");
  }

  @Test
  void anIndefiniteCredentialInRequiredSignersIsReadAndItsKeyHashKept() {
    for (String credential : new String[] {"9f 00 " + h28("22") + " ff", "82 00 " + h28("22")}) {
      var tx = ConwayTx.decodeTransaction(txWithSigners("81 " + credential)).body();
      assertEquals(1, tx.requiredSigners().size(), credential);
    }
    assertEquals(
        0,
        ConwayTx.decodeTransaction(txWithSigners("81 9f 01 " + h28("22") + " ff"))
            .body()
            .requiredSigners()
            .size(),
        "a script credential needs no vkey witness");
  }

  @Test
  void aCredentialWithAnExcessTermOrAWrongDefiniteArityIsRefused() {
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithSigners("81 9f 00 " + h28("22") + " 00 ff")));
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithSigners("81 83 00 " + h28("22") + " 00")));
  }

  // ---- move_instantaneous_reward ----

  private static byte[] mirCert(String mir) {
    return hex("a1 04 81 82 06 ", mir);
  }

  @Test
  void anIndefiniteMirRecordIsReadInBothShapes() {
    var cross = StakeDelegationCerts.fromTxBody(mirCert("9f 00 05 ff")).mirMoves();
    assertEquals(1, cross.size());
    assertTrue(cross.get(0).isCrossPot());
    assertEquals(5, cross.get(0).crossPotCoin().getAsLong());
    var toRewards = StakeDelegationCerts.fromTxBody(mirCert("9f 01 a1 " + CRED + " 07 ff")).mirMoves();
    assertEquals(1, toRewards.get(0).rewardDeltas().size());
    // the definite twins still read
    assertEquals(1, StakeDelegationCerts.fromTxBody(mirCert("82 00 05")).mirMoves().size());
    assertEquals(
        1, StakeDelegationCerts.fromTxBody(mirCert("82 01 a1 " + CRED + " 07")).mirMoves().size());
  }

  @Test
  void aMirRecordOfTheWrongArityOrWithAnExcessTermIsRefused() {
    assertThrows(RuntimeException.class, () -> StakeDelegationCerts.fromTxBody(mirCert("83 00 05 00")));
    assertThrows(RuntimeException.class, () -> StakeDelegationCerts.fromTxBody(mirCert("81 00")));
    assertThrows(
        RuntimeException.class, () -> StakeDelegationCerts.fromTxBody(mirCert("9f 00 05 00 ff")));
    assertThrows(RuntimeException.class, () -> StakeDelegationCerts.fromTxBody(mirCert("9f 00 05")));
  }
}
