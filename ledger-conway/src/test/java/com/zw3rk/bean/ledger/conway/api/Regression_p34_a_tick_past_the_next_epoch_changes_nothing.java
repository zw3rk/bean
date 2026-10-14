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
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * P34: in a Shelley-based era, a block that is more than one epoch after the fold's epoch crosses
 * no boundary. The fold crossed one boundary per skipped epoch, and the first of them already
 * translated the parameters into the block's era, so the skipped epoch ran under parameters of an
 * era it was not in (Alonzo to Babbage drops the decentralisation parameter and divides the cost
 * per UTxO word by 8), and a reward update and an update proposal were applied at boundaries the
 * node never crosses.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: NEWEPOCH does nothing on a tick that is not to
 * the next epoch, {@code if eNo /= succ eNoL then pure src} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/NewEpoch.hs:155}; Conway's NEWEPOCH only
 * pulses its DRep pulser there, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/NewEpoch.hs:161}). No reward update, no EPOCH,
 * so no UPEC and no snapshot rotation. {@code cardano-ledger-conway-1.22.1.0} has the same rule
 * ({@code Shelley/Rules/NewEpoch.hs:158}, {@code Conway/Rules/NewEpoch.hs:165}).
 *
 * <p>The fold is the provider's own from Byron genesis, one empty block per pre-Conway era (the P6
 * regression's fixture), up to Alonzo in epoch 3.
 */
final class Regression_p34_a_tick_past_the_next_epoch_changes_nothing {

  private static final long EPOCH_SLOTS = 86_400L;
  private static final long ALONZO_EPOCH = 3L;
  private static final int BABBAGE_MAJOR = 7;

  /**
   * A Babbage block in epoch 5, after an Alonzo block in epoch 3, crosses no boundary: the fold
   * stays in epoch 3 under the Alonzo parameters, with the pots it had.
   */
  @Test
  void aBlockTwoEpochsLaterCrossesNoBoundary() {
    Chain chain = Chain.inAlonzo();
    LedgerAccountingProvider.StateView before = chain.provider.state();

    LedgerAccountingProvider.ApplyResult applied = chain.apply(ALONZO_EPOCH + 2, BABBAGE_MAJOR);

    assertEquals(List.of(), applied.boundaries(), "no boundary into epoch 4 or 5");
    assertEquals(ALONZO_EPOCH, applied.state().currentEpoch(), "the fold stays in epoch 3");
    assertArrayEquals(
        before.protocol().orElseThrow().sha256(),
        applied.state().protocol().orElseThrow().sha256(),
        "the Alonzo parameters, not translated");
    assertEquals(before.pots(), applied.state().pots(), "no reward update");
  }

  /**
   * The neighbour: a Babbage block in epoch 4, the very next epoch, crosses that one boundary and
   * translates the parameters into Babbage, as before.
   */
  @Test
  void aBlockInTheNextEpochCrossesItsOneBoundary() {
    Chain chain = Chain.inAlonzo();
    LedgerAccountingProvider.StateView before = chain.provider.state();

    LedgerAccountingProvider.ApplyResult applied = chain.apply(ALONZO_EPOCH + 1, BABBAGE_MAJOR);

    assertEquals(1, applied.boundaries().size());
    assertEquals(ALONZO_EPOCH + 1, applied.boundaries().getFirst().enteredEpoch());
    assertEquals(ALONZO_EPOCH + 1, applied.state().currentEpoch());
    assertFalse(
        Arrays.equals(
            before.protocol().orElseThrow().sha256(),
            applied.state().protocol().orElseThrow().sha256()),
        "translated into Babbage");
  }

  /** A from-genesis provider folded through Shelley, Allegra, Mary and Alonzo, one block each. */
  private static final class Chain {
    private final LedgerAccountingProvider.ChainIdentity identity;
    private final LedgerAccountingProvider provider;
    private LedgerAccountingProvider.Point tip;
    private long nextBlockNo;

    private Chain(
        LedgerAccountingProvider.ChainIdentity identity, LedgerAccountingProvider provider) {
      this.identity = identity;
      this.provider = provider;
    }

    static Chain inAlonzo() {
      LedgerAccountingProvider.EpochSchedule schedule =
          new LedgerAccountingProvider.EpochSchedule(0L, 0L, EPOCH_SLOTS, EPOCH_SLOTS);
      LedgerAccountingProvider.GenesisInputs inputs =
          LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
      LedgerAccountingProvider.ChainIdentity identity =
          LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
      Chain chain =
          new Chain(
              identity,
              LedgerAccountingProvider.fromGenesis(
                  identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs));
      int[] majors = {2, 3, 4, 5};
      for (int epoch = 0; epoch < majors.length; epoch++) {
        chain.apply(epoch, majors[epoch]);
      }
      assertEquals("ALONZO", chain.provider.state().era());
      assertEquals(ALONZO_EPOCH, chain.provider.state().currentEpoch());
      return chain;
    }

    LedgerAccountingProvider.ApplyResult apply(long epoch, int protocolMajor) {
      byte[] hash = new byte[32];
      Arrays.fill(hash, (byte) 0x34);
      hash[31] = (byte) epoch;
      LedgerAccountingProvider.Point point =
          new LedgerAccountingProvider.Point(epoch * EPOCH_SLOTS + 1L, hash);
      LedgerAccountingProvider.ApplyResult result =
          provider.apply(
              new LedgerAccountingProvider.Block(
                  identity,
                  nextBlockNo,
                  Optional.ofNullable(tip),
                  point,
                  epoch,
                  protocolMajor,
                  0,
                  null,
                  List.of()));
      tip = point;
      nextBlockNo++;
      return result;
    }
  }
}
