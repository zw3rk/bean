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

import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.key;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.registration;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import org.junit.jupiter.api.Test;

/**
 * GL12 (HARDEN review, GL6 gap): the instantaneous rewards an epoch accumulates (G6) live in the
 * pre-Conway state until the boundary's MIR rule; a checkpoint written mid-epoch must carry them
 * (including a negative pot delta) and the per-block undo must take them back.
 */
final class Regression_gl12_the_epoch_mir_survives_a_checkpoint_and_a_rollback {

  private static final Credential TARGET = key(0x31);
  private static final long ADA = 1_000_000L;

  private static byte[] mir(boolean fromReserves, Credential c, long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeUInt(fromReserves ? 0 : 1)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(c.hash())
        .writeInt(coin)
        .toByteArray();
  }

  private static byte[] transfer(boolean fromReserves, long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeUInt(fromReserves ? 0 : 1)
        .writeUInt(coin)
        .toByteArray();
  }

  /**
   * The epoch's MIR (pot transfers both ways and a reward from the treasury) survives a mid-epoch
   * checkpoint byte for byte, and rolling back the boundary block and then the MIR block takes it
   * back: the rolled-back MIR pays nothing.
   */
  @Test
  void theEpochMirSurvivesACheckpointAndARollback() {
    GenesisFoldChain straight = mirEpoch();
    straight.block(1L, 10L, null);

    GenesisFoldChain restarted = mirEpoch();
    restarted.restartFromCheckpoint();
    restarted.block(1L, 10L, null);
    assertEquals(
        straight.provider().state().pots(), restarted.provider().state().pots(), "restart pots");
    assertEquals(straight.account(TARGET).rewards(), restarted.account(TARGET).rewards());
    assertArrayEquals(straight.provider().checkpoint(), restarted.provider().checkpoint());
    assertEquals(500 * ADA, straight.account(TARGET).rewards());

    // Rollback of the boundary block, then the MIR block: the IR is gone.
    GenesisFoldChain rolled = new GenesisFoldChain(5, "0.8");
    rolled.block(0L, 10L, null, rolled.tx(null, 0L, registration(TARGET)));
    LedgerAccountingProvider.Frontier beforeMir = rolled.frontier();
    byte[] beforeMirCkpt = rolled.provider().checkpoint();
    rolled.block(
        0L,
        20L,
        null,
        rolled.tx(null, 0L, transfer(true, 2_000 * ADA)),
        rolled.tx(null, 0L, mir(false, TARGET, 500 * ADA)));
    LedgerAccountingProvider.Frontier afterMir = rolled.frontier();
    byte[] afterMirCkpt = rolled.provider().checkpoint();
    rolled.block(1L, 10L, null);
    assertEquals(500 * ADA, rolled.account(TARGET).rewards());
    rolled.rollbackTo(afterMir);
    assertArrayEquals(afterMirCkpt, rolled.provider().checkpoint(), "rollback of boundary");
    rolled.rollbackTo(beforeMir);
    assertArrayEquals(beforeMirCkpt, rolled.provider().checkpoint(), "rollback of MIR block");
    rolled.block(0L, 30L, null);
    rolled.block(1L, 10L, null);
    assertEquals(0L, rolled.account(TARGET).rewards(), "rolled-back MIR pays nothing");
  }

  private static GenesisFoldChain mirEpoch() {
    GenesisFoldChain chain = new GenesisFoldChain(5, "0.8");
    chain.block(0L, 10L, null, chain.tx(null, 0L, registration(TARGET)));
    chain.block(
        0L,
        20L,
        null,
        chain.tx(null, 0L, transfer(true, 2_000 * ADA)),
        chain.tx(null, 0L, transfer(false, 300 * ADA)),
        chain.tx(null, 0L, mir(false, TARGET, 500 * ADA)));
    return chain;
  }
}
