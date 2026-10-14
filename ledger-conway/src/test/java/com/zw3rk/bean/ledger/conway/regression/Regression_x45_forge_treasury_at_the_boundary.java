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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * X45: the forge re-check judged a held {@code current_treasury_value} against the treasury of the
 * ledger state's epoch, not the forging slot's. The rule is {@code validateTreasuryValue} on the
 * valid arm of LEDGER against {@code chainAccountState ^. casTreasuryL} (cardano-ledger {@code
 * a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:377-380, 458-470};
 * cardano-ledger-conway-1.22.1.0 {@code :391-394, 472-484}, the same). That account state is the
 * one of the state ticked to the block's slot ({@code mkBbodyEnv}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:213-223} at the pin, {@code
 * :204-214} at 1.22.1.0), and the forge ticks to its own slot before it takes the mempool snapshot
 * (ouroboros-consensus {@code 0ce94ef21}, {@code NodeKernel.hs:674-701}). Every epoch boundary
 * moves the treasury, so the first block of epoch N forged on a tip in N-1 must not carry a
 * declaration of N-1's treasury.
 *
 * <p>The treasury view answers as {@code LedgerStateTracker.treasuryInEpoch} does: the treasury for
 * the epoch the state has folded into (or for a negative epoch, "the current one"), and empty for
 * any other epoch.
 */
final class Regression_x45_forge_treasury_at_the_boundary {

  private static final long COIN = 2_000_000L;
  private static final long TREASURY = 1_000L;
  private static final long EPOCH_LENGTH = 100L;
  private static final long STATE_EPOCH = 4L;

  /** The first slot of the epoch after the ledger state's. */
  private static final long NEXT_EPOCH_SLOT = (STATE_EPOCH + 1) * EPOCH_LENGTH;

  private static final ProtocolParams PP = new ProtocolParams(0, 0);

  /** (−) The first block of the next epoch leaves the declaration out; the mempool keeps it. */
  @Test
  void aHeldTreasuryDeclarationIsLeftOutOfTheFirstBlockOfTheNextEpoch() {
    Ledger ledger = new Ledger();
    Mempool mempool = holding(ledger, treasuryTx(0x11, input(0x01), TREASURY));
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    assertEquals(1, held.size(), "fixture: the declaration matches the state's treasury");

    List<Mempool.Tx> kept =
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(NEXT_EPOCH_SLOT));

    assertTrue(
        kept.isEmpty(),
        "the treasury of the forging slot's epoch is not the one the declaration was judged on");
    assertEquals(1, mempool.size(), "a forge-time decision: the mempool still holds it");
  }

  /** (+) A forge in the ledger state's own epoch keeps the declaration, as before. */
  @Test
  void aForgeInTheLedgerStatesEpochKeepsTheDeclaration() {
    Ledger ledger = new Ledger();
    Mempool mempool = holding(ledger, treasuryTx(0x12, input(0x02), TREASURY));
    List<Mempool.Tx> held = mempool.forgeSnapshot();

    assertEquals(
        1,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(NEXT_EPOCH_SLOT - 1))
            .size());
  }

  /** (+) A transaction that declares no treasury is packed across the boundary. */
  @Test
  void aTransactionThatDeclaresNoTreasuryIsKeptAcrossTheBoundary() {
    Ledger ledger = new Ledger();
    Mempool mempool = holding(ledger, treasuryTx(0x13, input(0x03), -1L));
    List<Mempool.Tx> held = mempool.forgeSnapshot();

    assertEquals(
        1,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(NEXT_EPOCH_SLOT))
            .size());
  }

  /**
   * (+) Once the state has entered the forging slot's epoch, the declaration is judged against that
   * epoch's treasury: kept while it equals it, dropped once it does not.
   */
  @Test
  void onceTheStateIsInTheForgingEpochItsTreasuryIsTheOneJudged() {
    Ledger ledger = new Ledger();
    Mempool mempool = holding(ledger, treasuryTx(0x14, input(0x04), TREASURY));
    List<Mempool.Tx> held = mempool.forgeSnapshot();

    ledger.epoch = STATE_EPOCH + 1; // the boundary left the treasury where it was
    assertEquals(
        1,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(NEXT_EPOCH_SLOT))
            .size());

    ledger.treasury = TREASURY + 1;
    assertTrue(
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(NEXT_EPOCH_SLOT))
            .isEmpty());
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  /** A mutable stand-in for the ledger state's epoch and treasury. */
  private static final class Ledger {
    long epoch = STATE_EPOCH;
    long treasury = TREASURY;

    OptionalLong treasuryInEpoch(long asked) {
      return asked >= 0 && asked != epoch ? OptionalLong.empty() : OptionalLong.of(treasury);
    }
  }

  private static Mempool holding(Ledger ledger, Mempool.Tx tx) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(tx.transaction().readInputs().get(0), UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(tip, PP, 0, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    mempool.setTreasury(ledger::treasuryInEpoch);
    assertTrue(mempool.add(tx), "fixture: admitted against the state's treasury");
    return mempool;
  }

  private static Mempool.Tx treasuryTx(int id, Transaction.Input in, long declared) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    Transaction body =
        new Transaction(
            filled(32, id),
            List.of(in),
            List.of(new Transaction.Output(address, Transaction.Value.ada(COIN))),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            declared,
            List.of(),
            List.of());
    return new Mempool.Tx(body, new WitnessSet(List.of()), 200);
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(filled(32, b), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
