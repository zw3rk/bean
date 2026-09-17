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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * DEF-06 / DEF-08: Governance decode hardening.
 *
 * <ul>
 *   <li>DEF-06: Voter arity must be exactly 2 and voter credential hash must be exactly 28 bytes.
 *   <li>DEF-06: GovActionId arity must be 2, txId must be exactly 32 bytes, index must fit in
 *       uint16.
 *   <li>DEF-08: TreasuryWithdrawals map must enforce no duplicate reward account keys, and reward
 *       accounts must be 29 bytes.
 * </ul>
 */
class Regression_def06_def08_governance_decode_hardening {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborReader reader(byte[] b) {
    return new CborReader(MemorySegment.ofArray(b));
  }

  @Test
  void rejectsVoterWithWrongArity() {
    // 3-element array voter
    byte[] votes =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(3)
            .writeUInt(2)
            .writeBytes(filled(28, 0xAB))
            .writeUInt(0)
            .writeMapHeader(0)
            .toByteArray();
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class, () -> Governance.decodeVotingProcedures(reader(votes)));
    assertTrue(ex.getMessage().contains("voter must be a 2-element array"), ex.getMessage());
  }

  @Test
  void rejectsVoterWithWrongHashLength() {
    // 32-byte hash instead of 28-byte
    byte[] votes =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeBytes(filled(32, 0xAB))
            .writeMapHeader(0)
            .toByteArray();
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class, () -> Governance.decodeVotingProcedures(reader(votes)));
    assertTrue(ex.getMessage().contains("voter hash must be 28 bytes"), ex.getMessage());
  }

  @Test
  void rejectsGovActionIdWithWrongArity() {
    byte[] votes =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeBytes(filled(28, 0xAB))
            .writeMapHeader(1)
            .writeArrayHeader(3)
            .writeBytes(filled(32, 0xCD))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeNull()
            .toByteArray();
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class, () -> Governance.decodeVotingProcedures(reader(votes)));
    assertTrue(
        ex.getMessage().contains("gov_action_id must be a 2-element array"), ex.getMessage());
  }

  @Test
  void rejectsGovActionIdWithWrongTxIdLength() {
    byte[] votes =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeBytes(filled(28, 0xAB))
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(28, 0xCD)) // 28 bytes instead of 32
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeNull()
            .toByteArray();
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class, () -> Governance.decodeVotingProcedures(reader(votes)));
    assertTrue(
        ex.getMessage().contains("governance action transaction id must be 32 bytes"),
        ex.getMessage());
  }

  @Test
  void rejectsDuplicateTreasuryWithdrawalAccounts() {
    byte[] acct = filled(29, 0xE0);
    byte[] proposals =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(1_000_000L)
            .writeBytes(filled(29, 0xE1))
            .writeArrayHeader(
                3) // [2, prev/nil, {* reward_account => coin}, guardrail/nil] -> wait, tag 2 is
                   // TreasuryWithdrawals
            .writeUInt(2)
            .writeMapHeader(2) // 2 entries with the SAME account
            .writeBytes(acct)
            .writeUInt(500_000L)
            .writeBytes(acct)
            .writeUInt(500_000L)
            .writeNull() // guardrail nil
            .writeArrayHeader(2)
            .writeBytes(filled(8, 0x01))
            .writeBytes(filled(32, 0x02))
            .toByteArray();
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> Governance.decodeProposalProcedures(reader(proposals)));
    assertTrue(
        ex.getMessage().contains("duplicate reward account in treasury withdrawals"),
        ex.getMessage());
  }

  @Test
  void rejectsTreasuryWithdrawalAccountWrongLength() {
    byte[] acct = filled(28, 0xE0); // 28 bytes instead of 29
    byte[] proposals =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(1_000_000L)
            .writeBytes(filled(29, 0xE1))
            .writeArrayHeader(3)
            .writeUInt(2)
            .writeMapHeader(1)
            .writeBytes(acct)
            .writeUInt(500_000L)
            .writeNull()
            .writeArrayHeader(2)
            .writeBytes(filled(8, 0x01))
            .writeBytes(filled(32, 0x02))
            .toByteArray();
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> Governance.decodeProposalProcedures(reader(proposals)));
    assertTrue(
        ex.getMessage().contains("treasury withdrawal reward_account must be 29 bytes"),
        ex.getMessage());
  }
}
