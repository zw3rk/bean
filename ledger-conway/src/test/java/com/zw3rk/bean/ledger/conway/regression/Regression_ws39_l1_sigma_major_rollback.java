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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS37 L1, σ half. The listener hands the crossing to {@link LedgerState} after the crossing block
 * N is committed, when no undo frame is open. The migration and the major belong to block N
 * (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:371-375}, {@code
 * Conway/Rules/HardFork.hs:74-102}): a rollback to N keeps them, a rollback below N restores the
 * bootstrap-phase sets and major 9 ({@code Conway/Rules/Deleg.hs:291,366-368}).
 */
final class Regression_ws39_l1_sigma_major_rollback {

  private static final Credential STAKER = key(0x11);
  private static final Credential D1 = key(0x21);
  private static final Credential D2 = key(0x22);
  private static final LedgerPoint P10 = new LedgerPoint(10, hash(0x01));
  private static final LedgerPoint P20 = new LedgerPoint(20, hash(0x02));
  private static final LedgerPoint P30 = new LedgerPoint(30, hash(0x03));

  /** S → D1 at block 10, S → D2 at block 20 (PV9 keeps S in D1), the crossing after block 20. */
  private static LedgerState crossedAfterBlock20() {
    LedgerState ledger = new LedgerState();
    // D1 and D2 are registered DReps: the crossing below names both.
    ledger.seedDRepDeposits(Map.of(D1, 500_000_000L, D2, 500_000_000L));
    ledger.enableJournal(10);
    block(ledger, P10, move(STAKER, D1));
    block(ledger, P20, move(STAKER, D2));
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D1), "fixture: PV9 keeps S in D1's set");
    ledger.setDRepDelegationProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR, Set.of(D1, D2));
    assertTrue(ledger.delegatorsOf(D1).isEmpty(), "fixture: the crossing rebuilds the sets");
    block(ledger, P30);
    return ledger;
  }

  @Test
  void aRollbackToTheCrossingBlockKeepsTheMigration() {
    LedgerState ledger = crossedAfterBlock20();

    ledger.rollbackTo(P20);

    assertTrue(ledger.delegatorsOf(D1).isEmpty(), "block 20 carried the crossing");
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D2));
    assertEquals(VoteDelegationState.POST_BOOTSTRAP_MAJOR, ledger.drepDelegationProtocolMajor());
  }

  @Test
  void aRollbackBelowTheCrossingBlockRestoresTheBootstrapMajor() {
    LedgerState ledger = crossedAfterBlock20();

    ledger.rollbackTo(P10);

    assertEquals(
        VoteDelegationState.CONWAY_GENESIS_MAJOR,
        ledger.drepDelegationProtocolMajor(),
        "the major the crossing replaced comes back with the block that carried it");
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D1));
    // The re-folded block 20 must use the PV9 rule again: S stays in D1's set.
    block(ledger, new LedgerPoint(20, hash(0x04)), move(STAKER, D2));
    assertEquals(
        Set.of(STAKER),
        ledger.delegatorsOf(D1),
        "below the crossing the index folds with the bootstrap rule (Deleg.hs:366-368)");
  }

  private static void block(
      LedgerState ledger, LedgerPoint point, StakeDelegationCerts.TxStakeCerts... certs) {
    ledger.beginBlock(point);
    for (StakeDelegationCerts.TxStakeCerts c : certs) {
      ledger.applyStakeCerts(c);
    }
    ledger.commitBlock();
  }

  private static StakeDelegationCerts.TxStakeCerts move(Credential staker, Credential drep) {
    return new StakeDelegationCerts.TxStakeCerts(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        Map.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(new StakeDelegationCerts.DRepDelegatorChange.Move(staker, drep)));
  }

  private static Credential key(int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return Credential.keyHash(h);
  }

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) b);
    return h;
  }
}
