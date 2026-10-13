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

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link GovState#actionsWithDRepVotes} names exactly the actions {@link GovState#withoutDRepVotes}
 * changes: the actions upstream's {@code cleanupProposalVotes} takes a key out of (cardano-ledger
 * {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:619-625},
 * {@code gasDRepVotes} without the unregistered DReps). A fold with an undo record reads it before
 * the removal (defect T8, the node's governance fold): an action it misses loses its votes for good
 * on a rollback.
 */
final class GovStateActionsWithDRepVotesTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final GovActionId X = new GovActionId(filled(32, 0x01), 0);
  private static final GovActionId Y = new GovActionId(filled(32, 0x02), 0);
  private static final GovActionId Z = new GovActionId(filled(32, 0x03), 0);
  private static final GovActionId UNVOTED = new GovActionId(filled(32, 0x04), 0);

  private static final Credential D = Credential.keyHash(filled(28, 0xD1));
  private static final Credential E = Credential.keyHash(filled(28, 0xE1));
  private static final Voter D_VOTER = new Voter(Role.DREP_KEY, D.hash());
  private static final Voter D_AS_SCRIPT = new Voter(Role.DREP_SCRIPT, D.hash());
  private static final Voter E_VOTER = new Voter(Role.DREP_KEY, E.hash());
  private static final Voter POOL_WITH_DS_HASH = new Voter(Role.POOL_KEY, D.hash());

  /**
   * D votes on X and, in a later fold (an overlay table), on Z; E votes on Y and Z; on Y the only
   * voters with D's hash are a script DRep and a pool.
   */
  private static GovState state() {
    ProposalProcedure info =
        new ProposalProcedure(1L, new byte[29], new GovAction.InfoAction(), Optional.empty());
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    for (GovActionId id : List.of(X, Y, Z, UNVOTED)) {
      tabled.put(id, info);
    }
    GovState seeded =
        GovState.seeded(
            tabled,
            Map.of(
                X, Map.of(D_VOTER, Vote.YES),
                Y, Map.of(E_VOTER, Vote.NO, D_AS_SCRIPT, Vote.YES, POOL_WITH_DS_HASH, Vote.YES),
                Z, Map.of(E_VOTER, Vote.YES)));
    return seeded.applyTx(
        filled(32, 0x09),
        new Governance.TxGovernance(List.of(), Map.of(D_VOTER, Map.of(Z, Vote.ABSTAIN))));
  }

  private static Set<GovActionId> changedBy(GovState before, List<Credential> dreps) {
    GovState after = before.withoutDRepVotes(dreps);
    Set<GovActionId> changed = new LinkedHashSet<>();
    for (GovActionId id : before.tabledProposals().keySet()) {
      if (!before.votesFor(id).equals(after.votesFor(id))) {
        changed.add(id);
      }
    }
    return changed;
  }

  @Test
  void itNamesTheActionsTheRemovalChangesAndNoOthers() {
    GovState s = state();
    assertEquals(Set.of(X, Z), s.actionsWithDRepVotes(List.of(D)), "a flat and an overlay table");
    assertEquals(changedBy(s, List.of(D)), s.actionsWithDRepVotes(List.of(D)));
    assertEquals(Set.of(Y, Z), s.actionsWithDRepVotes(List.of(E)));
    assertEquals(changedBy(s, List.of(E)), s.actionsWithDRepVotes(List.of(E)));
    assertEquals(Set.of(X, Y, Z), s.actionsWithDRepVotes(List.of(D, E)));
    assertEquals(changedBy(s, List.of(D, E)), s.actionsWithDRepVotes(List.of(D, E)));
  }

  /** The valid neighbour: a DRep without a vote, and no DRep at all, name nothing. */
  @Test
  void aDRepWithoutAVoteNamesNothing() {
    GovState s = state();
    Credential stranger = Credential.keyHash(filled(28, 0x77));
    assertEquals(Set.of(), s.actionsWithDRepVotes(List.of(stranger)));
    assertEquals(Set.of(), s.actionsWithDRepVotes(List.of()));
    assertEquals(Set.of(), GovState.EMPTY.actionsWithDRepVotes(List.of(D)));
    assertEquals(
        Set.of(Y),
        s.actionsWithDRepVotes(List.of(Credential.scriptHash(D.hash()))),
        "the script DRep with D's hash is another DRep; the pool with that hash is no DRep");
  }
}
