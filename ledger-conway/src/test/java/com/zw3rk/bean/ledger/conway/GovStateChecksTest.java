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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The HE-B3 state-dependent GOV checks ({@link GovStateChecks}). Each is exercised positive (valid
 * state → no divergence) and negative (the violation is detected) — the controlled-state reject
 * vectors the live monitor's flip is gated on.
 */
final class GovStateChecksTest {

  private static GovActionId actionId(int b, int idx) {
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) b);
    return new GovActionId(txId, idx);
  }

  private static TxGovernance voteOn(GovActionId id) {
    Voter drep = new Voter(Role.DREP_KEY, filled(28, 0x09));
    return new TxGovernance(List.of(), Map.of(drep, Map.of(id, Vote.YES)));
  }

  private static byte[] rewardAccount(int hashByte, boolean script) {
    byte[] acct = new byte[29];
    acct[0] = (byte) (script ? 0xF0 : 0xE0); // stake address header; bit 0x10 = script
    System.arraycopy(filled(28, hashByte), 0, acct, 1, 28);
    return acct;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  // ---- GovActionsDoNotExist ------------------------------------------------------------------

  @Test
  void voteOnKnownActionIsAccepted() {
    GovActionId known = actionId(0x01, 0);
    assertTrue(
        GovStateChecks.votesOnUnknownActions(voteOn(known), Set.of(known)).isEmpty(),
        "a vote on a tabled action is fine");
  }

  @Test
  void voteOnUnknownActionIsFlagged() {
    GovActionId known = actionId(0x01, 0);
    GovActionId unknown = actionId(0x02, 0);
    List<GovStateChecks.Divergence> d =
        GovStateChecks.votesOnUnknownActions(voteOn(unknown), Set.of(known));
    assertEquals(1, d.size());
    assertEquals("GovActionsDoNotExist", d.get(0).rule());
  }

  @Test
  void emptyKnownSetDisablesTheCheck() {
    assertTrue(
        GovStateChecks.votesOnUnknownActions(voteOn(actionId(0x02, 0)), Set.of()).isEmpty(),
        "an unseeded known-set is fail-open (no false reject)");
  }

  // ---- VotingOnExpiredGovAction --------------------------------------------------------------

  @Test
  void voteOnLiveActionIsAccepted() {
    GovActionId id = actionId(0x03, 0);
    // proposed epoch 10, lifetime 6 → expires after epoch 16; voting in epoch 16 is still live.
    assertTrue(GovStateChecks.votesOnExpiredActions(voteOn(id), Map.of(id, 10L), 6, 16).isEmpty());
  }

  @Test
  void voteOnExpiredActionIsFlagged() {
    GovActionId id = actionId(0x03, 0);
    List<GovStateChecks.Divergence> d =
        GovStateChecks.votesOnExpiredActions(voteOn(id), Map.of(id, 10L), 6, 17);
    assertEquals(1, d.size());
    assertEquals("VotingOnExpiredGovAction", d.get(0).rule());
  }

  // ---- InvalidPrevGovActionId ----------------------------------------------------------------

  private static ProposalProcedure paramChange(Optional<GovActionId> prev) {
    return new ProposalProcedure(
        1000,
        rewardAccount(0x11, false),
        new GovAction.ParameterChange(prev, new byte[] {(byte) 0xA0}, Optional.empty()));
  }

  @Test
  void prevActionIdChainingFromRootIsAccepted() {
    GovActionId root = actionId(0x04, 0);
    GovStateChecks.PrevRoots roots =
        new GovStateChecks.PrevRoots(
            Optional.of(root), Optional.empty(), Optional.empty(), Optional.empty());
    assertTrue(
        GovStateChecks.invalidPrevActionIds(
                List.of(paramChange(Optional.of(root))), roots, Set.of())
            .isEmpty());
  }

  @Test
  void prevActionIdChainingFromATabledSiblingIsAccepted() {
    GovActionId root = actionId(0x04, 0);
    GovActionId sibling = actionId(0x05, 0);
    GovStateChecks.PrevRoots roots =
        new GovStateChecks.PrevRoots(
            Optional.of(root), Optional.empty(), Optional.empty(), Optional.empty());
    assertTrue(
        GovStateChecks.invalidPrevActionIds(
                List.of(paramChange(Optional.of(sibling))), roots, Set.of(sibling))
            .isEmpty(),
        "a proposal may chain from a tabled sibling, not only the enacted root");
  }

  @Test
  void prevActionIdNotMatchingRootOrSiblingIsFlagged() {
    GovActionId root = actionId(0x04, 0);
    GovActionId bogus = actionId(0x06, 0);
    GovStateChecks.PrevRoots roots =
        new GovStateChecks.PrevRoots(
            Optional.of(root), Optional.empty(), Optional.empty(), Optional.empty());
    List<GovStateChecks.Divergence> d =
        GovStateChecks.invalidPrevActionIds(
            List.of(paramChange(Optional.of(bogus))), roots, Set.of());
    assertEquals(1, d.size());
    assertEquals("InvalidPrevGovActionId", d.get(0).rule());
  }

  @Test
  void genesisRootAcceptsAnEmptyPrev() {
    assertTrue(
        GovStateChecks.invalidPrevActionIds(
                List.of(paramChange(Optional.empty())), GovStateChecks.PrevRoots.GENESIS, Set.of())
            .isEmpty(),
        "the first action of a lineage points at genesis (empty)");
  }

  @Test
  void nonChainingActionsAreNeverFlagged() {
    // InfoAction carries no prevActionId — it must never be a InvalidPrevGovActionId divergence.
    ProposalProcedure info =
        new ProposalProcedure(1000, rewardAccount(0x11, false), new GovAction.InfoAction());
    assertTrue(
        GovStateChecks.invalidPrevActionIds(
                List.of(info), GovStateChecks.PrevRoots.GENESIS, Set.of())
            .isEmpty());
  }

  // ---- ProposalReturnAccountDoesNotExist -----------------------------------------------------

  @Test
  void registeredReturnAccountIsAccepted() {
    CertState cs =
        CertState.EMPTY.registerStakeKey(Credential.keyHash(filled(28, 0x11)), 2_000_000L);
    ProposalProcedure p =
        new ProposalProcedure(1000, rewardAccount(0x11, false), new GovAction.InfoAction());
    assertTrue(GovStateChecks.unregisteredReturnAccounts(List.of(p), cs).isEmpty());
  }

  @Test
  void unregisteredReturnAccountIsFlagged() {
    CertState cs = CertState.EMPTY; // nothing registered
    ProposalProcedure p =
        new ProposalProcedure(1000, rewardAccount(0x11, false), new GovAction.InfoAction());
    List<GovStateChecks.Divergence> d = GovStateChecks.unregisteredReturnAccounts(List.of(p), cs);
    assertEquals(1, d.size());
    assertEquals("ProposalReturnAccountDoesNotExist", d.get(0).rule());
  }

  @Test
  void nullCertStateDisablesTheReturnAccountCheck() {
    ProposalProcedure p =
        new ProposalProcedure(1000, rewardAccount(0x11, false), new GovAction.InfoAction());
    assertTrue(
        GovStateChecks.unregisteredReturnAccounts(List.of(p), null).isEmpty(),
        "no cert state ⇒ fail-open (no false reject before the seed lands)");
  }
}
