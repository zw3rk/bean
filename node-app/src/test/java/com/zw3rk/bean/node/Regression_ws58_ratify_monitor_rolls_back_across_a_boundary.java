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

import static com.zw3rk.bean.node.Ws39SettledFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS58 item 4. A rollback of at most k blocks can cross one epoch boundary (k = 108 on magic-164
 * against 21,600-slot epochs; 432 against 86,400 on preview; 2160 against 432,000 on preprod and
 * mainnet). Upstream the whole epoch state rolls back with it: the committee, the current pparams
 * and the enact state's previous-action ids are fields of the state the boundary produced ({@code
 * Conway/Rules/Epoch.hs:322-329}, cardano-ledger {@code a8202cd7f3}), so the node at the rollback
 * point holds the values from before that boundary.
 *
 * <p>The RATIFY monitor journaled none of the three it keeps outside its freezes: the committee
 * ({@code LiveCommittee}), the parameter array the from-genesis seed ratifies against (which the
 * governance tracker also reads {@code govActionLifetime} from) and the enacted relation. After a
 * rollback across the boundary they kept the post-boundary values, and the blocks of the new branch
 * were folded against them.
 *
 * <p>Each case applies a branch across an enacting boundary, rolls back to the epoch before it,
 * applies a different branch, and compares with a node that only ever saw that second branch —
 * right after the rollback and after every later block. The fixtures' enacted-updates list is left
 * out of the comparison: it appends every delivery, while the production consumer ({@code
 * LeiosParamsSchedule.enact}) keys them by entering epoch and the re-crossed boundary delivers the
 * same set again.
 */
final class Regression_ws58_ratify_monitor_rolls_back_across_a_boundary {

  private static final long EPOCH = Ws58ChainFixtures.EPOCH;

  private static Map<String, String> state(Ws56GenesisChainFixtures.Node n, LedgerPoint at) {
    Map<String, String> s = new LinkedHashMap<>(Ws56GenesisChainFixtures.state(n, at));
    s.remove("enacted updates");
    return s;
  }

  /** PY: another InfoAction (a different anchor, so a different transaction). */
  private static byte[] otherInfoTx() {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4)
        .writeUInt(Ws58ChainFixtures.DEPOSIT)
        .writeBytes(Ws58ChainFixtures.rewardAccount())
        .writeArrayHeader(1)
        .writeUInt(6); // info_action
    w.writeArrayHeader(2).writeText("u3").writeBytes(filled(32, 4));
    return w.toByteArray();
  }

  /**
   * The parameter holder and the relation: P1 ({@code govActionLifetime = 3}, rho) enacts entering
   * epoch 2. The second branch tables PY in epoch 1, before that boundary, so it must expire after
   * the genesis lifetime.
   */
  @Test
  void aRolledBackParameterChangeNoLongerGovernsTheNewBranch(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node rolled = Ws58ChainFixtures.boot(dir.resolve("rolled"));
    Ws56GenesisChainFixtures.Node clean = Ws58ChainFixtures.boot(dir.resolve("clean"));
    int rollbackTo = Ws58ChainFixtures.ENACTING_BLOCK - 1; // epoch 1
    for (int i = 0; i <= Ws58ChainFixtures.PX_BLOCK; i++) {
      Ws58ChainFixtures.apply(rolled.sink(), i);
    }
    for (int i = 0; i <= rollbackTo; i++) {
      Ws58ChainFixtures.apply(clean.sink(), i);
    }
    LedgerPoint at = Ws58ChainFixtures.point(rollbackTo);
    rolled.sink().rollbackTo(at);
    assertEquals(state(clean, at), state(rolled, at), "right after the rollback");

    byte[] py = otherInfoTx();
    LedgerPoint branch = new LedgerPoint(EPOCH + 50, Ws39SettledFixtures.hashFor(200));
    byte[] branchBlock = Ws58ChainFixtures.block(new byte[][] {py});
    rolled.sink().applyBlock(branch, branchBlock);
    clean.sink().applyBlock(branch, branchBlock);
    assertEquals(state(clean, branch), state(rolled, branch), "PY, folded on the new branch");
    Governance.GovActionId pyId = Ws58ChainFixtures.id(py, 0);
    assertEquals(
        1 + Ws58ChainFixtures.GENESIS_LIFETIME,
        rolled
            .wiring()
            .governanceTracker()
            .govState()
            .proposalMeta(pyId)
            .orElseThrow()
            .expiresAfter(),
        "PY is tabled under the lifetime in force in epoch 1");

    for (int i = Ws58ChainFixtures.ENACTING_BLOCK; i < Ws58ChainFixtures.SLOTS.length; i++) {
      Ws58ChainFixtures.apply(rolled.sink(), i);
      Ws58ChainFixtures.apply(clean.sink(), i);
      LedgerPoint p = Ws58ChainFixtures.point(i);
      assertEquals(state(clean, p), state(rolled, p), "block " + i + " after the rollback");
    }
  }

  /**
   * The committee and the relation: WS56's chain enacts the UpdateCommittee P4 entering epoch 5.
   * The rollback returns to epoch 4, where the genesis member still sits.
   */
  @Test
  void aRolledBackUpdateCommitteeRestoresTheCommittee(@TempDir Path dir) {
    try (ChainDb full = Ws56GenesisChainFixtures.chain(dir.resolve("full"));
        ChainDb emptyA = Ws56GenesisChainFixtures.chain(dir.resolve("emptyA"), 0);
        ChainDb emptyB = Ws56GenesisChainFixtures.chain(dir.resolve("emptyB"), 0)) {
      Ws56GenesisChainFixtures.Node rolled =
          Ws56GenesisChainFixtures.boot(
              emptyA, CollateralFeeStore.inMemory(), null, dir.resolve("scratchA"), null);
      Ws56GenesisChainFixtures.Node clean =
          Ws56GenesisChainFixtures.boot(
              emptyB, CollateralFeeStore.inMemory(), null, dir.resolve("scratchB"), null);
      int rollbackTo = 7; // 4 * EPOCH + 5, epoch 4
      int crossing = 9; // 5 * EPOCH + 10: P4 has enacted, the new member's hot key folded
      for (int i = 0; i <= crossing; i++) {
        apply(full, rolled, i);
      }
      for (int i = 0; i <= rollbackTo; i++) {
        apply(full, clean, i);
      }
      LedgerPoint at = Ws39SettledFixtures.point(full, rollbackTo);
      rolled.sink().rollbackTo(at);
      assertEquals(state(clean, at), state(rolled, at), "right after the rollback");

      LedgerPoint branch = new LedgerPoint(4 * EPOCH + 50, Ws39SettledFixtures.hashFor(300));
      byte[] branchBlock = Ws58ChainFixtures.block(new byte[0][]);
      rolled.sink().applyBlock(branch, branchBlock);
      clean.sink().applyBlock(branch, branchBlock);
      assertEquals(state(clean, branch), state(rolled, branch), "the new branch's block");

      for (int i = rollbackTo + 1; i < Ws56GenesisChainFixtures.SLOTS.length; i++) {
        apply(full, rolled, i);
        apply(full, clean, i);
        LedgerPoint p = Ws39SettledFixtures.point(full, i);
        assertEquals(state(clean, p), state(rolled, p), "block " + i + " after the rollback");
      }
    }
  }

  /** (−) A rollback that keeps the boundary block keeps what the boundary enacted. */
  @Test
  void aRollbackInsideTheEpochKeepsTheEnactment(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node rolled = Ws58ChainFixtures.boot(dir.resolve("rolled"));
    Ws56GenesisChainFixtures.Node clean = Ws58ChainFixtures.boot(dir.resolve("clean"));
    for (int i = 0; i <= Ws58ChainFixtures.PX_BLOCK; i++) {
      Ws58ChainFixtures.apply(rolled.sink(), i);
    }
    for (int i = 0; i <= Ws58ChainFixtures.ENACTING_BLOCK; i++) {
      Ws58ChainFixtures.apply(clean.sink(), i);
    }
    LedgerPoint at = Ws58ChainFixtures.point(Ws58ChainFixtures.ENACTING_BLOCK);
    rolled.sink().rollbackTo(at);
    assertEquals(state(clean, at), state(rolled, at), "P1 stays enacted");
    assertEquals(
        Ws58ChainFixtures.P1,
        rolled.monitor().relation().pparams().orElseThrow(),
        "fixture: the relation still names P1");
  }

  private static void apply(ChainDb db, Ws56GenesisChainFixtures.Node node, int i) {
    LedgerPoint p = Ws39SettledFixtures.point(db, i);
    node.sink().applyBlock(p, db.get(p.hash()).orElseThrow().body());
  }
}
