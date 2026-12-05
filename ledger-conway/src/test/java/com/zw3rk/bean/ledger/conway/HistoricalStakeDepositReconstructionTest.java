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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Historical certificate projections retain the amount paid, even after parameter changes. */
final class HistoricalStakeDepositReconstructionTest {
  private static final long OLD_DEPOSIT = 2_000_000L;
  private static final long NEW_DEPOSIT = 1_000_000L;
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x21));
  private static final LedgerPoint A = new LedgerPoint(100, bytes(32, 0x0a));
  private static final LedgerPoint B = new LedgerPoint(101, bytes(32, 0x0b));
  private static final LedgerPoint C = new LedgerPoint(101, bytes(32, 0x0c));

  @Test
  void siblingRefundUsesDepositAtParentAfterKeyDepositDecrease() {
    LedgerState state = new LedgerState();
    state.enableJournal(2);
    state.seedKeyDeposit(OLD_DEPOSIT);
    state.beginBlock(A);
    register(state, OLD_DEPOSIT);
    enactDecrease(state);
    state.commitBlock();

    state.beginBlock(B);
    deregister(state);
    register(state, NEW_DEPOSIT);
    state.commitBlock();

    CertState parent = state.certStateAt(A, List.of(STAKER), List.of()).orElseThrow();
    assertEquals(OLD_DEPOSIT, parent.stakeDeposit(STAKER).orElseThrow());
    assertEquals(NEW_DEPOSIT, state.stakeDepositOf(STAKER).orElseThrow().longValue());
    assertEquals(NEW_DEPOSIT, state.snapshot().keyDeposit());
    assertDoesNotThrow(
        () -> refundValidator(parent).applyTransaction(refund(C, OLD_DEPOSIT), witnesses()));
    assertThrows(
        ValidationException.class,
        () -> refundValidator(parent).applyTransaction(refund(C, NEW_DEPOSIT), witnesses()),
        "the current parameter cannot replace the historical deposit");

    state.rollbackTo(A);
    assertEquals(OLD_DEPOSIT, state.stakeDepositOf(STAKER).orElseThrow().longValue());
    state.beginBlock(C);
    deregister(state);
    state.commitBlock();
    assertEquals(
        OptionalLong.of(OLD_DEPOSIT),
        state.certStateAt(A, List.of(STAKER), List.of()).orElseThrow().stakeDeposit(STAKER));
  }

  @Test
  void bootstrapDepositSurvivesDeregistrationAndReregistrationInChild() {
    LedgerState state = new LedgerState();
    state.seedDelegations(Map.of(STAKER, bytes(28, 0x31)));
    state.seedStakeDeposits(Map.of(STAKER, OLD_DEPOSIT));
    state.enableJournal(2);
    state.beginBlock(A);
    enactDecrease(state);
    state.commitBlock();
    state.beginBlock(B);
    deregister(state);
    register(state, NEW_DEPOSIT);
    deregister(state);
    state.commitBlock();

    CertState parent = state.certStateAt(A, List.of(STAKER), List.of()).orElseThrow();
    assertEquals(OLD_DEPOSIT, parent.stakeDeposit(STAKER).orElseThrow());
    assertDoesNotThrow(
        () -> refundValidator(parent).applyTransaction(refund(C, OLD_DEPOSIT), witnesses()));
    assertEquals(java.util.Optional.empty(), state.stakeDepositOf(STAKER));
  }

  private static void enactDecrease(LedgerState state) {
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(5).writeUInt(NEW_DEPOSIT).toByteArray();
    state.applyEnactedParameterUpdates(1, List.of(update));
  }

  private static void register(LedgerState state, long deposit) {
    state.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(STAKER), List.of(), List.of(), List.of(), Map.of(STAKER, deposit)));
  }

  private static void deregister(LedgerState state) {
    state.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(), List.of(STAKER), List.of(), List.of()));
  }

  private static LedgerValidator refundValidator(CertState parent) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input(), UtxoEntry.ofCoin(10_000_000L));
    LedgerValidator validator =
        new LedgerValidator(utxo, new ProtocolParams(0, 0, NEW_DEPOSIT, 0, 0, 0));
    validator.setCertState(parent);
    return validator;
  }

  private static Transaction refund(LedgerPoint sibling, long amount) {
    Certificates certs =
        new Certificates(
            0, 0, false, 0, amount,
            List.of(new Cert.UnRegStaking(STAKER, OptionalLong.of(amount))));
    return new Transaction(
        sibling.hash(),
        List.of(input()),
        List.of(
            new Transaction.Output(
                com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
                Transaction.Value.ada(10_000_000L + amount - 1_000_000L))),
        1_000_000L,
        0,
        0,
        certs);
  }

  private static Transaction.Input input() {
    return new Transaction.Input(bytes(32, 0x41), 0);
  }

  private static WitnessSet witnesses() {
    return new WitnessSet(List.of());
  }

  private static byte[] bytes(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
