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
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * CBOR-DEPTH: a governance action's vote table gains one overlay layer per block that votes on it,
 * and only a restart or a rollback flattens the chain. The overlay lookup recursed into its base,
 * so a voter who votes in each of tens of thousands of blocks (one cheap vote transaction per
 * block, within the action's six-epoch lifetime on mainnet) made the next NEW voter's lookup — run
 * by block apply when it folds that vote — overflow the stack. The lookup is now a loop.
 */
final class Regression_deep_gov_vote_overlay {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] txId(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) (i >>> 24);
    id[1] = (byte) (i >>> 16);
    id[2] = (byte) (i >>> 8);
    id[3] = (byte) i;
    id[31] = 1;
    return id;
  }

  /** (-) 50 000 one-vote blocks, then a new voter, fold and read on a 512 KiB stack. */
  @Test
  void aNewVoterAfterFiftyThousandVotingBlocksFoldsOnA512KiBStack() throws Exception {
    byte[] proposingTx = filled(32, 0x01);
    GovActionId id = new GovActionId(proposingTx, 0);
    Voter regular = new Voter(Role.DREP_KEY, filled(28, 0xAB));
    Voter newcomer = new Voter(Role.DREP_KEY, filled(28, 0xCD));
    ProposalProcedure info =
        new ProposalProcedure(1_000_000L, filled(29, 0xE0), new GovAction.InfoAction());
    GovState gs = GovState.EMPTY.applyTx(proposingTx, new TxGovernance(List.of(info), Map.of()));
    int blocks = 50_000;
    for (int i = 0; i < blocks; i++) {
      Vote v = i % 2 == 0 ? Vote.YES : Vote.NO;
      gs = gs.applyTx(txId(i), new TxGovernance(List.of(), Map.of(regular, Map.of(id, v))));
    }
    GovState deep = gs;
    AtomicReference<GovState> folded = new AtomicReference<>();
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    Thread t =
        new Thread(
            null,
            () -> {
              try {
                // The overlay constructor looks the newcomer up through every layer.
                folded.set(
                    deep.applyTx(
                        txId(blocks),
                        new TxGovernance(List.of(), Map.of(newcomer, Map.of(id, Vote.ABSTAIN)))));
              } catch (Throwable e) {
                thrown.set(e);
              }
            },
            "deep-vote-overlay",
            512 * 1024);
    t.start();
    t.join();
    if (thrown.get() != null) {
      throw new AssertionError("fold failed", thrown.get());
    }
    Map<Voter, Vote> votes = folded.get().votesFor(id);
    assertEquals(2, votes.size());
    assertEquals(Vote.NO, votes.get(regular), "the last of the regular voter's votes wins");
    assertEquals(Vote.ABSTAIN, votes.get(newcomer));
  }
}
