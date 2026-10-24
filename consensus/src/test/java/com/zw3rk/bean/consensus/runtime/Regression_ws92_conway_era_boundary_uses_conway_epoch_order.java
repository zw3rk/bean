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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS92 item C — an epoch boundary of the CONWAY era runs Conway's EPOCH order even on a
 * prototype-2026w36 network. Real magic-164 data.
 *
 * <p>cardano-ledger {@code d93c6546} (the ledger the w38a oracle node {@code 8c44d145} was built
 * from) has two EPOCH rules. Conway's hands SNAP the untouched pre-boundary state and returns the
 * proposal deposits AFTER it ({@code Conway/Rules/Epoch.hs:290} then {@code :333}); Dijkstra's
 * returns them BEFORE SNAP ({@code Dijkstra/Rules/Epoch.hs:194-195} then {@code :233-239}). Which
 * rule runs is the era's. bean chose by the network's prototype generation alone ({@code
 * LedgerState.tickEpoch}'s gate documents the assumption "magic-164, whose era hard-forks all sit
 * at epoch 0"), but the current magic-164 chain is Conway for epochs 0-3: its first Dijkstra block
 * is block 4255 at slot 86463, the first block of epoch 4.
 *
 * <p>The genesis ParameterChange (tx {@code 70883244…}, slot 780) and the HardForkInitiation (tx
 * {@code b6ff341d…}, slot 45527) each locked a 100 000 ADA deposit returnable to {@code 75067ac3…},
 * delegated to genesis pool {@code a90f00d4…}. The oracle ({@code cardano-cli query ledger-state},
 * one dump per epoch) shows the first return in the account at epoch 2 but NOT in the mark frozen
 * entering epoch 2 (10 000 000 000 000 — Conway order), and the second return already IN the mark
 * frozen entering epoch 4 (10 200 000 000 000 — Dijkstra order). bean put the first one in mark 2:
 * genesis pool a90f00d4 100 000 ADA high there, which then skewed the epoch-5 rewards of all three
 * genesis pools (the "early-epoch residual", ORACLE-RECIPE-sigma7 Residuals).
 */
final class Regression_ws92_conway_era_boundary_uses_conway_epoch_order {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH_LENGTH = 21_600L; // magic-164 shelley-genesis
  private static final long DEPOSIT = 100_000_000_000L; // conway-genesis govActionDeposit
  private static final Credential OWNER =
      Credential.keyHash(HEX.parseHex("75067ac36acbd3ed6ee0ad8bc841080db4eb1654a4f9c8cc8a8dec98"));
  private static final byte[] POOL_A90F =
      HEX.parseHex("a90f00d409d055d7eb3472b430618eda74a906af92e2fa177e56ccea");
  private static final Governance.GovActionId PARAMETER_CHANGE =
      new Governance.GovActionId(
          HEX.parseHex("708832446359bb59005e375290cbac1c05f00c4fcaacea24eef1c146c7753ebc"), 0);
  private static final Governance.GovActionId HARD_FORK =
      new Governance.GovActionId(
          HEX.parseHex("b6ff341df46302f7662daac72b30534228e501f9abd767a46b51f15be59b5c94"), 0);

  /** σ at the end of epoch 1: OWNER holds its genesis output, delegated to a90f00d4. */
  private static Fixture fixture() {
    return new Fixture();
  }

  /** (−→+) entering epoch 2 (Conway era): the enacted return is credited AFTER the freeze. */
  @Test
  void theConwayBoundaryIntoEpoch2FreezesTheMarkBeforeTheReturn() {
    Fixture f = fixture();
    f.apply(43_204L, Blocks.EPOCH2_FIRST);

    assertAll(
        () -> assertEquals(2L, f.state.currentEpoch()),
        () ->
            assertEquals(
                DEPOSIT, f.state.rewardBalanceOf(OWNER), "the deposit is back (oracle e2 account)"),
        () ->
            assertEquals(
                10_000_000_000_000L,
                f.mark().stake().get(OWNER),
                "but NOT in the mark frozen entering epoch 2 (oracle e2 pstakeMark)"));
  }

  /** (+) entering epochs 3 (Conway) and 4 (the first Dijkstra epoch): the oracle's marks. */
  @Test
  void theDijkstraBoundaryIntoEpoch4ReturnsBeforeTheFreeze() {
    Fixture f = fixture();
    f.apply(43_204L, Blocks.EPOCH2_FIRST);
    f.state.seedProposalDeposits(
        Map.of(HARD_FORK, proposal()), Map.of(HARD_FORK, 2L + 120L)); // tabled at slot 45527
    f.apply(64_808L, Blocks.EPOCH3_FIRST);
    assertEquals(3L, f.state.currentEpoch());
    assertEquals(
        10_100_000_000_000L, f.mark().stake().get(OWNER), "mark frozen entering epoch 3 (oracle)");

    f.apply(86_463L, Blocks.EPOCH4_FIRST);
    assertAll(
        () -> assertEquals(4L, f.state.currentEpoch()),
        () -> assertEquals(2 * DEPOSIT, f.state.rewardBalanceOf(OWNER), "oracle e4 account"),
        () ->
            assertEquals(
                10_200_000_000_000L,
                f.mark().stake().get(OWNER),
                "the second return IS in the mark frozen entering epoch 4 (oracle e4 pstakeMark)"));
  }

  // ---------------------------------------------------------------------------------------------

  private static final class Fixture {
    final LedgerState state = new LedgerState();
    final LedgerStateTracker sigma;

    Fixture() {
      state.setLeiosPrototype(
          LeiosPrototype.W42); // magic-164: dijkstra-genesis has leiosCommitteeSize
      StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
      state.seedSnapshots(empty, empty, empty, 1L);
      state.seedDelegations(new HashMap<>(Map.of(OWNER, POOL_A90F)));
      // The genesis distribution tx f48d95a8…#1 (block 2, slot 105): OWNER's only output, 10M ADA.
      state.seedUtxo(
          new Transaction.Input(
              HEX.parseHex("f48d95a868d18098f5068ac22764530c064b2da696eecb37a2ea13a01b8e1ad1"), 1),
          baseAddress(OWNER.hash()),
          10_000_000_000_000L);
      state.seedProposalDeposits(
          Map.of(PARAMETER_CHANGE, proposal()), Map.of(PARAMETER_CHANGE, 0L + 120L));
      sigma = new LedgerStateTracker(state, EpochSchedule.fromGenesis(EPOCH_LENGTH));
      // RATIFY enacted the ParameterChange entering epoch 2 and the hard fork entering epoch 4
      // (WS90's decode of the same chain; the oracle's account balance moves at exactly those two
      // boundaries).
      sigma.setEnactedIdsForEpoch(
          epoch ->
              epoch == 2L
                  ? List.of(PARAMETER_CHANGE)
                  : epoch == 4L ? List.of(HARD_FORK) : List.of());
    }

    void apply(long slot, String blockHex) {
      sigma.applyBlock(new LedgerPoint(slot, new byte[32]), HEX.parseHex(blockHex));
    }

    StakeSnapshot mark() {
      return state.stakeSnapshots().orElseThrow().mark();
    }
  }

  private static Governance.ProposalProcedure proposal() {
    byte[] returnAccount = new byte[29];
    returnAccount[0] = (byte) 0xE0;
    System.arraycopy(OWNER.hash(), 0, returnAccount, 1, 28);
    return new Governance.ProposalProcedure(
        DEPOSIT, returnAccount, new Governance.GovAction.InfoAction());
  }

  private static byte[] baseAddress(byte[] stake) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    System.arraycopy(stake, 0, a, 29, 28);
    return a;
  }

  /** Real magic-164 blocks, verbatim from the oracle node's ImmutableDB (see the resource). */
  private static final class Blocks {
    static final String EPOCH2_FIRST = block(43_204L);
    static final String EPOCH3_FIRST = block(64_808L);
    static final String EPOCH4_FIRST = block(86_463L);

    private static String block(long slot) {
      try (var in =
          Regression_ws92_conway_era_boundary_uses_conway_epoch_order.class.getResourceAsStream(
              "/leios/ws92-magic164-epoch-boundary-blocks.txt")) {
        for (String line :
            new String(
                    java.util.Objects.requireNonNull(in).readAllBytes(),
                    java.nio.charset.StandardCharsets.US_ASCII)
                .split("\n")) {
          if (line.startsWith(slot + " ")) {
            return line.substring(line.indexOf(' ') + 1).strip();
          }
        }
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
      throw new IllegalStateException("no block at slot " + slot + " in the resource");
    }
  }
}
