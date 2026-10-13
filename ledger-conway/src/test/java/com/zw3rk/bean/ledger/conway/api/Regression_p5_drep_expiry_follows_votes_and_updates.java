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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.bytes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.credentialed;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepRegistration;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepUpdate;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepVotes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.neutral;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.rational;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.voteDelegation;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * P5: in the accounting projection a DRep's expiry moves when the DRep votes and when it sends
 * {@code update_drep}, as on the chain. A DRep that did either is still counted when its
 * registration alone would have expired it: its No, or its silence, stays in the denominator.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/} (the
 * relays' {@code cardano-ledger-conway-1.22.1.0} has the same text; its line numbers are in
 * brackets):
 *
 * <ul>
 *   <li>a DRep's vote sets its {@code drepExpiry} to {@code epoch + dRepActivity - dormant}: {@code
 *       updateVotingDRepExpiries}, {@code Rules/Certs.hs:281-300} [277-296], with {@code
 *       computeDRepExpiry}, {@code Rules/GovCert.hs:294-306} [297-309];
 *   <li>{@code update_drep} sets the same value: {@code Rules/GovCert.hs:256-270} [259-273];
 *   <li>{@code reg_drep} sets the expiry of a new DRep: {@code Rules/GovCert.hs:210-232} [213-235];
 *   <li>RATIFY leaves a DRep out of both sides of the ratio when {@code reCurrentEpoch >
 *       drepExpiry}, and counts a DRep that did not vote in the total only: {@code
 *       Rules/Ratify.hs:264-272} [264-272].
 * </ul>
 *
 * <p>Every transaction is a hand-built body ({@link ProjectionGovernanceChain}). The ratio is the
 * projection's own, read through {@code actionTally}; the completed epoch it is tallied for is one
 * behind the epoch of the state.
 */
final class Regression_p5_drep_expiry_follows_votes_and_updates {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final Credential NO_STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential YES_STAKER = Credential.keyHash(bytes(28, 0x76));
  private static final Credential NO_DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential YES_DREP = Credential.keyHash(bytes(28, 0x78));

  private static final long NO_STAKE = 9L;
  private static final long YES_STAKE = 5L;

  /** Conway is entered here, and the first DRep registers here. */
  private static final long REGISTERED_IN = 10L;

  private static final long DREP_ACTIVITY = 20L;

  /** The epoch the action is tabled and voted in: inside the first DRep's registration term. */
  private static final long VOTED_IN = 25L;

  /** The last completed epoch the registration alone keeps the first DRep in the tally for. */
  private static final long REGISTRATION_EXPIRY = REGISTERED_IN + DREP_ACTIVITY;

  /**
   * The failing half. A DRep registers in epoch 10 and votes No in epoch 25. Its vote moves its
   * expiry to 45, so the tally for completed epoch 31 counts its No. Before the fix the expiry
   * stayed at 30, the DRep was left out, and the ratio was 1 instead of 5/14.
   */
  @Test
  void aDRepThatVotedAfterRegisteringStillCountsAsNo() {
    ProjectionGovernanceChain chain = registeredThenTabled();
    GovActionId action = tabledWithAYes(chain);
    chain.tx(VOTED_IN, drepVotes(action, Map.of(NO_DREP, Vote.NO)));

    chain.emptyTx(REGISTRATION_EXPIRY + 2); // the completed epoch is REGISTRATION_EXPIRY + 1
    LedgerState ledger = ledgerAt(REGISTRATION_EXPIRY + 2);

    assertEquals(
        rational(YES_STAKE, YES_STAKE + NO_STAKE),
        chain.drepRatio(action, ledger),
        "the No of a DRep that voted in epoch 25 is in the total of the tally for epoch 31");
    assertEquals(
        OptionalLong.of(NO_STAKE),
        chain.state().drepVotingPower(neutral(NO_DREP), ledger),
        "and the DRep still has its voting power");

    // The moved expiry is in the checkpoint: a restored state tallies the same.
    byte[] checkpoint = chain.state().encode();
    chain.state(LedgerAccountingGovernanceState.decode(checkpoint));
    assertArrayEquals(checkpoint, chain.state().encode());
    assertEquals(rational(YES_STAKE, YES_STAKE + NO_STAKE), chain.drepRatio(action, ledger));
  }

  /**
   * The same for {@code update_drep}: the DRep does not vote, sends an update in epoch 25, and its
   * silence still counts as a No in the tally for completed epoch 31. Before the fix the update
   * moved nothing.
   */
  @Test
  void aDRepThatSentAnUpdateStillCountsAsNo() {
    ProjectionGovernanceChain chain = registeredThenTabled();
    GovActionId action = tabledWithAYes(chain);
    chain.tx(VOTED_IN, Governance.TxGovernance.EMPTY, drepUpdate(NO_DREP));

    chain.emptyTx(REGISTRATION_EXPIRY + 2);

    assertEquals(
        rational(YES_STAKE, YES_STAKE + NO_STAKE),
        chain.drepRatio(action, ledgerAt(REGISTRATION_EXPIRY + 2)),
        "a DRep that renewed itself in epoch 25 is in the total of the tally for epoch 31");
  }

  /**
   * The valid neighbour: a DRep that neither votes nor updates is counted up to and including the
   * completed epoch {@code registration + dRepActivity}, and left out from the next one on.
   */
  @Test
  void aDRepThatDidNeitherExpiresWithItsRegistration() {
    ProjectionGovernanceChain chain = registeredThenTabled();
    GovActionId action = tabledWithAYes(chain);

    chain.emptyTx(REGISTRATION_EXPIRY + 1); // the completed epoch is REGISTRATION_EXPIRY
    assertEquals(
        rational(YES_STAKE, YES_STAKE + NO_STAKE),
        chain.drepRatio(action, ledgerAt(REGISTRATION_EXPIRY + 1)),
        "still counted for the completed epoch its expiry names");

    chain.emptyTx(REGISTRATION_EXPIRY + 2);
    LedgerState ledger = ledgerAt(REGISTRATION_EXPIRY + 2);
    assertEquals(
        rational(1L, 1L), chain.drepRatio(action, ledger), "left out one completed epoch later");
    assertTrue(chain.state().drepVotingPower(neutral(NO_DREP), ledger).isEmpty());
  }

  /**
   * A checkpoint of the format before this rule holds expiries that no vote and no update moved, so
   * it is refused and not resumed from.
   */
  @Test
  void aCheckpointOfTheFormatWithoutMovedExpiriesIsRefused() {
    ProjectionGovernanceChain chain = registeredThenTabled();
    byte[] formatOne = withFormatVersion(chain.state().encode(), 1L);

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class, () -> LedgerAccountingGovernanceState.decode(formatOne));

    assertTrue(refused.getMessage().contains("format 1"), refused.getMessage());
  }

  // ---- the chain under test ------------------------------------------------------------------

  /** {@link #NO_DREP} registered in epoch 10 with {@link #NO_STAKER} delegated to it. */
  private static ProjectionGovernanceChain registeredThenTabled() {
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.conwayFrom(REGISTERED_IN, DREP_ACTIVITY);
    chain.tx(
        REGISTERED_IN,
        Governance.TxGovernance.EMPTY,
        drepRegistration(NO_DREP),
        voteDelegation(NO_STAKER, credentialed(NO_DREP)));
    return chain;
  }

  /**
   * In epoch 25: an action is tabled, {@link #YES_DREP} registers with {@link #YES_STAKER}
   * delegated to it, and votes Yes. Its own expiry is 45 either way.
   */
  private static GovActionId tabledWithAYes(ProjectionGovernanceChain chain) {
    GovActionId action = chain.table(VOTED_IN, NO_STAKER);
    chain.tx(
        VOTED_IN,
        drepVotes(action, Map.of(YES_DREP, Vote.YES)),
        drepRegistration(YES_DREP),
        voteDelegation(YES_STAKER, credentialed(YES_DREP)));
    return action;
  }

  private static LedgerState ledgerAt(long epoch) {
    Map<Credential, Long> stakes = new LinkedHashMap<>();
    stakes.put(NO_STAKER, NO_STAKE);
    stakes.put(YES_STAKER, YES_STAKE);
    return ProjectionGovernanceChain.ledgerAt(
        epoch, stakes, Map.of(NO_STAKER, POOL, YES_STAKER, POOL));
  }

  /** {@code checkpoint} with its format version (the second top-level field) replaced. */
  private static byte[] withFormatVersion(byte[] checkpoint, long version) {
    CborReader reader = new CborReader(MemorySegment.ofArray(checkpoint));
    long arity = reader.readArrayHeader();
    CborWriter writer = new CborWriter().writeArrayHeader(arity);
    for (long index = 0; index < arity; index++) {
      byte[] field = reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      if (index == 1) {
        writer.writeUInt(version);
      } else {
        writer.writeEncoded(field);
      }
    }
    return writer.toByteArray();
  }
}
