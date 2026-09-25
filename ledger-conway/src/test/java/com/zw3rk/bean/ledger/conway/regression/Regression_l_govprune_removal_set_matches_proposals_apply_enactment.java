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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>L-GOVPRUNE</b>, the removal-set half: which proposals an epoch boundary takes
 * out of the tabled set. Upstream {@code proposalsApplyEnactment} (cardano-ledger {@code
 * a8202cd7f3}, {@code Conway/Governance/Proposals.hs:492-556}) removes the expired ids with their
 * descendants first, then each enacted id with — for a chaining purpose — its siblings (the other
 * children of the same root) and their descendants.
 */
final class Regression_l_govprune_removal_set_matches_proposals_apply_enactment {

  private static GovActionId id(int b) {
    byte[] tx = new byte[32];
    Arrays.fill(tx, (byte) b);
    return new GovActionId(tx, 0);
  }

  private static ProposalProcedure proposal(GovAction a) {
    return new ProposalProcedure(100L, new byte[29], a, Optional.empty());
  }

  private static GovAction pc(Optional<GovActionId> parent) {
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(16).writeUInt(1).toByteArray();
    return new GovAction.ParameterChange(parent, update, Optional.empty());
  }

  private static GovAction hf(Optional<GovActionId> parent) {
    return new GovAction.HardForkInitiation(parent, new ProtocolVersion(11, 0));
  }

  private static final GovActionId PC_A = id(0x0A); // root child
  private static final GovActionId PC_B = id(0x0B); // root child (sibling of A)
  private static final GovActionId PC_B1 = id(0xB1); // child of B
  private static final GovActionId PC_A1 = id(0xA1); // child of A
  private static final GovActionId HF = id(0x0F); // root child, other purpose
  private static final GovActionId INFO = id(0x01);
  private static final GovActionId TW = id(0x02);

  private static GovState state() {
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(PC_A, proposal(pc(Optional.empty())));
    tabled.put(PC_B, proposal(pc(Optional.empty())));
    tabled.put(PC_B1, proposal(pc(Optional.of(PC_B))));
    tabled.put(PC_A1, proposal(pc(Optional.of(PC_A))));
    tabled.put(HF, proposal(hf(Optional.empty())));
    tabled.put(INFO, proposal(new GovAction.InfoAction()));
    tabled.put(TW, proposal(new GovAction.TreasuryWithdrawals(List.of(), 5L)));
    return GovState.seeded(tabled, Map.of());
  }

  @Test
  void enactingARootChildDropsItsSiblingsWithTheirDescendantsButKeepsItsChildren() {
    Set<GovActionId> removed = state().idsRemovedByEnactment(List.of(PC_A), List.of());
    assertEquals(
        Set.of(PC_A, PC_B, PC_B1),
        removed,
        "A enacts; its sibling B and B's child B1 can never chain again; A's child A1 now chains"
            + " from the new root and stays; the hard fork is another purpose and stays");
  }

  @Test
  void anExpiredActionTakesItsDescendantsWithIt() {
    Set<GovActionId> removed = state().idsRemovedByEnactment(List.of(), List.of(PC_B));
    assertEquals(Set.of(PC_B, PC_B1), removed);
  }

  @Test
  void nonChainingActionsGoAloneWhenEnacted() {
    Set<GovActionId> removed = state().idsRemovedByEnactment(List.of(TW, INFO), List.of());
    assertEquals(
        Set.of(TW, INFO),
        removed,
        "TreasuryWithdrawals and InfoAction have no purpose chain: they have no siblings");
  }

  @Test
  void removeProposalsKeepsTheSurvivorsInTablingOrder() {
    GovState s = state();
    GovState pruned = s.removeProposals(s.idsRemovedByEnactment(List.of(PC_A), List.of()));
    assertEquals(List.of(PC_A1, HF, INFO, TW), List.copyOf(pruned.tabledProposals().keySet()));
  }
}
