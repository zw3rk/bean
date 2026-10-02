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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS94 (b) — the offline {@link GenesisStakingReplay} twin of WS92 C. The EPOCH rule is the era's
 * (cardano-ledger {@code d93c6546}): Conway hands SNAP the pre-boundary state and returns proposal
 * deposits after it ({@code Conway/Rules/Epoch.hs:290}, {@code :333}); Dijkstra returns them before
 * SNAP ({@code Dijkstra/Rules/Epoch.hs:194-195}, SNAP {@code :233-239}). The first block of an
 * epoch is in that epoch's era. magic-164 (a W36 network) is Conway for epochs 0-3; its first
 * Dijkstra block is block 4255, slot 86463. {@code LedgerStateTracker} passes the crossing block's
 * era since WS92 C; the replay ticked with {@code tickEpoch()}, which picks the order from the
 * prototype generation alone.
 *
 * <p>The blocks are the real first blocks of magic-164 epochs 2 and 4 (the WS92 resource). An
 * expired 100 000 ADA proposal deposit returns to {@code OWNER}, which holds a 10M ADA output
 * delegated to a pool; none of the blocks' transactions touches {@code OWNER}.
 */
final class Regression_ws94_genesis_replay_uses_the_eras_epoch_order {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH_LENGTH = 21_600L; // magic-164 shelley-genesis
  private static final long DEPOSIT = 100_000_000_000L;
  private static final long OUTPUT = 10_000_000_000_000L;
  private static final Credential OWNER =
      Credential.keyHash(HEX.parseHex("75067ac36acbd3ed6ee0ad8bc841080db4eb1654a4f9c8cc8a8dec98"));
  private static final byte[] POOL =
      HEX.parseHex("a90f00d409d055d7eb3472b430618eda74a906af92e2fa177e56ccea");
  private static final Governance.GovActionId ACTION = new Governance.GovActionId(new byte[32], 0);

  /**
   * (+) Red before the fix: entering epoch 2 with a CONWAY block, the replay ran Dijkstra's order
   * and froze the returned deposit into mark 2 (10 100 000 000 000).
   */
  @Test
  void aConwayBoundaryOnAW36NetworkFreezesTheMarkBeforeTheReturn() {
    LedgerState state = state(1L, 0L); // expires after epoch 0: returned entering epoch 2
    replay(state).applyBlock(new LedgerPoint(43_204L, new byte[32]), block(43_204L));
    assertAll(
        () -> assertEquals(2L, state.currentEpoch()),
        () -> assertEquals(DEPOSIT, state.rewardBalanceOf(OWNER), "the deposit is back"),
        () ->
            assertEquals(
                OUTPUT,
                state.stakeSnapshots().orElseThrow().mark().stake().get(OWNER),
                "but not in the mark frozen entering epoch 2 (Conway order)"));
  }

  /** (−) Entering epoch 4 with the first DIJKSTRA block: the return is in the mark. */
  @Test
  void aDijkstraBoundaryReturnsBeforeTheFreeze() {
    LedgerState state = state(3L, 2L); // expires after epoch 2: returned entering epoch 4
    replay(state).applyBlock(new LedgerPoint(86_463L, new byte[32]), block(86_463L));
    assertAll(
        () -> assertEquals(4L, state.currentEpoch()),
        () -> assertEquals(DEPOSIT, state.rewardBalanceOf(OWNER)),
        () ->
            assertEquals(
                OUTPUT + DEPOSIT,
                state.stakeSnapshots().orElseThrow().mark().stake().get(OWNER),
                "in the mark frozen entering epoch 4 (Dijkstra order)"));
  }

  private static GenesisStakingReplay replay(LedgerState state) {
    return new GenesisStakingReplay(
        state, new GovernanceTracker(), EpochSchedule.fromGenesis(EPOCH_LENGTH));
  }

  /** A W36 state at {@code epoch} with OWNER's output and one tracked proposal deposit. */
  private static LedgerState state(long epoch, long expiresAfter) {
    LedgerState state = new LedgerState();
    state.setLeiosPrototype(LeiosPrototype.W36);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    state.seedSnapshots(empty, empty, empty, epoch);
    state.seedDelegations(new HashMap<>(Map.of(OWNER, POOL)));
    state.seedUtxo(new Transaction.Input(new byte[32], 1), baseAddress(OWNER.hash()), OUTPUT);
    byte[] returnAccount = new byte[29];
    returnAccount[0] = (byte) 0xE0;
    System.arraycopy(OWNER.hash(), 0, returnAccount, 1, 28);
    state.seedProposalDeposits(
        Map.of(
            ACTION,
            new Governance.ProposalProcedure(
                DEPOSIT, returnAccount, new Governance.GovAction.InfoAction())),
        Map.of(ACTION, expiresAfter));
    return state;
  }

  private static byte[] baseAddress(byte[] stake) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    System.arraycopy(stake, 0, a, 29, 28);
    return a;
  }

  /** Real magic-164 blocks, verbatim from the oracle node's ImmutableDB (see the resource). */
  private static byte[] block(long slot) {
    try (var in =
        Regression_ws94_genesis_replay_uses_the_eras_epoch_order.class.getResourceAsStream(
            "/leios/ws94-magic164-epoch-boundary-blocks.txt")) {
      for (String line :
          new String(
                  java.util.Objects.requireNonNull(in).readAllBytes(),
                  java.nio.charset.StandardCharsets.US_ASCII)
              .split("\n")) {
        if (line.startsWith(slot + " ")) {
          return HEX.parseHex(line.substring(line.indexOf(' ') + 1).strip());
        }
      }
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
    throw new IllegalStateException("no block at slot " + slot + " in the resource");
  }
}
