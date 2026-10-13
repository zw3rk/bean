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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.PreConwayStateFixture;
import com.zw3rk.bean.ledger.conway.PreConwayUpdateState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.UpdateProposals;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * J8: a Shelley genesis whose {@code updateQuorum} is not positive is refused when the pre-Conway
 * parameter-update fold is seeded, exactly as the checkpoint decoder already refuses it.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: {@code sgUpdateQuorum} is a {@code Word64} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:317}, read at {@code :507}), so a
 * negative value does not parse. {@code validateGenesis} refuses a quorum that is not greater than
 * half the number of genesis nodes ({@code Genesis.hs:757-762} {@code checkQuorumSize}), which
 * refuses 0 as soon as there is one genesis node. The value guards the tally {@code
 * votedFuturePParams}, {@code consensus = Map.filter (>= quorumN) votes} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:205-225}). cardano-ledger-conway-
 * 1.22.1.0 has the same three ({@code Genesis.hs:221}, {@code :404}; {@code :647-652}; {@code
 * Ppup.hs:208-228}).
 */
final class Regression_j8_update_quorum_must_be_positive {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  /**
   * The failing half, at the genesis entry. Before the fix a quorum of 0 (or less) seeded a fold in
   * which every proposal met the quorum, and whose checkpoint its own decoder refused.
   */
  @Test
  void aGenesisWithANonPositiveUpdateQuorumDoesNotSeedAFold() {
    for (long quorum : new long[] {0L, -1L, Long.MIN_VALUE}) {
      LedgerAccountingProvider.GenesisInputs inputs = inputsWithUpdateQuorum(quorum);
      LedgerAccountingProvider.ChainIdentity identity =
          LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);

      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  LedgerAccountingProvider.fromGenesis(
                      identity,
                      LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                      inputs),
              "updateQuorum " + quorum + " must not seed an accounting fold");
      assertTrue(refused.getMessage().contains("updateQuorum"), refused.getMessage());
      assertThrows(
          IllegalArgumentException.class,
          () -> LedgerAccountingGenesisSeed.parsePreConwayConfig(inputs.shelleyJson()),
          "updateQuorum " + quorum + " must not parse as a pre-Conway configuration");
    }
  }

  /**
   * The failing half, at the tally state itself: {@code initial} documents a positive quorum and
   * {@code restore} enforces one, so the two factories must agree.
   */
  @Test
  void theTallyStateIsNotBuiltWithANonPositiveQuorum() {
    for (long quorum : new long[] {0L, -1L}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> PreConwayStateFixture.initial(2160L, Ratio.of(1L, 20L), quorum),
          "initial must refuse updateQuorum " + quorum + " as restore does");
      assertThrows(
          IllegalArgumentException.class,
          () -> PreConwayStateFixture.restore(129_600L, quorum, Map.of(), Map.of()));
    }
  }

  /**
   * The valid neighbour: the smallest positive quorum still seeds, its checkpoint round-trips, and
   * its tally needs exactly that many identical votes; mainnet's quorum of 5 parses unchanged.
   */
  @Test
  void aPositiveUpdateQuorumStillSeedsRoundTripsAndTallies() {
    LedgerAccountingProvider.GenesisInputs one = inputsWithUpdateQuorum(1L);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, one);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(
            identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), one);
    byte[] checkpoint = provider.checkpoint();
    assertArrayEquals(
        checkpoint, LedgerAccountingProvider.restore(identity, checkpoint).checkpoint());
    assertEquals(
        1L, LedgerAccountingGenesisSeed.parsePreConwayConfig(one.shelleyJson()).updateQuorum());
    assertEquals(
        5L,
        LedgerAccountingGenesisSeed.parsePreConwayConfig(
                LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE).shelleyJson())
            .updateQuorum());

    ParamsUpdate proposal =
        UpdateProposals.decodeParamsUpdate(
            new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(45L).toByteArray());
    // The one voter is a genesis key, and its delegate signs its vote (PreConwayStateFixture).
    String voter = "00".repeat(28);
    PreConwayUpdateState empty = PreConwayStateFixture.initial(2160L, Ratio.of(1L, 20L), 1L, voter);
    assertEquals(1L, empty.updateQuorum());
    assertTrue(empty.tally().isEmpty(), "no vote, no winner");
    PreConwayUpdateState voted =
        PreConwayStateFixture.collect(
            empty, new Update(Map.of(voter, proposal), 0L), 100L, 0L, 432_000L);
    assertEquals(Optional.of(proposal), voted.tally(), "one vote meets a quorum of one");
  }

  private static LedgerAccountingProvider.GenesisInputs inputsWithUpdateQuorum(long quorum) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String shelley =
        base.shelleyJson().replace("\"updateQuorum\": 5,", "\"updateQuorum\": " + quorum + ",");
    assertNotEquals(base.shelleyJson(), shelley, "the fixture's updateQuorum was replaced");
    return new LedgerAccountingProvider.GenesisInputs(
        base.byronJson(), shelley, base.alonzoJson(), base.conwayJson(), SCHEDULE);
  }
}
