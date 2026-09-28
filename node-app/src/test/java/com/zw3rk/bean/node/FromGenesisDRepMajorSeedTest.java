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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A from-genesis fold whose Shelley genesis protocol major is already 10 or 12 must fold the first
 * certificates at that major. {@link FullNodeMain#seedFromGenesisDRepMajor} reads {@link
 * ShelleyGenesis#protocolMajor()}, the same value {@link FullNodeMain#armFromGenesisMempool} passes
 * to {@link FullNodeMain#seedMempoolProtocolMajor}. The ledger listener is attached later in {@link
 * ValidationStage}, so this seed must not depend on it. Major 9 remains only when genesis is absent
 * or the major is not positive. At major 9 a re-delegation only inserts, so D1 keeps the staker.
 */
final class FromGenesisDRepMajorSeedTest {

  @ParameterizedTest
  @ValueSource(ints = {10, 12})
  void genesisMajorDoesNotLeaveTheStakerInD1(int genesisMajor) {
    GovernanceTracker tracker = new GovernanceTracker();
    LedgerStateTracker ledgerTracker = new LedgerStateTracker();
    LedgerState ledger = ledgerTracker.ledgerState();
    // ValidationStage attaches the listener later. Do not attach it here.
    FullNodeMain.seedFromGenesisDRepMajor(tracker, ledgerTracker, Optional.of(genesis(genesisMajor)));

    int trackerMajorBefore = tracker.delegationState().enactedMajor();
    int ledgerMajorBefore = ledger.drepDelegationProtocolMajor();

    byte[] s = filled(0x11);
    byte[] d1 = filled(0x21);
    byte[] d2 = filled(0x22);
    Credential staker = Credential.keyHash(s);
    Credential oldDrep = Credential.keyHash(d1);
    Credential newDrep = Credential.keyHash(d2);
    fold(tracker, ledger, regBody(d1));
    fold(tracker, ledger, regBody(d2));
    fold(tracker, ledger, voteBody(s, d1));
    fold(tracker, ledger, voteBody(s, d2));

    VoteDelegationState vote = tracker.delegationState();
    assertAll(
        () ->
            assertFalse(
                vote.delegatorsOf(oldDrep).contains(staker),
                "genesis major " + genesisMajor + " must not leave the staker in D1"),
        () ->
            assertFalse(
                ledger.delegatorsOf(oldDrep).contains(staker),
                "ledger index at genesis major "
                    + genesisMajor
                    + " must not leave the staker in D1"),
        () ->
            assertTrue(
                vote.delegatorsOf(newDrep).contains(staker),
                "D2 holds the staker after the move"),
        () ->
            assertTrue(
                ledger.delegatorsOf(newDrep).contains(staker),
                "ledger index moves the staker to D2"),
        () ->
            assertEquals(
                genesisMajor,
                trackerMajorBefore,
                "tracker shows the genesis major before the first cert"),
        () ->
            assertEquals(
                genesisMajor,
                ledgerMajorBefore,
                "ledger index shows the genesis major before the first cert"));
  }

  @Test
  void absentGenesisOrNonPositiveMajorKeepsConwayGenesisMajorNine() {
    for (Optional<ShelleyGenesis> genesis :
        java.util.List.of(
            Optional.<ShelleyGenesis>empty(), Optional.of(genesis(0)), Optional.of(genesis(-1)))) {
      GovernanceTracker tracker = new GovernanceTracker();
      LedgerStateTracker ledgerTracker = new LedgerStateTracker();
      LedgerState ledger = ledgerTracker.ledgerState();
      FullNodeMain.seedFromGenesisDRepMajor(tracker, ledgerTracker, genesis);

      byte[] s = filled(0x31);
      byte[] d1 = filled(0x41);
      byte[] d2 = filled(0x42);
      Credential staker = Credential.keyHash(s);
      Credential oldDrep = Credential.keyHash(d1);
      fold(tracker, ledger, regBody(d1));
      fold(tracker, ledger, regBody(d2));
      fold(tracker, ledger, voteBody(s, d1));
      fold(tracker, ledger, voteBody(s, d2));

      assertTrue(
          tracker.delegationState().delegatorsOf(oldDrep).contains(staker),
          "major 9 only inserts, so D1 keeps the staker");
      assertTrue(ledger.delegatorsOf(oldDrep).contains(staker));
      assertEquals(
          VoteDelegationState.CONWAY_GENESIS_MAJOR, tracker.delegationState().enactedMajor());
      assertEquals(
          VoteDelegationState.CONWAY_GENESIS_MAJOR, ledger.drepDelegationProtocolMajor());
    }
  }

  private static void fold(GovernanceTracker tracker, LedgerState ledger, byte[] body) {
    tracker.applyTxBody(body);
    ledger.applyStakeCerts(StakeDelegationCerts.fromTxBody(body));
  }

  private static ShelleyGenesis genesis(int protocolMajor) {
    Ratio zero = new Ratio(BigInteger.ZERO, BigInteger.ONE);
    return new ShelleyGenesis(
        164L,
        "Testnet",
        86_400L,
        1L,
        0.05,
        108L,
        129_600L,
        62L,
        5L,
        45_000_000_000_000_000L,
        "2026-01-01T00:00:00Z",
        protocolMajor,
        0,
        0.0,
        zero,
        zero,
        zero,
        150L,
        Map.of(),
        Map.of());
  }

  private static byte[] regBody(byte[] drep) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(drep)
        .writeUInt(500_000_000L)
        .writeNull()
        .toByteArray();
  }

  private static byte[] voteBody(byte[] staker, byte[] drep) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(9)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(drep)
        .toByteArray();
  }

  private static byte[] filled(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return hash;
  }
}
